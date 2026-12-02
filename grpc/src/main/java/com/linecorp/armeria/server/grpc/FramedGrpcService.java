/*
 * Copyright 2016 LINE Corporation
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

package com.linecorp.armeria.server.grpc;

import static com.google.common.base.MoreObjects.firstNonNull;
import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static com.linecorp.armeria.internal.common.grpc.GrpcExchangeTypeUtil.toExchangeType;
import static java.util.Objects.requireNonNull;

import java.time.Duration;
import java.util.AbstractMap.SimpleImmutableEntry;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.primitives.Ints;
import com.google.common.util.concurrent.MoreExecutors;

import com.linecorp.armeria.common.ExchangeType;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.common.ResponseHeadersBuilder;
import com.linecorp.armeria.common.SerializationFormat;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.grpc.GrpcJsonMarshaller;
import com.linecorp.armeria.common.grpc.GrpcSerializationFormats;
import com.linecorp.armeria.common.grpc.protocol.ArmeriaMessageDeframer;
import com.linecorp.armeria.common.grpc.protocol.GrpcHeaderNames;
import com.linecorp.armeria.common.logging.RequestLogProperty;
import com.linecorp.armeria.common.util.Exceptions;
import com.linecorp.armeria.common.util.SafeCloseable;
import com.linecorp.armeria.common.util.TimeoutMode;
import com.linecorp.armeria.internal.common.grpc.InternalGrpcExceptionHandler;
import com.linecorp.armeria.internal.common.grpc.MetadataUtil;
import com.linecorp.armeria.internal.common.grpc.TimeoutHeaderUtil;
import com.linecorp.armeria.internal.server.grpc.AbstractServerCall;
import com.linecorp.armeria.internal.server.grpc.ServerStatusAndMetadata;
import com.linecorp.armeria.server.AbstractHttpService;
import com.linecorp.armeria.server.HttpResponseException;
import com.linecorp.armeria.server.HttpStatusException;
import com.linecorp.armeria.server.Route;
import com.linecorp.armeria.server.RoutingContext;
import com.linecorp.armeria.server.ServiceConfig;
import com.linecorp.armeria.server.ServiceOptions;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.server.grpc.HttpJsonTranscoderBuilder.HttpJsonGrpcMethod;

import io.grpc.Codec.Identity;
import io.grpc.CompressorRegistry;
import io.grpc.DecompressorRegistry;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCall.Listener;
import io.grpc.ServerMethodDefinition;
import io.grpc.ServerServiceDefinition;
import io.grpc.ServiceDescriptor;
import io.grpc.Status;
import io.netty.util.AttributeKey;

/**
 * The framed {@link GrpcService} implementation.
 */
final class FramedGrpcService extends AbstractHttpService implements GrpcService {

    private static final Logger logger = LoggerFactory.getLogger(FramedGrpcService.class);
    static final Listener<?> EMPTY_LISTENER = new EmptyListener<>();

    static final AttributeKey<Boolean> GRPC_USE_BLOCKING_EXECUTOR =
            AttributeKey.valueOf(FramedGrpcService.class, "GRPC_USE_BLOCKING_EXECUTOR");

    /**
     * Set when a {@link GrpcTimeoutPolicy} decided the deadline this request is scheduled against.
     */
    private static final AttributeKey<Boolean> DEADLINE_FROM_POLICY =
            AttributeKey.valueOf(FramedGrpcService.class, "DEADLINE_FROM_POLICY");

