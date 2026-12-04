/*
 * Copyright 2019 LINE Corporation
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
package com.linecorp.armeria.client;

import static com.google.common.base.Preconditions.checkArgument;
import static com.linecorp.armeria.client.ClientFactoryBuilder.MIN_MAX_CONNECTION_AGE_MILLIS;
import static java.util.Objects.requireNonNull;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Arrays;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import com.linecorp.armeria.client.proxy.ProxyConfig;
import com.linecorp.armeria.client.proxy.ProxyConfigSelector;
import com.linecorp.armeria.common.CommonPools;
import com.linecorp.armeria.common.Flags;
import com.linecorp.armeria.common.Http1HeaderNaming;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.TlsKeyPair;
import com.linecorp.armeria.common.TlsProvider;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.outlier.OutlierDetection;
import com.linecorp.armeria.common.util.AbstractOptions;
import com.linecorp.armeria.common.util.TlsEngineType;
import com.linecorp.armeria.internal.common.KeepAliveHandlerUtil;
import com.linecorp.armeria.internal.common.util.ChannelUtil;

import io.micrometer.core.instrument.MeterRegistry;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.resolver.AddressResolverGroup;

/**
 * A set of {@link ClientFactoryOption}s and their respective values.
 */
public final class ClientFactoryOptions
        extends AbstractOptions<ClientFactoryOption<Object>, ClientFactoryOptionValue<Object>> {

    /**
     * The worker {@link EventLoopGroup}.
     */
    public static final ClientFactoryOption<EventLoopGroup> WORKER_GROUP =
            ClientFactoryOption.define("WORKER_GROUP", CommonPools.workerGroup());

    /**
     * Whether to shut down the worker {@link EventLoopGroup} when the {@link ClientFactory} is closed.
     */
    public static final ClientFactoryOption<Boolean> SHUTDOWN_WORKER_GROUP_ON_CLOSE =
            ClientFactoryOption.define("SHUTDOWN_WORKER_GROUP_ON_CLOSE", false);

    /**
     * The factory that creates an {@link EventLoopScheduler} which is responsible for assigning an
     * {@link EventLoop} to handle a connection to the specified {@link Endpoint}.
     */
    public static final ClientFactoryOption<Function<? super EventLoopGroup, ? extends EventLoopScheduler>>
            EVENT_LOOP_SCHEDULER_FACTORY = ClientFactoryOption.define(
            "EVENT_LOOP_SCHEDULER_FACTORY",
            eventLoopGroup -> new DefaultEventLoopScheduler(eventLoopGroup, 0, 0, ImmutableList.of()));

    /**
     * The {@link Consumer} which can arbitrarily configure the {@link SslContextBuilder} that will be
     * applied to the SSL session.
     */
    public static final ClientFactoryOption<Consumer<? super SslContextBuilder>> TLS_CUSTOMIZER =
            ClientFactoryOption.define("TLS_CUSTOMIZER", b -> { /* no-op */ });

    /**
     * Whether to allow the bad cipher suites listed in
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#appendix-A">RFC7540</a> for TLS handshake.
     *
     * <p>Note that enabling this option increases the security risk of your connection.
     * Use it only when you must communicate with a legacy system that does not support
     * secure cipher suites.
     * See <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-9.2.2">Section 9.2.2, RFC7540</a> for
     * more information.
     *
     * @deprecated It's not recommended to enable this option. Use it only when you have no other way to
     *             communicate with an insecure peer than this.
     */
    @Deprecated
    public static final ClientFactoryOption<Boolean> TLS_ALLOW_UNSAFE_CIPHERS =
            ClientFactoryOption.define("tlsAllowUnsafeCiphers", Flags.tlsAllowUnsafeCiphers());

    /**
     * The {@link TlsEngineType} that will be used for processing TLS connections.
     */
    @UnstableApi
    public static final ClientFactoryOption<TlsEngineType> TLS_ENGINE_TYPE =
            ClientFactoryOption.define("tlsEngineType", Flags.tlsEngineType());

    /**
     * The {@link TlsProvider} which provides the {@link TlsKeyPair} to create the
     * {@link SslContext} for TLS handshake.
     */
    @UnstableApi
    public static final ClientFactoryOption<TlsProvider> TLS_PROVIDER =
            ClientFactoryOption.define("TLS_PROVIDER", NullTlsProvider.INSTANCE);

    /**
     * Ths {@link ClientTlsConfig} which is used to configure the client-side TLS.
     */
    @UnstableApi
    public static final ClientFactoryOption<ClientTlsConfig> TLS_CONFIG =
            ClientFactoryOption.define("TLS_CONFIG", ClientTlsConfig.NOOP);

    /**
     * The {@link ClientTlsProvider} which resolves TLS configuration per request.
     */
    @UnstableApi
    public static final ClientFactoryOption<ClientTlsProvider> CLIENT_TLS_PROVIDER =
            ClientFactoryOption.define("CLIENT_TLS_PROVIDER", NullClientTlsProvider.INSTANCE);

    /**
     * The factory that creates an {@link AddressResolverGroup} which resolves remote addresses into
     * {@link InetSocketAddress}es.
     */
    public static final ClientFactoryOption<Function<? super EventLoopGroup,
            ? extends AddressResolverGroup<? extends InetSocketAddress>>> ADDRESS_RESOLVER_GROUP_FACTORY =
            ClientFactoryOption.define("ADDRESS_RESOLVER_GROUP_FACTORY",
                                       eventLoopGroup -> new DnsResolverGroupBuilder().build(eventLoopGroup));

    /**
     * The {@link Predicate} which validates the IP address of a remote server.
     * If the predicate returns {@code false}, the request to the server will be rejected.
     * By default, all IP addresses are accepted.
     */
    @UnstableApi
    public static final ClientFactoryOption<Predicate<? super InetSocketAddress>> IP_ADDRESS_FILTER =
            ClientFactoryOption.define("IP_ADDRESS_FILTER", addr -> true);

    /**
     * The HTTP/2 <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.9.2">initial connection flow-control
     * window size</a>.
     */
    public static final ClientFactoryOption<Integer> HTTP2_INITIAL_CONNECTION_WINDOW_SIZE =
            ClientFactoryOption.define("HTTP2_INITIAL_CONNECTION_WINDOW_SIZE",
                                       Flags.defaultHttp2InitialConnectionWindowSize());

    /**
     * The <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.5.2">SETTINGS_INITIAL_WINDOW_SIZE</a>
     * for HTTP/2 stream-level flow control.
     */
    public static final ClientFactoryOption<Integer> HTTP2_INITIAL_STREAM_WINDOW_SIZE =
            ClientFactoryOption.define("HTTP2_INITIAL_STREAM_WINDOW_SIZE",
                                       Flags.defaultHttp2InitialStreamWindowSize());

    /**
     * The threshold ratio of the HTTP/2 stream flow-control window at which a
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.9">WINDOW_UPDATE</a> frame will be sent.
     * When the size of the flow-control window drops below the specified ratio (relative to the initial window
     * size), a {@code WINDOW_UPDATE} frame is triggered to replenish the window.
     */
    @UnstableApi
    public static final ClientFactoryOption<Float> HTTP2_STREAM_WINDOW_UPDATE_RATIO =
            ClientFactoryOption.define("HTTP2_STREAM_WINDOW_UPDATE_RATIO",
                                       Flags.defaultHttp2StreamWindowUpdateRatio());

    /**
     * The <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.5.2">SETTINGS_MAX_FRAME_SIZE</a>
     * that indicates the size of the largest frame payload that this client is willing to receive.
     */
    public static final ClientFactoryOption<Integer> HTTP2_MAX_FRAME_SIZE =
            ClientFactoryOption.define("HTTP2_MAX_FRAME_SIZE", Flags.defaultHttp2MaxFrameSize());

    /**
     * The HTTP/2 <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.5.2">SETTINGS_MAX_HEADER_LIST_SIZE</a>
     * that indicates the maximum size of header list that the client is prepared to accept, in octets.
     */
    public static final ClientFactoryOption<Long> HTTP2_MAX_HEADER_LIST_SIZE =
            ClientFactoryOption.define("HTTP2_MAX_HEADER_LIST_SIZE", Flags.defaultHttp2MaxHeaderListSize());

    /**
     * The maximum length of an HTTP/1 response initial line.
     */
    public static final ClientFactoryOption<Integer> HTTP1_MAX_INITIAL_LINE_LENGTH =
            ClientFactoryOption.define("HTTP1_MAX_INITIAL_LINE_LENGTH",
                                       Flags.defaultHttp1MaxInitialLineLength());

    /**
     * The maximum length of all headers in an HTTP/1 response.
     */
    public static final ClientFactoryOption<Integer> HTTP1_MAX_HEADER_SIZE =
            ClientFactoryOption.define("HTTP1_MAX_HEADER_SIZE", Flags.defaultHttp1MaxHeaderSize());

    /**
     * The maximum length of each chunk in an HTTP/1 response content.
     */
    public static final ClientFactoryOption<Integer> HTTP1_MAX_CHUNK_SIZE =
            ClientFactoryOption.define("HTTP1_MAX_CHUNK_SIZE", Flags.defaultHttp1MaxChunkSize());

    /**
     * The idle timeout of a socket connection in milliseconds.
     */
    public static final ClientFactoryOption<Long> IDLE_TIMEOUT_MILLIS =
            ClientFactoryOption.define("IDLE_TIMEOUT_MILLIS", Flags.defaultClientIdleTimeoutMillis());

    /**
     * If the idle timeout is reset when an HTTP/2 PING frame or the response of {@code "OPTIONS * HTTP/1.1"}
     * is received.
     */
    @UnstableApi
    public static final ClientFactoryOption<Boolean> KEEP_ALIVE_ON_PING =
            ClientFactoryOption.define("KEEP_ALIVE_ON_PING", Flags.defaultClientKeepAliveOnPing());

    /**
     * The PING interval in milliseconds.
     * When neither read nor write was performed for the specified period of time,
     * a <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.7">PING</a> frame is sent for HTTP/2
     * or an <a href="https://datatracker.ietf.org/doc/html/rfc7231#section-4.3.7">OPTIONS</a> request with
     * an asterisk ("*") is sent for HTTP/1.
     */
    public static final ClientFactoryOption<Long> PING_INTERVAL_MILLIS =
            ClientFactoryOption.define("PING_INTERVAL_MILLIS", Flags.defaultPingIntervalMillis());

    /**
     * The client-side max age of a connection for keep-alive in milliseconds.
     * If the value is greater than {@code 0}, a connection is disconnected after the specified
     * amount of time since the connection was established.
     * This option is disabled by default, which means unlimited.
     */
    public static final ClientFactoryOption<Long> MAX_CONNECTION_AGE_MILLIS =
            ClientFactoryOption.define("MAX_CONNECTION_AGE_MILLIS", clampedDefaultMaxClientConnectionAge());

    /**
     * The jitter rate applied to the client-side max connection age. The default is
     * {@link Flags#defaultMaxClientConnectionAgeJitterRate()}.
     *
     * @see ClientFactoryBuilder#maxConnectionAgeJitterRate(double)
     */
    @UnstableApi
    public static final ClientFactoryOption<Double> MAX_CONNECTION_AGE_JITTER_RATE =
            ClientFactoryOption.define("MAX_CONNECTION_AGE_JITTER_RATE",
                                       Flags.defaultMaxClientConnectionAgeJitterRate(),
                                       KeepAliveHandlerUtil::validateMaxConnectionAgeJitterRate,
                                       (oldValue, newValue) -> newValue);
     * Whether an HTTP/2 connection that reached its max connection age keeps serving requests until
     * a new connection to the same endpoint is established or fails to connect, so that the max age
     * rotation does not make a request wait for a new connection. The old connection is closed once its
     * new connection is ready. The connections to an endpoint are replaced one after another, so the old
     * connection may outlive its max age by the time it takes to establish a new connection for each
     * connection to that endpoint. Only a connection that served at least one request is replaced, so that
     * an endpoint that stopped receiving requests is not kept connected forever. HTTP/1 and WebSocket
     * connections are always closed at their max age.
     * This option has no effect unless {@link #MAX_CONNECTION_AGE_MILLIS} is set, and is disabled by
     * default.
     * How long before a connection reaches its max age the client opens a replacement connection to the same
     * endpoint, in milliseconds. {@code 0}, the default, disables the replacement. It must not be greater
     * than {@link #MAX_CONNECTION_AGE_MILLIS} unless the max age is disabled, or
     * {@link ClientFactoryBuilder#build()} fails.
     * The client-side max age of a connection, and how a connection is replaced before it reaches that age.
     * {@link ClientFactoryBuilder} keeps it consistent with {@link #MAX_CONNECTION_AGE_MILLIS}.
     * By default, the replacement is disabled.
     * Whether a connection that reaches its max connection age or its max number of requests stays
     * open until an attempt to open a replacement connection to the same endpoint completes, so that
     * requests do not wait for a new connection when it retires. The next request that uses the retiring
     * connection opens the replacement, so DNS changes and endpoint selection are respected. The retiring
     * connection waits for that request, and then for the attempt, for at most the connect timeout each,
     * so it retires at most twice the connect timeout late. A connection that no request selects in time is
     * not replaced. WebSocket connections are not replaced. This is disabled by default.
     *
     * @see ClientFactoryBuilder#replaceRetiringConnections(boolean)
     */
    @UnstableApi
    public static final ClientFactoryOption<Boolean> REPLACE_RETIRING_CONNECTIONS =
            ClientFactoryOption.define("REPLACE_RETIRING_CONNECTIONS", false);

    /**
     * The {@link OutlierDetection} which is used to detect unhealthy connections.
     * If an unhealthy connection is detected, it is disabled and a new connection will be created.
     * This option is disabled by default.
     */
    @UnstableApi
    public static final ClientFactoryOption<OutlierDetection> CONNECTION_OUTLIER_DETECTION =
            ClientFactoryOption.define("CONNECTION_OUTLIER_DETECTION", OutlierDetection.disabled());

    private static long clampedDefaultMaxClientConnectionAge() {
        final long connectionAgeMillis = Flags.defaultMaxClientConnectionAgeMillis();
        if (connectionAgeMillis > 0 && connectionAgeMillis < MIN_MAX_CONNECTION_AGE_MILLIS) {
            return MIN_MAX_CONNECTION_AGE_MILLIS;
        }
        return connectionAgeMillis;
    }

    /**
     * The client-side maximum allowed number of requests that can be sent through one connection.
     * This option is disabled by default, which means unlimited.
     */
    public static final ClientFactoryOption<Integer> MAX_NUM_REQUESTS_PER_CONNECTION =
            ClientFactoryOption.define("MAX_NUM_REQUESTS_PER_CONNECTION",
                                       Flags.defaultMaxClientNumRequestsPerConnection());

    /**
     * Whether to send an HTTP/2 preface string instead of an HTTP/1 upgrade request to negotiate
     * the protocol version of a cleartext HTTP connection.
     *
     * <p>Note that this option is only effective when the {@link SessionProtocol} of the {@link Endpoint} is
     * {@link SessionProtocol#HTTP}.
     * If the {@link SessionProtocol} is {@link SessionProtocol#HTTPS} or {@link SessionProtocol#H2}, ALPN will
     * be used. If the {@link SessionProtocol} is {@link SessionProtocol#H2C}, the client will
     * always use HTTP/2 connection preface.
     */
    public static final ClientFactoryOption<Boolean> USE_HTTP2_PREFACE =
            ClientFactoryOption.define("USE_HTTP2_PREFACE", Flags.defaultUseHttp2Preface());

    /**
     * Whether to use HTTP/1.1 instead of HTTP/2. If enabled, the client will not attempt to upgrade to
     * HTTP/2 for {@link SessionProtocol#HTTP} and {@link SessionProtocol#HTTPS}.
     */
    @UnstableApi
    public static final ClientFactoryOption<Boolean> PREFER_HTTP1 =
            ClientFactoryOption.define("PREFER_HTTP1", Flags.defaultPreferHttp1());

    /**
     * Whether to use HTTP/2 without ALPN. This is useful if you want to communicate with an HTTP/2
     * server over TLS but the server does not support ALPN.
     */
    @UnstableApi
    public static final ClientFactoryOption<Boolean> USE_HTTP2_WITHOUT_ALPN =
            ClientFactoryOption.define("USE_HTTP2_WITHOUT_ALPN", Flags.defaultUseHttp2WithoutAlpn());

    /**
     * Whether to use <a href="https://en.wikipedia.org/wiki/HTTP_pipelining">HTTP pipelining</a> for
     * HTTP/1 connections.
     */
    public static final ClientFactoryOption<Boolean> USE_HTTP1_PIPELINING =
            ClientFactoryOption.define("USE_HTTP1_PIPELINING", Flags.defaultUseHttp1Pipelining());

    /**
     * The listener which is notified on a connection pool event.
     */
    public static final ClientFactoryOption<ConnectionPoolListener> CONNECTION_POOL_LISTENER =
            ClientFactoryOption.define("CONNECTION_POOL_LISTENER", ConnectionPoolListener.noop());

    /**
     * The graceful connection shutdown timeout in milliseconds..
     */
    public static final ClientFactoryOption<Long> HTTP2_GRACEFUL_SHUTDOWN_TIMEOUT_MILLIS =
            ClientFactoryOption.define("HTTP2_GRACEFUL_SHUTDOWN_TIMEOUT_MILLIS",
                                       Flags.defaultClientHttp2GracefulShutdownTimeoutMillis());

    /**
     * The {@link MeterRegistry} which collects various stats.
     */
    public static final ClientFactoryOption<MeterRegistry> METER_REGISTRY =
            ClientFactoryOption.define("METER_REGISTRY", Flags.meterRegistry());

    /**
     * The {@link ProxyConfigSelector} which determines the {@link ProxyConfig} to be used.
     */
    public static final ClientFactoryOption<ProxyConfigSelector> PROXY_CONFIG_SELECTOR =
            ClientFactoryOption.define("PROXY_CONFIG_SELECTOR", ProxyConfigSelector.of(ProxyConfig.direct()));

    /**
     * The {@link Http1HeaderNaming} which converts a lower-cased HTTP/2 header name into
     * another HTTP/1 header name.
     */
    public static final ClientFactoryOption<Http1HeaderNaming> HTTP1_HEADER_NAMING =
            ClientFactoryOption.define("HTTP1_HEADER_NAMING", Http1HeaderNaming.ofDefault());

    /**
     * The {@link ChannelOption}s of the sockets created by the {@link ClientFactory}.
     */
    public static final ClientFactoryOption<Map<ChannelOption<?>, Object>> CHANNEL_OPTIONS =
            ClientFactoryOption.define("CHANNEL_OPTIONS", ImmutableMap.of(), newOptions -> {
                for (ChannelOption<?> channelOption : ChannelUtil.prohibitedOptions()) {
                    checkArgument(!newOptions.containsKey(channelOption),
                                  "prohibited channel option: %s", channelOption);
                }
                return newOptions;
            }, (oldValue, newValue) -> {
                final Map<ChannelOption<?>, Object> newOptions = newValue.value();
                if (newOptions.isEmpty()) {
                    return oldValue;
                }
                final Map<ChannelOption<?>, Object> oldOptions = oldValue.value();
                if (oldOptions.isEmpty()) {
                    return newValue;
                }
                final ImmutableMap.Builder<ChannelOption<?>, Object> builder =
                        ImmutableMap.builderWithExpectedSize(oldOptions.size() + newOptions.size());
                oldOptions.forEach((key, value) -> {
                    if (!newOptions.containsKey(key)) {
                        builder.put(key, value);
                    }
                });
                builder.putAll(newOptions);
                return newValue.option().newValue(builder.build());
            });

    /**
     * The {@link Consumer} that customizes the Netty {@link ChannelPipeline}.
     * This customizer is run right before {@link ChannelPipeline#connect(SocketAddress)}
     * is invoked by Armeria. This customizer is no-op by default.
     *
     * <p>Note that usage of this customizer is an advanced
     * feature and may produce unintended side effects, including complete
     * breakdown. It is not recommended if you are not familiar with
     * Armeria and Netty internals.
     */
    @UnstableApi
    public static final ClientFactoryOption<Consumer<? super ChannelPipeline>> CHANNEL_PIPELINE_CUSTOMIZER =
            ClientFactoryOption.define("CHANNEL_PIPELINE_CUSTOMIZER", v -> { /* no-op */ });

    private static final ClientFactoryOptions EMPTY = new ClientFactoryOptions(ImmutableList.of());

    /**
     * Returns an empty singleton {@link ClientFactoryOptions}.
     */
    public static ClientFactoryOptions of() {
        return EMPTY;
    }

    /**
     * Returns the {@link ClientFactoryOptions} with the specified {@link ClientFactoryOptionValue}s.
     */
    public static ClientFactoryOptions of(ClientFactoryOptionValue<?>... values) {
        requireNonNull(values, "values");
        if (values.length == 0) {
            return EMPTY;
        }
        return of(Arrays.asList(values));
    }

    /**
     * Returns the {@link ClientFactoryOptions} with the specified {@link ClientFactoryOptionValue}s.
     */
    public static ClientFactoryOptions of(Iterable<? extends ClientFactoryOptionValue<?>> values) {
        requireNonNull(values, "values");
        if (values instanceof ClientFactoryOptions) {
            return (ClientFactoryOptions) values;
        }
        return new ClientFactoryOptions(values);
    }

    /**
     * Merges the specified {@link ClientFactoryOptions} and {@link ClientFactoryOptionValue}s.
     *
     * @return the merged {@link ClientFactoryOptions}
     */
    public static ClientFactoryOptions of(ClientFactoryOptions baseOptions,
                                          ClientFactoryOptionValue<?>... additionalValues) {
        requireNonNull(baseOptions, "baseOptions");
        requireNonNull(additionalValues, "additionalValues");
        if (additionalValues.length == 0) {
            return baseOptions;
        }
        return new ClientFactoryOptions(baseOptions, Arrays.asList(additionalValues));
    }

    /**
     * Merges the specified {@link ClientFactoryOptions} and {@link ClientFactoryOptionValue}s.
     *
     * @return the merged {@link ClientFactoryOptions}
     */
    public static ClientFactoryOptions of(ClientFactoryOptions baseOptions,
                                          Iterable<? extends ClientFactoryOptionValue<?>> additionalValues) {
        requireNonNull(baseOptions, "baseOptions");
        requireNonNull(additionalValues, "additionalValues");
        return new ClientFactoryOptions(baseOptions, additionalValues);
    }

    private ClientFactoryOptions(Iterable<? extends ClientFactoryOptionValue<?>> values) {
        super(values);
    }

    private ClientFactoryOptions(ClientFactoryOptions baseOptions,
                                 Iterable<? extends ClientFactoryOptionValue<?>> additionalValues) {

        super(baseOptions, additionalValues);
    }

    /**
     * Returns the worker {@link EventLoopGroup}.
     */
    public EventLoopGroup workerGroup() {
        return get(WORKER_GROUP);
    }

    /**
     * Returns the flag whether to shut down the worker {@link EventLoopGroup}
     * when the {@link ClientFactory} is closed.
     */
    public boolean shutdownWorkerGroupOnClose() {
        return get(SHUTDOWN_WORKER_GROUP_ON_CLOSE);
    }

    /**
     * Returns the factory that creates an {@link EventLoopScheduler} which is responsible for assigning an
     * {@link EventLoop} to handle a connection to the specified {@link Endpoint}.
     */
    public Function<? super EventLoopGroup, ? extends EventLoopScheduler> eventLoopSchedulerFactory() {
        return get(EVENT_LOOP_SCHEDULER_FACTORY);
    }

    /**
     * Returns the {@link ChannelOption}s of the sockets created by the {@link ClientFactory}.
     */
    public Map<ChannelOption<?>, Object> channelOptions() {
        return get(CHANNEL_OPTIONS);
    }

    /**
     * Returns the {@link Consumer} which can arbitrarily configure the {@link SslContextBuilder} that will be
     * applied to the SSL session.
     */
    public Consumer<? super SslContextBuilder> tlsCustomizer() {
        return get(TLS_CUSTOMIZER);
    }

    /**
     * Returns the factory that creates an {@link AddressResolverGroup} which resolves remote addresses into
     * {@link InetSocketAddress}es.
     */
    public Function<? super EventLoopGroup,
            ? extends AddressResolverGroup<? extends InetSocketAddress>> addressResolverGroupFactory() {

        return get(ADDRESS_RESOLVER_GROUP_FACTORY);
    }

    /**
     * Returns the {@link Predicate} which validates the IP address of a remote server.
     */
    @UnstableApi
    public Predicate<InetSocketAddress> ipAddressFilter() {
        //noinspection unchecked
        return (Predicate<InetSocketAddress>) get(IP_ADDRESS_FILTER);
    }

    /**
     * Returns the HTTP/2 <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.9.2">initial connection
     * flow-control window size</a>.
     */
    public int http2InitialConnectionWindowSize() {
        return get(HTTP2_INITIAL_CONNECTION_WINDOW_SIZE);
    }

    /**
     * Returns the <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.5.2">SETTINGS_INITIAL_WINDOW_SIZE</a>
     * for HTTP/2 stream-level flow control.
     */
    public int http2InitialStreamWindowSize() {
        return get(HTTP2_INITIAL_STREAM_WINDOW_SIZE);
    }

    /**
     * Returns the threshold ratio of the HTTP/2 stream flow-control window at which a
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.9">WINDOW_UPDATE</a> frame will be sent.
     * When the size of the flow-control window drops below the specified ratio (relative to the initial window
     * size), a {@code WINDOW_UPDATE} frame is triggered to replenish the window.
     */
    @UnstableApi
    public float http2StreamWindowUpdateRatio() {
        return get(HTTP2_STREAM_WINDOW_UPDATE_RATIO);
    }

    /**
     * Returns the <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.5.2">SETTINGS_MAX_FRAME_SIZE</a>
     * that indicates the size of the largest frame payload that this client is willing to receive.
     */
    public int http2MaxFrameSize() {
        return get(HTTP2_MAX_FRAME_SIZE);
    }

    /**
     * Returns the HTTP/2 <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.5.2">
     * SETTINGS_MAX_HEADER_LIST_SIZE</a> that indicates the maximum size of header list
     * that the client is prepared to accept, in octets.
     */
    public long http2MaxHeaderListSize() {
        return get(HTTP2_MAX_HEADER_LIST_SIZE);
    }

    /**
     * Returns the maximum length of an HTTP/1 response initial line.
     */
    public int http1MaxInitialLineLength() {
        return get(HTTP1_MAX_INITIAL_LINE_LENGTH);
    }

    /**
     * Returns the maximum length of all headers in an HTTP/1 response.
     */
    public int http1MaxHeaderSize() {
        return get(HTTP1_MAX_HEADER_SIZE);
    }

    /**
     * Returns the maximum length of each chunk in an HTTP/1 response content.
     */
    public int http1MaxChunkSize() {
        return get(HTTP1_MAX_CHUNK_SIZE);
    }

    /**
     * Returns the idle timeout of a socket connection in milliseconds.
     */
    public long idleTimeoutMillis() {
        return get(IDLE_TIMEOUT_MILLIS);
    }

    /**
     * Returns whether to keep connection alive when an HTTP/2 PING frame or the response of
     * {@code "OPTIONS * HTTP/1.1"} is received.
     */
    @UnstableApi
    public boolean keepAliveOnPing() {
        return get(KEEP_ALIVE_ON_PING);
    }

    /**
     * Returns the PING interval in milliseconds.
     * When neither read nor write was performed for the specified period of time,
     * a <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.7">PING</a> frame is sent for HTTP/2
     * or an <a href="https://datatracker.ietf.org/doc/html/rfc7231#section-4.3.7">OPTIONS</a> request with
     * an asterisk ("*") is sent for HTTP/1.
     */
    public long pingIntervalMillis() {
        return get(PING_INTERVAL_MILLIS);
    }

    /**
     * Returns the client-side max age of a connection for keep-alive in milliseconds.
     * If the value is greater than {@code 0}, a connection is disconnected after the specified
     * amount of the time since the connection was established.
     */
    public long maxConnectionAgeMillis() {
        return get(MAX_CONNECTION_AGE_MILLIS);
    }

    /**
     * Returns the jitter rate applied to the client-side max connection age.
     *
     * @see ClientFactoryBuilder#maxConnectionAgeJitterRate(double)
     */
    @UnstableApi
    public double maxConnectionAgeJitterRate() {
        return get(MAX_CONNECTION_AGE_JITTER_RATE);
     * Returns whether an HTTP/2 connection that reached its max age keeps serving requests until a new
     * connection to the same endpoint is established.
     * Returns how long before a connection reaches its max age the client opens a replacement connection to
     * the same endpoint, in milliseconds. {@code 0} means the replacement is disabled.
     * Returns the client-side max age of a connection, and how a connection is replaced before it reaches
     * that age.
     * Returns whether a connection that reaches its max connection age or its max number of requests stays
     * open until an attempt to open a replacement connection to the same endpoint completes.
     *
     * @see #REPLACE_RETIRING_CONNECTIONS
     */
    @UnstableApi
    public boolean replaceRetiringConnections() {
        return get(REPLACE_RETIRING_CONNECTIONS);
    }

    /**
     * Returns the client-side maximum allowed number of requests that can be sent through one connection.
     */
    public int maxNumRequestsPerConnection() {
        return get(MAX_NUM_REQUESTS_PER_CONNECTION);
    }

    /**
     * Returns whether to try the HTTP/2 connection preface before the HTTP/1.1 upgrade request when
     * negotiating the protocol version of a cleartext HTTP connection. The client will try both
     * strategies before falling back to HTTP/1.1; this option only controls which strategy is
     * attempted first.
     *
     * <p>Note that this option is only effective when the {@link SessionProtocol} of the {@link Endpoint} is
     * {@link SessionProtocol#HTTP}.
     * If the {@link SessionProtocol} is {@link SessionProtocol#HTTPS} or {@link SessionProtocol#H2}, ALPN will
     * be used. If the {@link SessionProtocol} is {@link SessionProtocol#H2C}, the client will always use
     * HTTP/2 connection preface.
     */
    public boolean useHttp2Preface() {
        return get(USE_HTTP2_PREFACE);
    }

    /**
     * Returns whether to use HTTP/1.1 instead of HTTP/2 . If {@code true}, the client will not attempt to
     * upgrade to HTTP/2 for {@link SessionProtocol#HTTP} and {@link SessionProtocol#HTTPS}.
     */
    @UnstableApi
    public boolean preferHttp1() {
        return get(PREFER_HTTP1);
    }

    /**
     * Returns whether to use HTTP/2 over TLS without ALPN.
     */
    @UnstableApi
    public boolean useHttp2WithoutAlpn() {
        return get(USE_HTTP2_WITHOUT_ALPN);
    }

    /**
     * Returns whether to use <a href="https://en.wikipedia.org/wiki/HTTP_pipelining">HTTP pipelining</a> for
     * HTTP/1 connections.
     */
    public boolean useHttp1Pipelining() {
        return get(USE_HTTP1_PIPELINING);
    }

    /**
     * Returns the listener which is notified on a connection pool event.
     */
    public ConnectionPoolListener connectionPoolListener() {
        return get(CONNECTION_POOL_LISTENER);
    }

    /**
     * Returns the {@link OutlierDetection} which is used to detect unhealthy connections.
     */
    @UnstableApi
    public OutlierDetection connectionOutlierDetection() {
        return get(CONNECTION_OUTLIER_DETECTION);
    }

    /**
     * Returns the graceful connection shutdown timeout in milliseconds.
     */
    public long http2GracefulShutdownTimeoutMillis() {
        return get(HTTP2_GRACEFUL_SHUTDOWN_TIMEOUT_MILLIS);
    }

    /**
     * Returns the {@link MeterRegistry} which collects various stats.
     */
    public MeterRegistry meterRegistry() {
        return get(METER_REGISTRY);
    }

    /**
     * The {@link ProxyConfigSelector} which determines the {@link ProxyConfig} to be used.
     */
    public ProxyConfigSelector proxyConfigSelector() {
        return get(PROXY_CONFIG_SELECTOR);
    }

    /**
     * Returns the {@link Http1HeaderNaming} which converts a lower-cased HTTP/2 header name into
     * another header name. This is useful when communicating with a legacy system that only supports
     * case-sensitive HTTP/1 headers.
     */
    public Http1HeaderNaming http1HeaderNaming() {
        return get(HTTP1_HEADER_NAMING);
    }

    /**
     * Returns whether to allow the bad cipher suites listed in
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#appendix-A">RFC7540</a> for TLS handshake.
     *
     * <p>Note that enabling this option increases the security risk of your connection.
     * Use it only when you must communicate with a legacy system that does not support
     * secure cipher suites.
     * See <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-9.2.2">Section 9.2.2, RFC7540</a> for
     * more information.
     */
    public boolean tlsAllowUnsafeCiphers() {
        return get(TLS_ALLOW_UNSAFE_CIPHERS);
    }

    /**
     * Returns the {@link TlsEngineType} that will be used for processing TLS connections.
     */
    @UnstableApi
    public TlsEngineType tlsEngineType() {
        return get(TLS_ENGINE_TYPE);
    }

    /**
     * Returns the {@link TlsProvider} which provides the {@link TlsKeyPair} that is used to create the
     * {@link SslContext} for TLS handshake.
     */
    @UnstableApi
    public TlsProvider tlsProvider() {
        return get(TLS_PROVIDER);
    }

    /**
     * Returns the {@link ClientTlsConfig} which is used to configure the client-side {@link SslContext}.
     */
    @UnstableApi
    public ClientTlsConfig tlsConfig() {
        return get(TLS_CONFIG);
    }

    /**
     * Returns the {@link ClientTlsProvider} which resolves TLS configuration per request.
     */
    @UnstableApi
    public ClientTlsProvider clientTlsProvider() {
        return get(CLIENT_TLS_PROVIDER);
    }

    /**
     * The {@link Consumer} that customizes the Netty {@link ChannelPipeline}.
     * This customizer is run right before {@link ChannelPipeline#connect(SocketAddress)}
     * is invoked by Armeria. This customizer is no-op by default.
     *
     * <p>Note that usage of this customizer is an advanced
     * feature and may produce unintended side effects, including complete
     * breakdown. It is not recommended if you are not familiar with
     * Armeria and Netty internals.
     */
    @UnstableApi
    public Consumer<? super ChannelPipeline> channelPipelineCustomizer() {
        return get(CHANNEL_PIPELINE_CUSTOMIZER);
    }
}
