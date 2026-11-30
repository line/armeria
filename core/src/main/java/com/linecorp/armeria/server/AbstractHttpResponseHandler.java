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
import static com.linecorp.armeria.internal.common.HttpHeadersUtil.CLOSE_STRING;
import static com.linecorp.armeria.internal.common.HttpHeadersUtil.mergeResponseHeaders;
import static com.linecorp.armeria.internal.common.HttpHeadersUtil.mergeTrailers;

import java.util.concurrent.CompletableFuture;

import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.ClosedSessionException;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpHeaders;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.logging.ContentPreviewerFactory;
import com.linecorp.armeria.common.logging.RequestLog;
import com.linecorp.armeria.common.logging.RequestLogBuilder;
import com.linecorp.armeria.common.logging.RequestLogProperty;
import com.linecorp.armeria.common.stream.ClosedStreamException;
import com.linecorp.armeria.internal.common.CancellationScheduler.CancellationTask;
import com.linecorp.armeria.internal.logging.HttpContentPreviewer;
import com.linecorp.armeria.internal.server.DefaultServiceRequestContext;
import com.linecorp.armeria.server.encoding.Encoding;
import com.linecorp.armeria.server.logging.ContentPreview;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;

abstract class AbstractHttpResponseHandler {

    static final AggregatedHttpResponse internalServerErrorResponse =
            AggregatedHttpResponse.of(HttpStatus.INTERNAL_SERVER_ERROR);

    final ChannelHandlerContext ctx;
    final ServerHttpObjectEncoder responseEncoder;
    final DefaultServiceRequestContext reqCtx;
    final DecodedHttpRequest req;

    private final CompletableFuture<Void> completionFuture;
    private final ContentPreview previewConfig;
    @Nullable
    private HttpContentPreviewer previewer;
    @Nullable
    private ResponseContentEncoder contentEncoder;
    private boolean isComplete;

    AbstractHttpResponseHandler(ChannelHandlerContext ctx,
                                ServerHttpObjectEncoder responseEncoder,
                                DefaultServiceRequestContext reqCtx, DecodedHttpRequest req,
                                CompletableFuture<Void> completionFuture) {
        this.ctx = ctx;
        this.responseEncoder = responseEncoder;
        this.reqCtx = reqCtx;
        this.req = req;
        this.completionFuture = completionFuture;
        if (req.isHttp1WebSocket()) {
            previewConfig = ContentPreview.disabled();
        } else {
            final ServerOptions options = reqCtx.config().options();
            previewConfig = options.get(ServerOptions.CONTENT_PREVIEW);
            final Encoding encoding = options.get(ServerOptions.ENCODING);
            if (!encoding.encoderFactories().isEmpty()) {
                contentEncoder = new ResponseContentEncoder(encoding);
            }
        }
    }

    /**
     * Returns whether a response has been finished.
     */
    boolean isDone() {
        return isComplete;
    }

    void disconnectWhenFinished() {
        responseEncoder.keepAliveHandler().disconnectWhenFinished();
    }

    /**
     * Prevents a pending {@code 100 Continue} response from being sent because a final response is about to
     * be written. If the client has not sent the request content, the connection is closed after
     * the response for HTTP/1, because the client may or may not send the content.
     */
    final void maybeDisconnectOnSuppressedContinue() {
        final ExpectContinueHandler expectContinueHandler = req.expectContinueHandler();
        if (expectContinueHandler != null && expectContinueHandler.suppress()) {
            disconnectWhenFinished();
        }
    }

    /**
     * Writes a pending {@code 100 Continue} response because final response headers that allow the client
     * to send the content are about to be written. If it cannot be written because the request was aborted,
     * the connection is closed after the response for HTTP/1, because the client may never send the content.
     */
    final void sendContinue() {
        final ExpectContinueHandler expectContinueHandler = req.expectContinueHandler();
        if (expectContinueHandler != null && expectContinueHandler.send()) {
            disconnectWhenFinished();
        }
    }

    /**
     * Invoked when a service wrote a {@code 100 Continue} response by itself.
     */
    final void onContinueSent() {
        final ExpectContinueHandler expectContinueHandler = req.expectContinueHandler();
        if (expectContinueHandler != null) {
            expectContinueHandler.onContinueSent();
        }
    }

    final boolean tryComplete(@Nullable Throwable cause) {
        if (isComplete) {
            return false;
        }
        isComplete = true;
        if (previewer != null) {
            previewer.finish();
        } else if (previewConfig.factory() != null) {
            logBuilder().responseContentPreview(null);
        }
        if (contentEncoder != null) {
            contentEncoder.release();
        }
        if (cause == null) {
            completionFuture.complete(null);
        } else {
            completionFuture.completeExceptionally(cause);
        }

        return true;
    }