    private static Map<String, GrpcJsonMarshaller> getJsonMarshallers(
            HandlerRegistry registry,
            Set<SerializationFormat> supportedSerializationFormats,
            Function<? super ServiceDescriptor, ? extends GrpcJsonMarshaller> jsonMarshallerFactory) {
        if (supportedSerializationFormats.stream().noneMatch(GrpcSerializationFormats::isJson)) {
            return ImmutableMap.of();
        } else {
            try {
                return registry.services().stream()
                               .map(ServerServiceDefinition::getServiceDescriptor)
                               .distinct()
                               .collect(toImmutableMap(ServiceDescriptor::getName, jsonMarshallerFactory));
            } catch (Exception e) {
                logger.warn("Failed to instantiate a JSON marshaller. Consider disabling gRPC-JSON " +
                            "serialization with {}.supportedSerializationFormats() " +
                            "or using {}.ofGson() instead.",
                            GrpcServiceBuilder.class.getName(), GrpcJsonMarshaller.class.getName(), e);
                return ImmutableMap.of();
            }
        }
    }

    private final HandlerRegistry registry;
    private final Set<Route> routes;
    private final Map<String, ExchangeType> exchangeTypes;
    private final DecompressorRegistry decompressorRegistry;
    private final CompressorRegistry compressorRegistry;
    private final Set<SerializationFormat> supportedSerializationFormats;
    private final Map<String, GrpcJsonMarshaller> jsonMarshallers;
    @Nullable
    private final ProtoReflectionServiceInterceptor protoReflectionServiceInterceptor;
    private final int maxResponseMessageLength;
    private final boolean useBlockingTaskExecutor;
    private final boolean unsafeWrapRequestBuffers;
    private final GrpcTimeoutPolicy timeoutPolicy;
    private final boolean useMethodMarshaller;
    private final String advertisedEncodingsHeader;
    private final Map<SerializationFormat, ResponseHeaders> defaultHeaders;
    @Nullable
    private final GrpcHealthCheckService grpcHealthCheckService;

    private int maxRequestMessageLength;
    private final boolean lookupMethodFromAttribute;
    private final boolean autoCompression;
    private final boolean enableEnvoyHttp1Bridge;
    private final ServiceOptions serviceOptions;

    FramedGrpcService(HandlerRegistry registry,
                      DecompressorRegistry decompressorRegistry,
                      CompressorRegistry compressorRegistry,
                      Set<SerializationFormat> supportedSerializationFormats,
                      Function<? super ServiceDescriptor, ? extends GrpcJsonMarshaller> jsonMarshallerFactory,
                      @Nullable ProtoReflectionServiceInterceptor protoReflectionServiceInterceptor,
                      int maxRequestMessageLength, int maxResponseMessageLength,
                      boolean useBlockingTaskExecutor,
                      boolean unsafeWrapRequestBuffers,
                      GrpcTimeoutPolicy timeoutPolicy,
                      boolean lookupMethodFromAttribute,
                      @Nullable GrpcHealthCheckService grpcHealthCheckService,
                      boolean autoCompression, boolean useMethodMarshaller,
                      boolean enableEnvoyHttp1Bridge) {
        this.registry = requireNonNull(registry, "registry");
        routes = ImmutableSet.copyOf(registry.methodsByRoute().keySet());
        exchangeTypes = registry.methods().entrySet().stream()
                                .collect(toImmutableMap(e -> '/' + e.getKey(),
                                                        e -> toExchangeType(
                                                                e.getValue().getMethodDescriptor().getType())));
        this.decompressorRegistry = requireNonNull(decompressorRegistry, "decompressorRegistry");
        this.compressorRegistry = requireNonNull(compressorRegistry, "compressorRegistry");
        this.supportedSerializationFormats = supportedSerializationFormats;
        this.timeoutPolicy = requireNonNull(timeoutPolicy, "timeoutPolicy");
        jsonMarshallers = getJsonMarshallers(registry, supportedSerializationFormats, jsonMarshallerFactory);
        this.protoReflectionServiceInterceptor = protoReflectionServiceInterceptor;
        this.maxRequestMessageLength = maxRequestMessageLength;
        this.maxResponseMessageLength = maxResponseMessageLength;
        this.useBlockingTaskExecutor = useBlockingTaskExecutor;
        this.unsafeWrapRequestBuffers = unsafeWrapRequestBuffers;
        this.lookupMethodFromAttribute = lookupMethodFromAttribute;
        this.autoCompression = autoCompression;
        this.useMethodMarshaller = useMethodMarshaller;
        this.enableEnvoyHttp1Bridge = enableEnvoyHttp1Bridge;

        advertisedEncodingsHeader = String.join(",", decompressorRegistry.getAdvertisedMessageEncodings());

        defaultHeaders = supportedSerializationFormats
                .stream()
                .map(format -> {
                    final ResponseHeadersBuilder builder =
                            ResponseHeaders
                                    .builder(HttpStatus.OK)
                                    .contentType(format.mediaType())
                                    .add(GrpcHeaderNames.GRPC_ENCODING, Identity.NONE.getMessageEncoding());
                    if (!advertisedEncodingsHeader.isEmpty()) {
                        builder.add(GrpcHeaderNames.GRPC_ACCEPT_ENCODING, advertisedEncodingsHeader);
                    }
                    return new SimpleImmutableEntry<>(format, builder.build());
                })
                .collect(toImmutableMap(Entry::getKey, Entry::getValue));
        this.grpcHealthCheckService = grpcHealthCheckService;
        serviceOptions = ServiceOptions.builder()
                                       .errorHandler(this::onServiceException)
                                       .build();
    }

