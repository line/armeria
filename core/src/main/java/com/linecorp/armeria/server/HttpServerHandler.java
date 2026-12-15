/*
 * Copyright 2024 LINE Corporation
 *
 * LINE Corporation licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package com.linecorp.armeria.server;

import static com.google.common.base.MoreObjects.firstNonNull;
import static com.linecorp.armeria.common.SessionProtocol.H1;
import static com.linecorp.armeria.common.SessionProtocol.H1C;
import static com.linecorp.armeria.common.SessionProtocol.H2;
import static com.linecorp.armeria.common.SessionProtocol.H2C;
import static com.linecorp.armeria.internal.client.ClosedStreamExceptionUtil.newClosedSessionException;
import static com.linecorp.armeria.internal.common.HttpHeadersUtil.CLOSE_STRING;
import static com.linecorp.armeria.internal.common.RequestContextUtil.NOOP_CONTEXT_HOOK;
import static com.linecorp.armeria.internal.logging.ContentPreviewingUtil.setUpRequestContentPreviewer;
import static com.linecorp.armeria.server.AccessLogWriterUtil.maybeWriteAccessLog;
import static com.linecorp.armeria.server.ServerPortMetric.SERVER_PORT_METRIC;
import static io.netty.handler.codec.http2.Http2CodecUtil.DEFAULT_WINDOW_SIZE;
import static java.util.Objects.requireNonNull;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.IdentityHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import javax.net.ssl.SSLSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.linecorp.armeria.common.AggregationOptions;
import com.linecorp.armeria.common.ClosedSessionException;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpRequestWriter;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.RequestId;
import com.linecorp.armeria.common.ResponseCompleteException;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.common.ResponseHeadersBuilder;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.ShuttingDownException;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.logging.ContentPreviewerFactory;
import com.linecorp.armeria.common.logging.RequestLogBuilder;
import com.linecorp.armeria.common.metric.NoopMeterRegistry;
import com.linecorp.armeria.common.stream.ClosedStreamException;
import com.linecorp.armeria.common.stream.SubscriptionOption;
import com.linecorp.armeria.common.util.Exceptions;
import com.linecorp.armeria.common.util.SafeCloseable;
import com.linecorp.armeria.common.util.SystemInfo;
import com.linecorp.armeria.internal.common.AbstractHttp2ConnectionHandler;
import com.linecorp.armeria.internal.common.Http1ObjectEncoder;
import com.linecorp.armeria.internal.common.InitiateConnectionShutdown;
import com.linecorp.armeria.internal.common.RequestContextUtil;
import com.linecorp.armeria.internal.common.RequestTargetCache;
import com.linecorp.armeria.internal.server.DefaultServiceRequestContext;
import com.linecorp.armeria.server.logging.ContentPreview;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.ChannelInputShutdownReadComplete;
import io.netty.handler.codec.http2.Http2Connection;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Exception;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.ssl.SslCloseCompletionEvent;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;

final class HttpServerHandler extends ChannelInboundHandlerAdapter implements HttpServer {

    private static final Logger logger = LoggerFactory.getLogger(HttpServerHandler.class);

    private static final String ALLOWED_METHODS_STRING =
            HttpMethod.knownMethods().stream().map(HttpMethod::name).collect(Collectors.joining(","));

    private static final ChannelFutureListener CLOSE = future -> {
        final Throwable cause = future.cause();
        final Channel ch = future.channel();
        if (cause != null) {
            logException(ch, cause);
        }
        safeClose(ch);
    };

    static final ChannelFutureListener CLOSE_ON_FAILURE = future -> {
        final Throwable cause = future.cause();
        if (cause == null) {
            return;
        }
        if (cause instanceof ClosedSessionException) {
            safeClose(future.channel());
            return;
        }
        if (cause instanceof ClosedStreamException) {
            return;
        }

        final Channel ch = future.channel();
        logException(ch, cause);
        safeClose(ch);
    };

    private static boolean warnedRequestIdGenerateFailure;

    private static boolean warnedNullRequestId;

    private static void logException(Channel ch, Throwable cause) {
        final HttpServer server = HttpServer.get(ch);
        if (server != null) {
            Exceptions.logIfUnexpected(logger, ch, server.protocol(), cause);
        } else {
            Exceptions.logIfUnexpected(logger, ch, cause);
        }
    }

    static void safeClose(Channel ch) {
        if (!ch.isActive()) {
            return;
        }

        // Do not call Channel.close() if AbstractHttp2ConnectionHandler.close() has been invoked
        // already. Otherwise, it can trigger a bad cycle:
        //
        //   1. Channel.close() triggers AbstractHttp2ConnectionHandler.close().
        //   2. AbstractHttp2ConnectionHandler.close() triggers Http2Stream.close().
        //   3. Http2Stream.close() fails the promise of its pending writes.
        //   4. The failed promise notifies this listener (CLOSE_ON_FAILURE).
        //   5. This listener calls Channel.close().
        //   6. Repeat from step 1.
        //

        final AbstractHttp2ConnectionHandler h2handler =
                ch.pipeline().get(AbstractHttp2ConnectionHandler.class);

        if (h2handler == null || !h2handler.isClosing()) {
            ch.close();
        }
    }

    private final ServerConfig config;
    private final ServerPortMetric serverPortMetric;
    private final GracefulShutdownSupport gracefulShutdownSupport;

    private SessionProtocol protocol;
    @Nullable
    private SSLSession sslSession;

    @Nullable
    private ServerHttpObjectEncoder responseEncoder;

    private final ConnectionContext connectionContext;

    private final IdentityHashMap<DecodedHttpRequest, HttpResponse> unfinishedRequests;
    private boolean isReading;
    private boolean isCleaning;
    private boolean isClosing;
    private boolean handledLastRequest;

    HttpServerHandler(ServerConfig config,
                      Channel channel, GracefulShutdownSupport gracefulShutdownSupport,
                      @Nullable ServerHttpObjectEncoder responseEncoder,
                      SessionProtocol protocol,
                      ConnectionContext connectionContext) {

        assert protocol == H1 || protocol == H1C || protocol == H2;

        this.config = requireNonNull(config, "config");
        final ServerPortMetric serverPortMetric = channel.attr(SERVER_PORT_METRIC).get();
        assert serverPortMetric != null;
        this.serverPortMetric = serverPortMetric;
        this.connectionContext = requireNonNull(connectionContext, "connectionContext");
        this.gracefulShutdownSupport = requireNonNull(gracefulShutdownSupport, "gracefulShutdownSupport");

        this.protocol = requireNonNull(protocol, "protocol");
        this.responseEncoder = responseEncoder;
        unfinishedRequests = new IdentityHashMap<>();
    }

    @Override
    public SessionProtocol protocol() {
        return protocol;
    }

    @Override
    public int unfinishedRequests() {
        return unfinishedRequests.size();
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        if (gracefulShutdownSupport.isHandingOver()) {
            // The connection was not ready when the handover started, e.g. it was negotiating TLS.
            handOver(ctx.channel());
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        cleanup(ctx.channel(), false, null);
    }

    /**
     * Stops accepting new requests on the connection while letting the unfinished requests complete.
     * For HTTP/2, this sends GOAWAY frames, so that the requests sent before the client receives them are
     * still served. The connection is closed when the unfinished requests complete.
     */
    void handOver(Channel channel) {
        channel.eventLoop().execute(() -> {
            if (!channel.isActive()) {
                return;
            }
            if (!protocol.isMultiplex() && unfinishedRequests.isEmpty()) {
                // HTTP/1 has no way to tell a client to stop sending requests, so close an idle connection.
                channel.close();
            } else {
                // HTTP/2: The connection is closed after the drain and all active streams end.
                // HTTP/1: The connection is closed after sending the response with 'Connection: close'.
                channel.pipeline().fireUserEventTriggered(InitiateConnectionShutdown.of());
            }
        });
    }

    CompletableFuture<Void> shutdown(Channel channel) {
        final CompletableFuture<Void> completionFuture = new CompletableFuture<>();
        // This method is called from a startStopExecutor
        channel.eventLoop().execute(() -> {
            cleanup(channel, true, completionFuture);
        });
        return completionFuture;
    }

    private void cleanup(Channel ch, boolean shutdown, @Nullable CompletableFuture<Void> completionFuture) {
        if (isClosing) {
            if (completionFuture != null) {
                completionFuture.complete(null);
            }
            return;
        }
        isClosing = true;

        // Give the unfinished streaming responses a chance to close themselves before we abort them,
        // so that successful responses are not aborted due to a race condition like the following:
        //
        // 1) A publisher of a response stream sends the complete response
        //    but does not call StreamWriter.close() just yet.
        // 2) An HTTP/1 client receives the complete response and closes the connection, which is totally fine.
        // 3) The response stream is aborted once the server detects the disconnection.
        // 4) The publisher calls StreamWriter.close() but it's aborted already.
        //
        // To reduce the chance of such situation, we wait a little bit before aborting unfinished responses.

        switch (protocol) {
            case H1C:
            case H1:
                // XXX(trustin): How much time is 'a little bit'?
                ch.eventLoop().schedule(() -> cleanup0(ch, shutdown, completionFuture), 1, TimeUnit.SECONDS);
                break;
            default:
                // HTTP/2 is unaffected by this issue because a client is expected to wait for a frame with
                // endOfStream set.
                cleanup0(ch, shutdown, completionFuture);
        }
    }

    private void cleanup0(Channel ch, boolean shutdown, @Nullable CompletableFuture<Void> completionFuture) {
        final Throwable defaultCause = shutdown ? ShuttingDownException.get() : newClosedSessionException(ch);
        if (!unfinishedRequests.isEmpty()) {
            isCleaning = true;
            unfinishedRequests.forEach((req, res) -> {
                // An HTTP2 request is cancelled by Http2RequestDecoder.onRstStreamRead()
                final boolean cancel = !protocol.isMultiplex();
                // Mark the request stream as closed due to disconnection.
                Throwable cause = null;
                if (shutdown) {
                    cause = shutdownError(req);
                }
                if (cause == null) {
                    cause = defaultCause;
                }
                req.abortResponse(cause, cancel);
            });

            if (completionFuture != null) {
                final CompletableFuture<?>[] futures =
                        unfinishedRequests.keySet().stream()
                                          .map(DecodedHttpRequest::whenResponseSent)
                                          .toArray(CompletableFuture[]::new);
                CompletableFuture.allOf(futures).handle((unused0, unused1) -> {
                    completionFuture.complete(null);
                    // responseEncoder.close() should be called after writing all unfinished responses.
                    if (responseEncoder != null) {
                        responseEncoder.close(defaultCause);
                    }
                    return null;
                });
            } else {
                if (responseEncoder != null) {
                    responseEncoder.close(defaultCause);
                }
            }

            unfinishedRequests.clear();
        } else if (completionFuture != null) {
            completionFuture.complete(null);
        }
    }

    @Nullable
    private Throwable shutdownError(DecodedHttpRequest req) {
        final ServiceRequestContext ctx = req.requestContext();
        if (ctx == null) {
            return null;
        }
        try {
            return config.gracefulShutdown().toException(ctx, req);
        } catch (Exception e) {
            logger.warn("{} Unexpected exception from gracefulShutdown.toException(): {}",
                        ctx, config.gracefulShutdown(), e);
            return null;
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        isReading = true; // Cleared in channelReadComplete()

        if (msg instanceof Http2Settings) {
            handleHttp2Settings(ctx, (Http2Settings) msg);
        } else {
            handleRequest(ctx, (DecodedHttpRequest) msg);
        }
    }

    private void handleHttp2Settings(ChannelHandlerContext ctx, Http2Settings h2settings) {
        if (h2settings.isEmpty()) {
            logger.trace("{} HTTP/2 settings: <empty>", ctx.channel());
        } else {
            logger.debug("{} HTTP/2 settings: {}", ctx.channel(), h2settings);
        }

        if (protocol == H1) {
            protocol = H2;
        } else if (protocol == H1C) {
            protocol = H2C;
        }

        final ChannelPipeline pipeline = ctx.pipeline();
        final ChannelHandlerContext connectionHandlerCtx =
                pipeline.context(Http2ServerConnectionHandler.class);
        final Http2ServerConnectionHandler connectionHandler =
                (Http2ServerConnectionHandler) connectionHandlerCtx.handler();
        if (responseEncoder instanceof Http1ObjectEncoder) {
            responseEncoder.close(ClosedSessionException.get());
        }
        responseEncoder = connectionHandler.getOrCreateResponseEncoder(connectionHandlerCtx);

        // Update the connection-level flow-control window size.
        final int initialWindow = config.http2InitialConnectionWindowSize();
        if (initialWindow > DEFAULT_WINDOW_SIZE) {
            incrementLocalWindowSize(pipeline, initialWindow - DEFAULT_WINDOW_SIZE);
        }

        if (gracefulShutdownSupport.isHandingOver()) {
            // The connection has been upgraded to HTTP/2 after the handover started.
            handOver(ctx.channel());
        }
    }

    private static void incrementLocalWindowSize(ChannelPipeline pipeline, int delta) {
        try {
            final Http2Connection connection = pipeline.get(Http2ServerConnectionHandler.class).connection();
            connection.local().flowController().incrementWindowSize(connection.connectionStream(), delta);
        } catch (Http2Exception e) {
            logger.warn("Failed to increment local flowController window size: {}", delta, e);
        }
    }

    private void handleRequest(ChannelHandlerContext ctx, DecodedHttpRequest req) throws Exception {
        final ServerHttpObjectEncoder responseEncoder = this.responseEncoder;
        assert responseEncoder != null;

        // Ignore the request received after the last request,
        // because we are going to close the connection after sending the last response.
        if (handledLastRequest) {
            req.abort();
            decreasePendingRequests();
            return;
        }

        // If we received the message with keep-alive disabled,
        // we should not accept a request anymore.
        if (!req.isKeepAlive()) {
            handledLastRequest = true;
            responseEncoder.keepAliveHandler().disconnectWhenFinished();
        }

        final Channel channel = ctx.channel();
        final EventLoop channelEventLoop = channel.eventLoop();
        final RoutingContext routingCtx = req.routingContext();
        final RequestHeaders headers = req.headers();
        // `determineProxiedAddresses` could throw IllegalArgumentException if the headers are invalid.
        // If it does, we will return a 400 Bad Request response.
        // We need to get the ServiceConfig before responding, hence, we store the exception first.
        final ProxiedAddresses connProxiedAddresses = connectionContext.proxiedAddresses();
        ProxiedAddresses proxiedAddresses = (connProxiedAddresses != null) ?
                connProxiedAddresses : ProxiedAddresses.of(connectionContext.remoteAddress());
        IllegalArgumentException invalidProxiedAddressesException = null;
        try {
            proxiedAddresses = determineProxiedAddresses(headers);
        } catch (IllegalArgumentException e) {
            invalidProxiedAddressesException = e;
        }
        final InetAddress clientAddress = config.clientAddressMapper().apply(proxiedAddresses).getAddress();
        final RoutingStatus routingStatus = routingCtx.status();
        if (!routingStatus.routeMustExist()) {
            final ServiceRequestContext reqCtx = newEarlyRespondingRequestContext(
                    channel, req, proxiedAddresses, clientAddress, routingCtx, channelEventLoop);

            // Handle 'OPTIONS * HTTP/1.1'.
            if (routingStatus == RoutingStatus.OPTIONS) {
                handleOptions(ctx, reqCtx);
                decreasePendingRequests();
                return;
            }

            throw new Error(); // Should never reach here.
        }

        // Find the service that matches the path.
        final Routed<ServiceConfig> routed = req.route();
        assert routed != null;

        // Decode the request and create a new invocation context from it to perform an invocation.
        final RoutingResult routingResult = routed.routingResult();
        final ServiceConfig serviceCfg = routed.value();
        final HttpService service = serviceCfg.service();
        // Respond BAD_REQUEST if the proxied addresses are invalid.
        if (invalidProxiedAddressesException != null) {
            responseEncoder.writeErrorResponse(req.id(), req.streamId(), serviceCfg, headers,
                    HttpStatus.BAD_REQUEST, "Invalid proxied address",
                    invalidProxiedAddressesException);
            req.abort(invalidProxiedAddressesException);
            decreasePendingRequests();
            return;
        }
        final EventLoop serviceEventLoop;
        final EventLoopGroup serviceWorkerGroup = serviceCfg.serviceWorkerGroup();
        if (serviceWorkerGroup == config.workerGroup()) {
            serviceEventLoop = channelEventLoop;
        } else {
            serviceEventLoop = serviceWorkerGroup.next();
        }
        final DefaultServiceRequestContext reqCtx = new DefaultServiceRequestContext(
                serviceCfg, channel, serviceEventLoop, config.meterRegistry(), protocol,
                nextRequestId(routingCtx, serviceCfg), routingCtx, routingResult, req.exchangeType(),
                req, sslSession, proxiedAddresses, clientAddress, connectionContext,
                req.requestStartTimeNanos(), req.requestStartTimeMicros(), serviceCfg.contextHook());

        HttpResponse res;
        req.init(reqCtx);
        final CompletableFuture<Void> whenAggregated = req.whenAggregated();
        if (whenAggregated != null) {
            res = HttpResponse.of(whenAggregated.thenApply(ignored -> {
                if (serviceEventLoop.inEventLoop()) {
                    return serve0(req, service, reqCtx, req.isHttp1WebSocket());
                }
                return serveInServiceEventLoop(req, service, reqCtx, serviceEventLoop, req.isHttp1WebSocket());
            }));
        } else {
            if (serviceEventLoop.inEventLoop()) {
                res = serve0(req, service, reqCtx, req.isHttp1WebSocket());
            } else {
                res = serveInServiceEventLoop(req, service, reqCtx, serviceEventLoop, req.isHttp1WebSocket());
            }
        }
        res = res.recover(cause -> {
            reqCtx.logBuilder().responseCause(cause);
            // Recover the failed response with the error handler.
            try (SafeCloseable ignored = reqCtx.push()) {
                return serviceCfg.errorHandler().onServiceException(reqCtx, cause);
            }
        });

        // Keep track of the number of unfinished requests and
        // clean up the request stream when response stream ends.
        final boolean isTransientService = reqCtx.findService(TransientService.class) != null;
        if (!isTransientService) {
            gracefulShutdownSupport.inc();
        }
        unfinishedRequests.put(req, res);

        if (service.shouldCachePath(routingCtx.path(), routingCtx.query(), routed.route())) {
            reqCtx.log().whenComplete().thenAccept(log -> {
                final int statusCode = log.responseHeaders().status().code();
                if (statusCode >= 200 && statusCode < 400) {
                    RequestTargetCache.putForServer(req.path(), routingCtx.requestTarget());
                }
            });
        }

        final RequestAndResponseCompleteHandler handler =
                new RequestAndResponseCompleteHandler(channelEventLoop, ctx, reqCtx, req,
                                                      isTransientService);
        req.whenComplete().handle(handler.requestCompleteHandler);

        // A future which is completed when the all response objects are written to channel and
        // the returned promises are done.
        final CompletableFuture<Void> resWriteFuture = req.whenResponseSent();
        resWriteFuture.handle(handler.responseCompleteHandler);

        // Set the response to the request in order to be able to immediately abort the response
        // when the peer cancels the stream.
        req.setResponse(res);

        if (req.isHttp1WebSocket()) {
            assert responseEncoder instanceof Http1ObjectEncoder;
            final WebSocketHttp1ResponseSubscriber resSubscriber =
                    new WebSocketHttp1ResponseSubscriber(ctx, responseEncoder, reqCtx, req, resWriteFuture);
            res.subscribe(resSubscriber, channelEventLoop, SubscriptionOption.WITH_POOLED_OBJECTS);
        } else if (reqCtx.exchangeType().isResponseStreaming()) {
            final AbstractHttpResponseSubscriber resSubscriber =
                    new HttpResponseSubscriber(ctx, responseEncoder, reqCtx, req, resWriteFuture);
            res.subscribe(resSubscriber, channelEventLoop, SubscriptionOption.WITH_POOLED_OBJECTS);
        } else {
            final AggregatedHttpResponseHandler resHandler =
                    new AggregatedHttpResponseHandler(ctx, responseEncoder, reqCtx, req, resWriteFuture);
            res.aggregate(AggregationOptions.usePooledObjects(ctx.alloc(), channelEventLoop))
               .handle(resHandler);
        }
    }

    private void decreasePendingRequests() {
        if (protocol.isExplicitHttp1()) {
            serverPortMetric.decreasePendingHttp1Requests();
        } else {
            assert protocol.isExplicitHttp2();
            serverPortMetric.decreasePendingHttp2Requests();
        }
    }

    private void increaseActiveRequests(boolean isHttp1WebSocket) {
        if (isHttp1WebSocket) {
            serverPortMetric.increaseActiveHttp1WebSocketRequests();
        } else if (protocol.isExplicitHttp1()) {
            serverPortMetric.increaseActiveHttp1Requests();
        } else {
            assert protocol.isExplicitHttp2();
            serverPortMetric.increaseActiveHttp2Requests();
        }
    }

    private HttpResponse serve0(HttpRequest req, HttpService service, DefaultServiceRequestContext reqCtx,
                                boolean isHttp1WebSocket) {
        try (SafeCloseable ignored = reqCtx.push()) {
            try {
                decreasePendingRequests();
                increaseActiveRequests(isHttp1WebSocket);
                req = maybePreviewRequest(reqCtx, req, isHttp1WebSocket);
                return service.serve(reqCtx, req);
            } catch (Throwable cause) {
                // No need to consume further since the response is ready.
                if (cause instanceof HttpResponseException || cause instanceof HttpStatusException) {
                    req.abort(ResponseCompleteException.get());
                } else {
                    req.abort(cause);
                }
                return HttpResponse.ofFailure(cause);
            }
        }
    }

    private static HttpRequest maybePreviewRequest(ServiceRequestContext ctx, HttpRequest req,
                                                   boolean isHttp1WebSocket) {
        final ContentPreview preview = ctx.config().options().get(ServerOptions.CONTENT_PREVIEW);
        final ContentPreviewerFactory factory = preview.factory();
        if (factory == null || isHttp1WebSocket || req.headers().contains(HttpHeaderNames.CONTENT_ENCODING)) {
            return req;
        }
        final HttpRequest previewingReq = setUpRequestContentPreviewer(ctx, req, factory,
                                                                       preview.requestPreviewSanitizer());
        if (previewingReq != req) {
            ctx.updateRequest(previewingReq);
        }
        return previewingReq;
    }

    private HttpResponse serveInServiceEventLoop(DecodedHttpRequest req,
                                                 HttpService service,
                                                 DefaultServiceRequestContext reqCtx,
                                                 EventLoop serviceEventLoop,
                                                 boolean isHttp1WebSocket) {
        return HttpResponse.of(() -> serve0(req.subscribeOn(serviceEventLoop), service,
                                            reqCtx, isHttp1WebSocket),
                               serviceEventLoop)
                           .subscribeOn(serviceEventLoop);
    }

    private ProxiedAddresses determineProxiedAddresses(RequestHeaders headers) {
        final ProxiedAddresses proxiedAddresses = connectionContext.proxiedAddresses();
        final InetSocketAddress remoteAddress = connectionContext.remoteAddress();
        if (config.clientAddressTrustedProxyFilter().test(remoteAddress.getAddress())) {
            return HttpHeaderUtil.determineProxiedAddresses(
                    headers, config.clientAddressSources(), proxiedAddresses,
                    remoteAddress, config.clientAddressFilter());
        } else {
            return proxiedAddresses != null ? proxiedAddresses : ProxiedAddresses.of(remoteAddress);
        }
    }

    private void handleOptions(ChannelHandlerContext ctx, ServiceRequestContext reqCtx) {
        respond(ctx, reqCtx,
                ResponseHeaders.builder(HttpStatus.OK)
                               .add(HttpHeaderNames.ALLOW, ALLOWED_METHODS_STRING),
                HttpData.empty(), null);
    }

    private void respond(ChannelHandlerContext ctx, ServiceRequestContext reqCtx,
                         ResponseHeadersBuilder resHeaders, HttpData resContent,
                         @Nullable Throwable cause) {
        final ExpectContinueHandler expectContinueHandler =
                ((DecodedHttpRequest) reqCtx.request()).expectContinueHandler();
        if (expectContinueHandler != null && expectContinueHandler.suppress()) {
            // The client may or may not send the request content.
            handledLastRequest = true;
        }
        if (!handledLastRequest) {
            respond(reqCtx, resHeaders, resContent, cause).addListener(CLOSE_ON_FAILURE);
        } else {
            respond(reqCtx, resHeaders, resContent, cause).addListener(CLOSE);
        }

        if (!isReading) {
            ctx.flush();
        }
    }

    private ChannelFuture respond(ServiceRequestContext reqCtx, ResponseHeadersBuilder resHeaders,
                                  HttpData resContent, @Nullable Throwable cause) {
        // No need to consume further since the response is ready.
        final DecodedHttpRequest req = (DecodedHttpRequest) reqCtx.request();
        if (req instanceof HttpRequestWriter) {
            ((HttpRequestWriter) req).close();
        }
        final RequestLogBuilder logBuilder = reqCtx.logBuilder();
        if (cause == null) {
            logBuilder.endRequest();
        } else {
            logBuilder.endRequest(cause);
        }

        final boolean hasContent = !resContent.isEmpty();

        logBuilder.startResponse();
        assert responseEncoder != null;
        if (handledLastRequest) {
            addConnectionCloseHeaders(resHeaders);
        }

        // Note that it is perfectly fine not to set the 'content-length' header to the last response
        // of an HTTP/1 connection. We set it anyway to work around overly strict HTTP clients that always
        // require a 'content-length' header for non-chunked responses.
        setContentLength(req, resHeaders, hasContent ? resContent.length() : 0);

        final ResponseHeaders immutableResHeaders = resHeaders.build();
        ChannelFuture future = responseEncoder.writeHeaders(
                req.id(), req.streamId(), immutableResHeaders, !hasContent, reqCtx.method());
        logBuilder.responseHeaders(immutableResHeaders);
        if (hasContent) {
            logBuilder.increaseResponseLength(resContent);
            future = responseEncoder.writeData(req.id(), req.streamId(), resContent, true);
        }

        future.addListener(f -> {
            try (SafeCloseable ignored = RequestContextUtil.pop()) {
                if (cause == null && f.isSuccess()) {
                    logBuilder.endResponse();
                } else {
                    // Respect the first specified cause.
                    logBuilder.endResponse(firstNonNull(cause, f.cause()));
                }
            }
            maybeWriteAccessLog(reqCtx);
        });
        return future;
    }

    private void addConnectionCloseHeaders(ResponseHeadersBuilder headers) {
        if (protocol == H1 || protocol == H1C) {
            headers.set(HttpHeaderNames.CONNECTION, CLOSE_STRING);
        } else {
            // Do not add the 'connection' header for HTTP/2 responses.
            // See https://datatracker.ietf.org/doc/html/rfc7540#section-8.1.2.2
        }
    }

    /**
     * Sets the 'content-length' header to the response.
     */
    private static void setContentLength(HttpRequest req, ResponseHeadersBuilder headers,
                                         int contentLength) {
        // https://datatracker.ietf.org/doc/html/rfc2616#section-4.4
        // prohibits to send message body for below cases.
        // and in those cases, content should be empty.
        if (req.method() == HttpMethod.HEAD || headers.status().isContentAlwaysEmpty()) {
            return;
        }
        headers.contentLength(contentLength);
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        isReading = false;
        ctx.flush();
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof SslHandshakeCompletionEvent) {
            final SslHandler sslHandler = ctx.channel().pipeline().get(SslHandler.class);
            sslSession = sslHandler != null ? sslHandler.engine().getSession() : null;
            return;
        }

        if (evt instanceof SslCloseCompletionEvent ||
            evt instanceof ChannelInputShutdownReadComplete) {
            // Expected events
            return;
        }

        logger.warn("{} Unexpected user event: {}", ctx.channel(), evt);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        Exceptions.logIfUnexpected(logger, ctx.channel(), protocol, cause);
        if (ctx.channel().isActive()) {
            ctx.close();
        }
    }

    private ServiceRequestContext newEarlyRespondingRequestContext(Channel channel, DecodedHttpRequest req,
                                                                   ProxiedAddresses proxiedAddresses,
                                                                   InetAddress clientAddress,
                                                                   RoutingContext routingCtx,
                                                                   EventLoop eventLoop) {
        final ServiceConfig serviceConfig = routingCtx.virtualHost().fallbackServiceConfig();
        final RoutingResult routingResult = RoutingResult.builder()
                                                         .path(routingCtx.path())
                                                         .build();
        return new DefaultServiceRequestContext(
                serviceConfig,
                channel, eventLoop, NoopMeterRegistry.get(), protocol(),
                nextRequestId(routingCtx, serviceConfig), routingCtx, routingResult, req.exchangeType(),
                req, sslSession, proxiedAddresses, clientAddress, connectionContext,
                System.nanoTime(), SystemInfo.currentTimeMicros(), NOOP_CONTEXT_HOOK);
    }

    private static RequestId nextRequestId(RoutingContext routingCtx, ServiceConfig serviceConfig) {
        try {
            final RequestId id = serviceConfig.requestIdGenerator().apply(routingCtx);
            if (id != null) {
                return id;
            }

            if (!warnedNullRequestId) {
                warnedNullRequestId = true;
                logger.warn("requestIdGenerator.apply(routingCtx) returned null; using RequestId.random()");
            }
            return RequestId.random();
        } catch (Exception e) {
            if (!warnedRequestIdGenerateFailure) {
                warnedRequestIdGenerateFailure = true;
                logger.warn("requestIdGenerator.apply(routingCtx) threw an exception; using RequestId.random()",
                            e);
            }
            return RequestId.random();
        }
    }

    private final class RequestAndResponseCompleteHandler {

        final BiFunction<Void, @Nullable Throwable, Void> requestCompleteHandler;
        final BiFunction<Void, @Nullable Throwable, Void> responseCompleteHandler;
        private boolean requestOrResponseComplete;

        private final ChannelHandlerContext ctx;
        private final DecodedHttpRequest req;
        private final boolean isTransientService;
        private final long closeHttp2StreamDelayMillis;

        RequestAndResponseCompleteHandler(EventLoop eventLoop, ChannelHandlerContext ctx,
                                          ServiceRequestContext reqCtx, DecodedHttpRequest req,
                                          boolean isTransientService) {
            this.ctx = ctx;
            this.req = req;
            this.isTransientService = isTransientService;
            closeHttp2StreamDelayMillis = reqCtx.config().service().options().closeHttp2StreamDelayMillis();

            assert responseEncoder != null;

            requestCompleteHandler = (unused, cause) -> {
                if (eventLoop.inEventLoop()) {
                    handleRequestComplete(reqCtx.logBuilder(), cause);
                } else {
                    eventLoop.execute(() -> handleRequestComplete(reqCtx.logBuilder(), cause));
                }
                return null;
            };

            responseCompleteHandler = (unused, cause) -> {
                assert eventLoop.inEventLoop();
                final long requestAutoAbortDelayMillis = reqCtx.requestAutoAbortDelayMillis();
                final ExpectContinueHandler expectContinueHandler = req.expectContinueHandler();
                if (cause != null || !req.isOpen() || requestAutoAbortDelayMillis == 0 ||
                    (expectContinueHandler != null && expectContinueHandler.isSuppressed())) {
                    // No need to wait for the request content if the client was not allowed to send it.
                    handleResponseComplete(cause);
                    return null;
                }
                if (requestAutoAbortDelayMillis > 0 && requestAutoAbortDelayMillis < Long.MAX_VALUE) {
                    eventLoop.schedule(() -> handleResponseComplete(null),
                                       requestAutoAbortDelayMillis, TimeUnit.MILLISECONDS);
                    return null;
                }
                // Auto aborting request is disabled.
                handleRequestOrResponseComplete();
                return null;
            };
        }

        private void handleRequestComplete(RequestLogBuilder logBuilder, @Nullable Throwable cause) {
            try {
                if (cause == null) {
                    logBuilder.endRequest();
                } else {
                    logBuilder.endRequest(cause);
                    // NB: logBuilder.endResponse(cause) will be called by HttpResponseSubscriber below.
                }
            } catch (Throwable t) {
                logger.warn("Unexpected exception:", t);
            }
            handleRequestOrResponseComplete();
        }

        private void handleResponseComplete(@Nullable Throwable cause) {
            if (cause == null || !req.isOpen()) {
                req.abort(ResponseCompleteException.get());
            } else {
                req.abort(cause);
            }
            handleRequestOrResponseComplete();
        }

        private void handleRequestOrResponseComplete() {
            try {
                if (!requestOrResponseComplete) {
                    // This will make this method is called only once after
                    // both request and response are complete.
                    requestOrResponseComplete = true;
                    return;
                }
                if (req.isHttp1WebSocket()) {
                    serverPortMetric.decreaseActiveHttp1WebSocketRequests();
                } else if (protocol.isExplicitHttp1()) {
                    serverPortMetric.decreaseActiveHttp1Requests();
                } else if (protocol.isExplicitHttp2()) {
                    serverPortMetric.decreaseActiveHttp2Requests();
                }

                // NB: logBuilder.endResponse() is called by HttpResponseSubscriber.
                if (!isTransientService) {
                    gracefulShutdownSupport.dec();
                }

                // This callback could be called by `req.abortResponse(cause, cancel)` in `cleanup()`.
                // As `unfinishedRequests` is being iterated, `unfinishedRequests` should not be removed.
                if (!isCleaning) {
                    unfinishedRequests.remove(req);
                }

                if (!isNeedsDisconnection() && responseEncoder instanceof ServerHttp2ObjectEncoder) {
                    ((ServerHttp2ObjectEncoder) responseEncoder)
                            .maybeResetStream(req.streamId(), Http2Error.CANCEL, closeHttp2StreamDelayMillis);
                }

                final boolean needsDisconnection = ctx.channel().isActive() &&
                                                   (handledLastRequest || isNeedsDisconnection());
                if (needsDisconnection) {
                    // Graceful shutdown mode: If a connection needs to be closed by `KeepAliveHandler`
                    // such as a max connection age or `ServiceRequestContext.initiateConnectionShutdown()`,
                    // new requests will be ignored and the connection is closed after completing all
                    // unfinished requests.
                    if (protocol.isMultiplex()) {
                        // Initiates channel close, connection will be closed after all streams are closed.
                        ctx.channel().close();
                    } else {
                        // Stop receiving new requests.
                        handledLastRequest = true;
                        if (unfinishedRequests.isEmpty()) {
                            final long closeDelay = config.http1ConnectionCloseDelayMillis();
                            if (closeDelay == 0) {
                                ctx.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(CLOSE);
                            } else {
                                ctx.channel().eventLoop().schedule(() -> {
                                    if (ctx.channel().isActive()) {
                                        ctx.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(CLOSE);
                                    }
                                }, closeDelay, TimeUnit.MILLISECONDS);
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                logger.warn("Unexpected exception:", t);
            }
        }

        private boolean isNeedsDisconnection() {
            assert responseEncoder != null;
            return responseEncoder.keepAliveHandler().needsDisconnection();
        }
    }
}