    /**
     * Fails a request and a response with the specified {@link Throwable}.
     * This method won't send any response to the remote peer but log the failed request.
     */
    abstract void fail(Throwable cause);

    final boolean failIfStreamOrSessionClosed() {
        // Make sure that a stream exists before writing data.
        // The following situation may cause the data to be written to a closed stream.
        // 1. A connection that has pending outbound buffers receives GOAWAY frame.
        // 2. AbstractHttp2ConnectionHandler.close() clears and flushes all active streams.
        // 3. After successfully flushing, the listener requests next data and
        //    the subscriber attempts to write the next data to the stream closed at 2).
        if (!isWritable()) {
            Throwable cause = null;
            final RequestLog requestLog = reqCtx.log().getIfAvailable(RequestLogProperty.RESPONSE_CAUSE);
            if (requestLog != null) {
                cause = requestLog.responseCause();
            }
            if (cause == null) {
                if (reqCtx.sessionProtocol().isMultiplex()) {
                    cause = ClosedStreamException.get();
                } else {
                    cause = ClosedSessionException.get();
                }
            }
            fail(cause);
            return true;
        }
        return false;
    }

    final boolean isWritable() {
        return responseEncoder.isWritable(req.id(), req.streamId());
    }

    /**
     * Writes the {@link AggregatedHttpResponse} to the {@link Channel}.
     * Note that the caller has to flush the written data when needed.
     */
    final ChannelFuture writeAggregatedHttpResponse(AggregatedHttpResponse res) {
        for (ResponseHeaders informational : res.informationals()) {
            if (informational.status() == HttpStatus.CONTINUE) {
                onContinueSent();
                break;
            }
        }
        maybeDisconnectOnSuppressedContinue();

        final int id = req.id();
        final int streamId = req.streamId();

        final ServerConfig config = reqCtx.config().server().config();
        ResponseHeaders headers = mergeResponseHeaders(res.headers(), reqCtx.additionalResponseHeaders(),
                                                       reqCtx.config().defaultHeaders(),
                                                       config.isServerHeaderEnabled(),
                                                       config.isDateHeaderEnabled());
        try {
            headers = prepareResponseHeaders(headers,
                                             res.content().isEmpty() || req.method() == HttpMethod.HEAD);
        } catch (Exception cause) {
            res.content().close();
            resetForErrorResponse();
            logBuilder().responseCause(cause);
            return writeAggregatedHttpResponse(internalServerErrorResponse);
        }
        final String connectionOption = headers.get(HttpHeaderNames.CONNECTION);
        if (CLOSE_STRING.equalsIgnoreCase(connectionOption)) {
            disconnectWhenFinished();
        }

        final HttpData content = res.content();
        content.touch(reqCtx);
        // An aggregated response always has empty content if its status.isContentAlwaysEmpty() is true.
        assert !res.status().isContentAlwaysEmpty() || content.isEmpty();
        final boolean contentEmpty;
        if (content.isEmpty()) {
            contentEmpty = true;
        } else if (req.method() == HttpMethod.HEAD) {
            contentEmpty = true;
            // Need to release the body because we're not passing it over to the encoder.
            content.close();
        } else {
            contentEmpty = false;
        }

        final HttpHeaders trailers = mergeTrailers(res.trailers(), reqCtx.additionalResponseTrailers());
        final boolean trailersEmpty = trailers.isEmpty();

        if (reqCtx.sessionProtocol().isMultiplex() && !contentEmpty && headers.contentLength() == -1 &&
            (contentEncoder == null || !contentEncoder.isEncoding())) {
            // If a trailers is set, a content-length is automatically removed by
            // `ArmeriaHttpUtil.setOrRemoveContentLength()` when creating `AggregatedHttpResponse`.
            // However, in HTTP/2, a content-length could be set with a trailers.
            headers = headers.toBuilder()
                             .contentLength(content.length())
                             .build();
        }

        final HttpMethod method = reqCtx.method();
        if (!res.informationals().isEmpty()) {
            for (ResponseHeaders informational : res.informationals()) {
                responseEncoder.writeHeaders(id, streamId, informational,
                                             false, trailersEmpty, method);
            }
        }
        logBuilder().responseHeaders(headers);
        ChannelFuture future =
                responseEncoder.writeHeaders(id, streamId, headers, contentEmpty && trailersEmpty,
                                             trailersEmpty, method);
        if (!contentEmpty) {
            future = writeResponseData(content, trailersEmpty);
            if (future.isDone() && !future.isSuccess()) {
                return future;
            }
        }
        if (!trailersEmpty) {
            logBuilder().responseTrailers(trailers);
            future = writeResponseTrailers(trailers);
        }
        return future;
    }