    @Override
    public ServiceOptions options() {
        return serviceOptions;
    }

    /**
     * Renders a failure that reached the service as gRPC trailers.
     *
     * <p>A request can fail before gRPC installs its own cancellation listener, e.g. when it is timed out
     * while a blocking interceptor is running. The request is then aborted before a response has started,
     * and the default handler renders an HTTP response that a gRPC client cannot read; a timeout becomes
     * an HTTP 503, which the client reports as {@code UNAVAILABLE}, suggesting the call is safe to retry.
     */
    @Nullable
    private HttpResponse onServiceException(ServiceRequestContext ctx, Throwable cause) {
        final Throwable peeled = Exceptions.peel(cause);
        if (peeled instanceof HttpStatusException || peeled instanceof HttpResponseException) {
            // The service asked for a particular HTTP response, so let the default handler render it.
            return null;
        }
        if (ctx.log().isAvailable(RequestLogProperty.RESPONSE_HEADERS)) {
            // A response has already started, so gRPC has installed its cancellation listener and reports
            // the failure through the call itself.
            return null;
        }
        if (Boolean.TRUE.equals(ctx.attr(UnframedGrpcSupport.IS_UNFRAMED_GRPC))) {
            // An unframed request expects a plain HTTP response, which UnframedGrpcResponseHandler builds
            // from the status the default handler renders.
            return null;
        }
        final SerializationFormat serializationFormat = findSerializationFormat(ctx.request().contentType());
        final ServerMethodDefinition<?, ?> method = methodDefinition(ctx);
        if (serializationFormat == null || method == null) {
            // Nothing says how to serialize a gRPC response, so leave it to the default handler.
            return null;
        }
        // A deadline the policy decided, whether it came from the client or from the 'max' it is bounded
        // by, is a gRPC deadline, so report DEADLINE_EXCEEDED; that is also what a negative offset promises,
        // which a client cannot derive on its own because its own deadline has not passed yet. Anything
        // else is left UNKNOWN for the exception handler to map, which turns a server-side timeout into
        // CANCELLED, and a client whose deadline has expired turns that into DEADLINE_EXCEEDED on its side.
        final Status status = Boolean.TRUE.equals(ctx.attr(DEADLINE_FROM_POLICY)) ?
                              Status.DEADLINE_EXCEEDED.withCause(peeled) : Status.fromThrowable(peeled);
        return failRequest(ctx, method, serializationFormat, status, peeled);
    }

    @Override
    public ExchangeType exchangeType(RoutingContext routingContext) {
        // An invalid path will be handled later by 'doPost()'.
        return firstNonNull(exchangeTypes.get(routingContext.result().routingResult().path()),
                            ExchangeType.BIDI_STREAMING);
    }

    @Override
    protected HttpResponse doPost(ServiceRequestContext ctx, HttpRequest req) throws Exception {
        final MediaType contentType = req.contentType();
        final SerializationFormat serializationFormat = findSerializationFormat(contentType);
        if (serializationFormat == null) {
            return HttpResponse.of(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                                   MediaType.PLAIN_TEXT_UTF_8,
                                   "Missing or invalid Content-Type header.");
        }

        ctx.logBuilder().serializationFormat(serializationFormat);

        final ServerMethodDefinition<?, ?> method = methodDefinition(ctx);
        if (method == null) {
            final ResponseHeaders defaultHeaders = this.defaultHeaders.get(serializationFormat);
            assert defaultHeaders != null;
            return HttpResponse.of(
                    (ResponseHeaders) AbstractServerCall.statusToTrailers(
                            ctx,
                            defaultHeaders.toBuilder(),
                            Status.UNIMPLEMENTED.withDescription(
                                    "Method not found: " + ctx.config().route().patternString()),
                            new Metadata()));
        }

        final String timeoutHeader = req.headers().get(GrpcHeaderNames.GRPC_TIMEOUT);
        if (timeoutHeader != null) {
            final long timeoutNanos;
            try {
                timeoutNanos = TimeoutHeaderUtil.fromHeaderValue(timeoutHeader);
            } catch (IllegalArgumentException e) {
                return failRequest(ctx, method, serializationFormat, Status.INVALID_ARGUMENT.withCause(e), e);
            }
            if (timeoutNanos < 0) {
                // A 'TimeoutValue' is a positive integer, so a negative one is a malformed header, which must
                // not reach a GrpcTimeoutPolicy where a negative timeout means something else.
                // https://github.com/grpc/grpc/blob/master/doc/PROTOCOL-HTTP2.md#requests
                final IllegalArgumentException cause =
                        new IllegalArgumentException("negative timeout: " + timeoutHeader);
                return failRequest(ctx, method, serializationFormat,
                                   Status.INVALID_ARGUMENT.withCause(cause), cause);
            }
            // As per the Armeria convention, a zero timeout means no timeout, which is what an absent header
            // means as well.
            final Duration clientTimeout = timeoutNanos == 0 ? null : Duration.ofNanos(timeoutNanos);
            if (!applyTimeout(ctx, method, clientTimeout)) {
                return failRequest(ctx, serializationFormat, Status.DEADLINE_EXCEEDED);
            }
        } else if (!Boolean.TRUE.equals(ctx.attr(UnframedGrpcSupport.IS_UNFRAMED_GRPC))) {
            // For framed gRPC, as per gRPC specification, if timeout is omitted a server should assume
            // an infinite timeout.
            // https://github.com/grpc/grpc/blob/master/doc/PROTOCOL-HTTP2.md#protocol
            if (!applyTimeout(ctx, method, null)) {
                return failRequest(ctx, serializationFormat, Status.DEADLINE_EXCEEDED);
            }
        }
        // For unframed gRPC without the header, the timeout configured for the service is used.

        ctx.logBuilder().defer(RequestLogProperty.REQUEST_CONTENT,
                               RequestLogProperty.RESPONSE_CONTENT);

        final HttpResponse res;
        if (method.getMethodDescriptor().getType() == MethodType.UNARY) {
            final CompletableFuture<HttpResponse> resFuture = new CompletableFuture<>();
            res = HttpResponse.of(resFuture);
            startCall(registry.simpleMethodName(method.getMethodDescriptor()), method, ctx, req, res,
                      resFuture, serializationFormat);
        } else {
            res = HttpResponse.streaming();
            startCall(registry.simpleMethodName(method.getMethodDescriptor()), method, ctx, req, res, null,
                      serializationFormat);
        }
        return res;
    }