    final ResponseHeaders prepareResponseHeaders(ResponseHeaders headers, boolean endOfStream) {
        final ContentPreviewerFactory factory = previewConfig.factory();
        if (factory != null && !headers.contains(HttpHeaderNames.CONTENT_ENCODING)) {
            previewer = new HttpContentPreviewer(reqCtx, factory, headers, false,
                                                 previewConfig.responsePreviewSanitizer());
        }
        return contentEncoder != null ? contentEncoder.prepareHeaders(reqCtx, headers, endOfStream) : headers;
    }

    final void resetForErrorResponse() {
        // The replacement response gets its own previewer and bypasses the failed content encoder.
        previewer = null;
        if (contentEncoder != null) {
            contentEncoder.release();
            contentEncoder = null;
        }
    }

    final ChannelFuture writeResponseData(HttpData data, boolean endOfStream) {
        if (contentEncoder != null && contentEncoder.isEncoding()) {
            try (HttpData originalData = data) {
                data = contentEncoder.encode(originalData, endOfStream);
                if (previewer != null) {
                    previewer.onData(originalData);
                }
            } catch (Exception cause) {
                return ctx.newFailedFuture(cause);
            }
        } else if (previewer != null) {
            previewer.onData(data);
        }
        logBuilder().increaseResponseLength(data);
        return responseEncoder.writeData(req.id(), req.streamId(), data, endOfStream);
    }

    final ChannelFuture writeResponseTrailers(HttpHeaders trailers) {
        if (contentEncoder != null) {
            final HttpData lastData;
            try {
                lastData = contentEncoder.finishEncoding();
            } catch (Exception cause) {
                return ctx.newFailedFuture(cause);
            }
            if (!lastData.isEmpty()) {
                logBuilder().increaseResponseLength(lastData);
                final ChannelFuture future =
                        responseEncoder.writeData(req.id(), req.streamId(), lastData, false);
                if (future.isDone() && !future.isSuccess()) {
                    return future;
                }
            } else {
                lastData.close();
            }
        }
        return responseEncoder.writeTrailers(req.id(), req.streamId(), trailers);
    }

    final CompletableFuture<AggregatedHttpResponse> toAggregatedHttpResponse(HttpResponseException cause) {
        return cause.httpResponse().aggregate(ctx.executor());
    }

    final AggregatedHttpResponse toAggregatedHttpResponse(HttpStatusException cause) {
        final HttpStatus status = cause.httpStatus();
        final Throwable cause0 = firstNonNull(cause.getCause(), cause);
        final ServiceConfig serviceConfig = reqCtx.config();
        final AggregatedHttpResponse response = serviceConfig.errorHandler()
                                                             .renderStatus(reqCtx, req.headers(), status,
                                                                           null, cause0);
        assert response != null;
        return response;
    }

    final void endLogRequestAndResponse(@Nullable Throwable cause) {
        if (cause != null) {
            logBuilder().endRequest(cause);
            logBuilder().endResponse(cause);
        } else {
            logBuilder().endRequest();
            logBuilder().endResponse();
        }
    }

    /**
     * Schedules a request timeout.
     */
    final void scheduleTimeout() {
        // Schedule the initial request timeout with the timeoutNanos in the CancellationScheduler
        reqCtx.requestCancellationScheduler().updateTask(newCancellationTask());
        reqCtx.requestCancellationScheduler().start();
    }

    /**
     * Clears the scheduled request timeout.
     */
    final void clearTimeout() {
        reqCtx.requestCancellationScheduler().cancelScheduled();
    }

    final CancellationTask newCancellationTask() {
        return new CancellationTask() {
            @Override
            public boolean canSchedule() {
                return !isDone();
            }

            @Override
            public void run(Throwable cause) {
                if (ctx.executor().inEventLoop()) {
                    doCancel(cause);
                } else {
                    ctx.executor().execute(() -> doCancel(cause));
                }
            }

            private void doCancel(Throwable cause) {
                if (isDone()) {
                    return;
                }

                if (cause instanceof ClosedStreamException) {
                    // A stream or connection was already closed by a client
                    fail(cause);
                } else {
                    req.abortResponse(cause, false);
                }
            }
        };
    }

    final HttpService service() {
        return reqCtx.config().service();
    }

    final RequestLogBuilder logBuilder() {
        return reqCtx.logBuilder();
    }
}