    /**
     * Applies the timeout the {@link GrpcTimeoutPolicy} decided on, and returns {@code false} if the deadline
     * has already been exceeded.
     */
    private boolean applyTimeout(ServiceRequestContext ctx, ServerMethodDefinition<?, ?> method,
                                 @Nullable Duration clientTimeout) {
        final Duration timeout = timeoutPolicy.apply(ctx, method, clientTimeout);
        if (timeout == null) {
            ctx.clearRequestTimeout();
            return true;
        }
        if (timeout.isNegative()) {
            // Leave the request timeout alone, so that a timeout a decorator set is not replaced.
            return true;
        }
        if (timeout.isZero()) {
            return false;
        }
        ctx.setAttr(DEADLINE_FROM_POLICY, true);
        ctx.setRequestTimeout(TimeoutMode.SET_FROM_START, timeout);
        return true;
    }

    private HttpResponse failRequest(ServiceRequestContext ctx, ServerMethodDefinition<?, ?> method,
                                     SerializationFormat serializationFormat, Status status,
                                     Throwable cause) {
        final Metadata metadata = new Metadata();
        final InternalGrpcExceptionHandler exceptionHandler = registry.getExceptionHandler(method);
        assert exceptionHandler != null;
        final ResponseHeaders defaultHeaders = this.defaultHeaders.get(serializationFormat);
        assert defaultHeaders != null;
        final CompletableFuture<HttpResponse> future =
                exceptionHandler.handle(ctx, status, cause, metadata).thenApply(newStatus -> {
                    final ResponseHeaders headers =
                            (ResponseHeaders) AbstractServerCall.statusToTrailers(
                                    ctx, defaultHeaders.toBuilder(), newStatus, metadata);
                    return HttpResponse.of(headers);
                });
        return HttpResponse.of(future);
    }

    /**
     * Returns a response that fails the request with the specified {@link Status}, without consulting the
     * exception handlers, because there is no exception to handle.
     */
    private HttpResponse failRequest(ServiceRequestContext ctx, SerializationFormat serializationFormat,
                                     Status status) {
        final ResponseHeaders defaultHeaders = this.defaultHeaders.get(serializationFormat);
        assert defaultHeaders != null;
        return HttpResponse.of(
                (ResponseHeaders) AbstractServerCall.statusToTrailers(
                        ctx, defaultHeaders.toBuilder(), status, new Metadata()));
    }

    private <I, O> void startCall(
            String simpleMethodName,
            ServerMethodDefinition<I, O> methodDef,
            ServiceRequestContext ctx,
            HttpRequest req,
            HttpResponse res,
            @Nullable CompletableFuture<HttpResponse> resFuture,
            SerializationFormat serializationFormat) {
        final MethodDescriptor<I, O> methodDescriptor = methodDef.getMethodDescriptor();
        final Executor blockingExecutor;
        if (useBlockingTaskExecutor || registry.needToUseBlockingTaskExecutor(methodDef)) {
            ctx.setAttr(GRPC_USE_BLOCKING_EXECUTOR, true);
            blockingExecutor = MoreExecutors.newSequentialExecutor(ctx.blockingTaskExecutor());
        } else {
            ctx.setAttr(GRPC_USE_BLOCKING_EXECUTOR, false);
            blockingExecutor = null;
        }
        final AbstractServerCall<I, O> call = newServerCall(simpleMethodName, methodDef, ctx, req,
                                                            res, resFuture, serializationFormat,
                                                            blockingExecutor);
        if (blockingExecutor != null) {
            blockingExecutor.execute(() -> startCall(methodDef, ctx, req, methodDescriptor, call));
        } else {
            try (SafeCloseable ignored = ctx.push()) {
                startCall(methodDef, ctx, req, methodDescriptor, call);
            }
        }
    }

    private static <I, O> void startCall(ServerMethodDefinition<I, O> methodDef, ServiceRequestContext ctx,
                                         HttpRequest req, MethodDescriptor<I, O> methodDescriptor,
                                         AbstractServerCall<I, O> call) {
        final Listener<I> listener;
        final Metadata headers = MetadataUtil.copyFromHeaders(req.headers());
        try {
            listener = methodDef.getServerCallHandler()
                                .startCall(call, headers);
        } catch (Throwable t) {
            call.setListener((Listener<I>) EMPTY_LISTENER);
            call.close(t);
            return;
        }
        if (listener == null) {
            // This will never happen for normal generated stubs but could conceivably happen for manually
            // constructed ones.
            throw new NullPointerException(
                    "startCall() returned a null listener for method " + methodDescriptor.getFullMethodName());
        }

        call.setListener(listener);
        call.startDeframing();
        ctx.whenRequestCancelling().handle((cancellationCause, unused) -> {
            call.exceptionHandler().handle(ctx, cancellationCause).thenAccept(statusAndMetadata -> {
                call.close(new ServerStatusAndMetadata(statusAndMetadata.status(), statusAndMetadata.metadata(),
                                                       true));
            });
            return null;
        });
    }

    private <I, O> AbstractServerCall<I, O> newServerCall(
            String simpleMethodName, ServerMethodDefinition<I, O> methodDef,
            ServiceRequestContext ctx, HttpRequest req,
            HttpResponse res, @Nullable CompletableFuture<HttpResponse> resFuture,
            SerializationFormat serializationFormat, @Nullable Executor blockingExecutor) {

        final MethodDescriptor<I, O> methodDescriptor = methodDef.getMethodDescriptor();
        final InternalGrpcExceptionHandler exceptionHandler =
                registry.getExceptionHandler(methodDef);
        assert exceptionHandler != null;
        final GrpcJsonMarshaller jsonMarshaller = jsonMarshallers.get(methodDescriptor.getServiceName());
        final ResponseHeaders defaultHeaders = this.defaultHeaders.get(serializationFormat);
        assert defaultHeaders != null;

        if (methodDescriptor.getType() == MethodType.UNARY) {
            assert resFuture != null;
            return new UnaryServerCall<>(
                    req,
                    methodDescriptor,
                    simpleMethodName,
                    compressorRegistry,
                    decompressorRegistry,
                    res,
                    resFuture,
                    maxRequestMessageLength,
                    maxResponseMessageLength,
                    ctx,
                    serializationFormat,
                    jsonMarshaller,
                    unsafeWrapRequestBuffers,
                    defaultHeaders,
                    exceptionHandler,
                    blockingExecutor,
                    autoCompression,
                    useMethodMarshaller,
                    enableEnvoyHttp1Bridge);
        } else {
            return new StreamingServerCall<>(
                    req,
                    methodDescriptor,
                    simpleMethodName,
                    compressorRegistry,
                    decompressorRegistry,
                    (HttpResponseWriter) res,
                    maxRequestMessageLength,
                    maxResponseMessageLength,
                    ctx,
                    serializationFormat,
                    jsonMarshaller,
                    unsafeWrapRequestBuffers,
                    defaultHeaders,
                    exceptionHandler,
                    blockingExecutor,
                    autoCompression,
                    useMethodMarshaller);
        }
    }

    @Override
    public void serviceAdded(ServiceConfig cfg) {
        if (maxRequestMessageLength == ArmeriaMessageDeframer.NO_MAX_INBOUND_MESSAGE_SIZE) {
            maxRequestMessageLength = Ints.saturatedCast(cfg.maxRequestLength());
        }

        if (protoReflectionServiceInterceptor != null) {
            final Map<String, ServerServiceDefinition> grpcServices =
                    cfg.server().config().virtualHosts().stream()
                       .flatMap(host -> host.serviceConfigs().stream())
                       .map(serviceConfig -> serviceConfig.service().as(FramedGrpcService.class))
                       .filter(Objects::nonNull)
                       .flatMap(service -> service.services().stream())
                       // Armeria allows the same service to be registered multiple times at different
                       // paths, but proto reflection service only supports a single instance of each
                       // service so we dedupe here.
                       .collect(toImmutableMap(def -> def.getServiceDescriptor().getName(),
                                               Function.identity(),
                                               (a, b) -> a));
            protoReflectionServiceInterceptor.setServer(newDummyServer(grpcServices));
        }

        if (grpcHealthCheckService != null) {
            grpcHealthCheckService.serviceAdded(cfg);
        }
    }

    @Nullable
    @Override
    public ServerMethodDefinition<?, ?> methodDefinition(ServiceRequestContext ctx) {
        ServerMethodDefinition<?, ?> methodDef = null;
        if (lookupMethodFromAttribute) {
            methodDef = attrMethodDefinition(ctx);
        }
        if (methodDef != null) {
            return methodDef;
        }
        methodDef = GrpcService.super.methodDefinition(ctx);
        if (methodDef != null) {
            return methodDef;
        }
        if (!lookupMethodFromAttribute) {
            // framed grpc may be used as a delegate of DelegatingHttpJsonTranscodingService
            methodDef = attrMethodDefinition(ctx);
        }
        return methodDef;
    }

    @Nullable
    private ServerMethodDefinition<?, ?> attrMethodDefinition(ServiceRequestContext ctx) {
        final HttpJsonGrpcMethod httpJsonGrpcMethod = ctx.attr(
                HttpJsonTranscoder.HTTP_JSON_GRPC_METHOD_INFO);
        if (httpJsonGrpcMethod != null) {
            if (httpJsonGrpcMethod.definition != null) {
                return httpJsonGrpcMethod.definition;
            }
            return registry.lookupMethod(httpJsonGrpcMethod.descriptor);
        }
        return null;
    }

    private static Server newDummyServer(Map<String, ServerServiceDefinition> grpcServices) {
        return new Server() {
            @Override
            public Server start() {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<ServerServiceDefinition> getServices() {
                return ImmutableList.copyOf(grpcServices.values());
            }

            @Override
            public List<ServerServiceDefinition> getImmutableServices() {
                // NB: This will probably go away in favor of just getServices above, so we
                // implement both the same.
                // https://github.com/grpc/grpc-java/issues/4600
                return getServices();
            }

            @Override
            public List<ServerServiceDefinition> getMutableServices() {
                // Armeria does not have the concept of mutable services.
                return ImmutableList.of();
            }

            @Override
            public Server shutdown() {
                throw new UnsupportedOperationException();
            }

            @Override
            public Server shutdownNow() {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean isShutdown() {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean isTerminated() {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void awaitTermination() {
                throw new UnsupportedOperationException();
            }
        };
    }

    @Override
    public boolean isFramed() {
        return true;
    }

    @Override
    public List<ServerServiceDefinition> services() {
        final List<ServerServiceDefinition> services = registry.services();
        assert services instanceof ImmutableList;
        return services;
    }

    @Override
    public Map<String, ServerMethodDefinition<?, ?>> methods() {
        return registry.methods();
    }

    @Override
    public Map<Route, ServerMethodDefinition<?, ?>> methodsByRoute() {
        return registry.methodsByRoute();
    }

    @Override
    public Set<SerializationFormat> supportedSerializationFormats() {
        return supportedSerializationFormats;
    }

    @Nullable
    private SerializationFormat findSerializationFormat(@Nullable MediaType contentType) {
        if (contentType == null) {
            return null;
        }

        for (SerializationFormat format : supportedSerializationFormats) {
            if (format.isAccepted(contentType)) {
                return format;
            }
        }

        return null;
    }

    @Override
    public Set<Route> routes() {
        return routes;
    }

    private static class EmptyListener<T> extends ServerCall.Listener<T> {}
}
