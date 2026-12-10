/*
 *  Copyright 2017 LINE Corporation
 *
 *  LINE Corporation licenses this file to you under the Apache License,
 *  version 2.0 (the "License"); you may not use this file except in compliance
 *  with the License. You may obtain a copy of the License at:
 *
 *    https://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *  WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *  License for the specific language governing permissions and limitations
 *  under the License.
 */

package com.linecorp.armeria.client;

import static com.google.common.base.MoreObjects.firstNonNull;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static io.netty.handler.codec.http2.Http2CodecUtil.DEFAULT_WINDOW_SIZE;
import static io.netty.handler.codec.http2.Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND;
import static io.netty.handler.codec.http2.Http2CodecUtil.MAX_FRAME_SIZE_UPPER_BOUND;
import static io.netty.handler.codec.http2.Http2CodecUtil.MAX_INITIAL_WINDOW_SIZE;
import static java.util.Objects.requireNonNull;

import java.io.File;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import javax.net.ssl.KeyManagerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.MoreObjects;
import com.google.common.base.MoreObjects.ToStringHelper;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.primitives.Ints;

import com.linecorp.armeria.client.proxy.ProxyConfig;
import com.linecorp.armeria.client.proxy.ProxyConfigSelector;
import com.linecorp.armeria.common.CommonPools;
import com.linecorp.armeria.common.Flags;
import com.linecorp.armeria.common.Http1HeaderNaming;
import com.linecorp.armeria.common.Request;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.TlsKeyPair;
import com.linecorp.armeria.common.TlsPeerVerifierFactory;
import com.linecorp.armeria.common.TlsProvider;
import com.linecorp.armeria.common.TlsSetters;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.outlier.OutlierDetection;
import com.linecorp.armeria.common.util.EventLoopGroups;
import com.linecorp.armeria.common.util.TlsEngineType;
import com.linecorp.armeria.internal.common.KeepAliveHandlerUtil;
import com.linecorp.armeria.internal.common.RequestContextUtil;
import com.linecorp.armeria.internal.common.util.ChannelUtil;

import io.micrometer.core.instrument.MeterRegistry;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.codec.http2.DefaultHttp2LocalFlowController;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.DefaultAddressResolverGroup;
import io.netty.resolver.dns.DnsNameResolverBuilder;

/**
 * Builds a new {@link ClientFactory}.
 *
 * <h2>Example</h2>
 * <pre>{@code
 * final ClientFactory factory =
 *         ClientFactory.builder()
 *                      // Set the connection timeout to 5 seconds.
 *                      .connectTimeoutMillis(5000)
 *                      // Set the socket send buffer to 1 MiB.
 *                      .socketOption(ChannelOption.SO_SNDBUF, 1048576)
 *                      // Disable certificate verification; never do this in production!
 *                      .tlsNoVerify()
 *                      .build();
 * }</pre>
 */
public final class ClientFactoryBuilder implements TlsSetters {

    private static final ClientFactoryOptionValue<Long> ZERO_PING_INTERVAL =
            ClientFactoryOptions.PING_INTERVAL_MILLIS.newValue(0L);

    @VisibleForTesting
    static final long MIN_PING_INTERVAL_MILLIS = 1000L;
    private static final ClientFactoryOptionValue<Long> MIN_PING_INTERVAL =
            ClientFactoryOptions.PING_INTERVAL_MILLIS.newValue(MIN_PING_INTERVAL_MILLIS);

    static final long MIN_MAX_CONNECTION_AGE_MILLIS = KeepAliveHandlerUtil.MIN_MAX_CONNECTION_AGE_MILLIS;

    static {
        RequestContextUtil.init();
    }

    private final Map<ClientFactoryOption<?>, ClientFactoryOptionValue<?>> options = new LinkedHashMap<>();

    // Netty-related properties:
    @Nullable
    private Consumer<DnsResolverGroupBuilder> dnsResolverGroupCustomizer;

    // Armeria-related properties:
    private int maxNumEventLoopsPerEndpoint;
    private int maxNumEventLoopsPerHttp1Endpoint;
    private final List<ToIntFunction<Endpoint>> maxNumEventLoopsFunctions = new ArrayList<>();
    private boolean tlsNoVerifySet;
    private final Set<String> insecureHosts = new HashSet<>();
    @Nullable
    private TlsProvider tlsProvider;
    @Nullable
    private ClientTlsProvider clientTlsProvider;
    @Nullable
    private ClientTlsConfig tlsConfig;
    private ClientTlsSpec clientTlsSpec = ClientTlsSpec.of();
    private boolean staticTlsSettingsSet;
    private boolean explicitTlsSpec;
    private boolean autoCloseConnectionPoolListener = true;

    ClientFactoryBuilder() {
        connectTimeoutMillis(Flags.defaultConnectTimeoutMillis());
    }

    /**
     * Sets the worker {@link EventLoopGroup} which is responsible for performing socket I/O and running
     * {@link Client#execute(ClientRequestContext, Request)}.
     * If not set, {@linkplain CommonPools#workerGroup() the common worker group} is used.
     *
     * @param shutdownOnClose whether to shut down the worker {@link EventLoopGroup}
     *                        when the {@link ClientFactory} is closed
     */
    public ClientFactoryBuilder workerGroup(EventLoopGroup workerGroup, boolean shutdownOnClose) {
        option(ClientFactoryOptions.WORKER_GROUP, requireNonNull(workerGroup, "workerGroup"));
        option(ClientFactoryOptions.SHUTDOWN_WORKER_GROUP_ON_CLOSE, shutdownOnClose);
        return this;
    }

    /**
     * Uses a newly created {@link EventLoopGroup} with the specified number of threads for
     * performing socket I/O and running {@link Client#execute(ClientRequestContext, Request)}.
     * The worker {@link EventLoopGroup} will be shut down when the {@link ClientFactory} is closed.
     *
     * @param numThreads the number of event loop threads
     */
    public ClientFactoryBuilder workerGroup(int numThreads) {
        return workerGroup(EventLoopGroups.newEventLoopGroup(numThreads), true);
    }

    /**
     * Sets the factory that creates an {@link EventLoopScheduler} which is responsible for assigning an
     * {@link EventLoop} to handle a connection to the specified {@link Endpoint}.
     */
    public ClientFactoryBuilder eventLoopSchedulerFactory(
            Function<? super EventLoopGroup, ? extends EventLoopScheduler> eventLoopSchedulerFactory) {
        requireNonNull(eventLoopSchedulerFactory, "eventLoopSchedulerFactory");
        checkState(maxNumEventLoopsPerHttp1Endpoint == 0 && maxNumEventLoopsPerEndpoint == 0 &&
                   maxNumEventLoopsFunctions.isEmpty(),
                   "Cannot set eventLoopSchedulerFactory when maxEventLoop per endpoint is specified.");
        option(ClientFactoryOptions.EVENT_LOOP_SCHEDULER_FACTORY, eventLoopSchedulerFactory);
        return this;
    }

    /**
     * Sets the maximum number of {@link EventLoop}s which will be used to handle HTTP/1.1 connections
     * except the ones specified by {@link #maxNumEventLoopsFunction(ToIntFunction)}.
     * {@value DefaultEventLoopScheduler#DEFAULT_MAX_NUM_EVENT_LOOPS} is used by default.
     */
    public ClientFactoryBuilder maxNumEventLoopsPerHttp1Endpoint(int maxNumEventLoopsPerEndpoint) {
        validateMaxNumEventLoopsPerEndpoint(maxNumEventLoopsPerEndpoint);
        maxNumEventLoopsPerHttp1Endpoint = maxNumEventLoopsPerEndpoint;
        return this;
    }

    /**
     * Sets the maximum number of {@link EventLoop}s which will be used to handle HTTP/2 connections
     * except the ones specified by {@link #maxNumEventLoopsFunction(ToIntFunction)}.
     * {@value DefaultEventLoopScheduler#DEFAULT_MAX_NUM_EVENT_LOOPS} is used by default.
     */
    public ClientFactoryBuilder maxNumEventLoopsPerEndpoint(int maxNumEventLoopsPerEndpoint) {
        validateMaxNumEventLoopsPerEndpoint(maxNumEventLoopsPerEndpoint);
        this.maxNumEventLoopsPerEndpoint = maxNumEventLoopsPerEndpoint;
        return this;
    }

    private void validateMaxNumEventLoopsPerEndpoint(int maxNumEventLoopsPerEndpoint) {
        checkArgument(maxNumEventLoopsPerEndpoint > 0,
                      "maxNumEventLoopsPerEndpoint: %s (expected: > 0)", maxNumEventLoopsPerEndpoint);
        checkState(!options.containsKey(ClientFactoryOptions.EVENT_LOOP_SCHEDULER_FACTORY),
                   "maxNumEventLoopsPerEndpoint() and eventLoopSchedulerFactory() are mutually exclusive.");
    }

    /**
     * Sets the {@link ToIntFunction} which takes an {@link Endpoint} and produces the maximum number of
     * {@link EventLoop}s which will be used to handle connections to the specified {@link Endpoint}.
     * The function should return {@code 0} or a negative value for the {@link Endpoint}s which it
     * doesn't want to handle. For example: <pre>{@code
     * ToIntFunction<Endpoint> function = endpoint -> {
     *     if (endpoint.equals(Endpoint.of("foo.com"))) {
     *         return 5;
     *     }
     *     if (endpoint.host().contains("bar.com")) {
     *         return Integer.MAX_VALUE; // The value will be clamped at the number of event loops.
     *     }
     *     return -1; // Should return 0 or a negative value to use the default value.
     * }
     * }</pre>
     */
    public ClientFactoryBuilder maxNumEventLoopsFunction(ToIntFunction<Endpoint> maxNumEventLoopsFunction) {
        checkState(!options.containsKey(ClientFactoryOptions.EVENT_LOOP_SCHEDULER_FACTORY),
                   "maxNumEventLoopsPerEndpoint() and eventLoopSchedulerFactory() are mutually exclusive.");
        maxNumEventLoopsFunctions.add(requireNonNull(maxNumEventLoopsFunction, "maxNumEventLoopsFunction"));
        return this;
    }

    /**
     * Sets the timeout of a socket connection attempt.
     */
    public ClientFactoryBuilder connectTimeout(Duration connectTimeout) {
        requireNonNull(connectTimeout, "connectTimeout");
        checkArgument(!connectTimeout.isZero() && !connectTimeout.isNegative(),
                      "connectTimeout: %s (expected: > 0)", connectTimeout);
        return connectTimeoutMillis(connectTimeout.toMillis());
    }

    /**
     * Sets the timeout of a socket connection attempt in milliseconds.
     */
    public ClientFactoryBuilder connectTimeoutMillis(long connectTimeoutMillis) {
        checkArgument(connectTimeoutMillis > 0,
                      "connectTimeoutMillis: %s (expected: > 0)", connectTimeoutMillis);
        return channelOption(ChannelOption.CONNECT_TIMEOUT_MILLIS,
                             Ints.saturatedCast(connectTimeoutMillis));
    }

    /**
     * Sets the options of sockets created by the {@link ClientFactory}.
     */
    public <T> ClientFactoryBuilder channelOption(ChannelOption<T> option, T value) {
        requireNonNull(option, "option");
        requireNonNull(value, "value");
        channelOptions(ImmutableMap.of(option, value));
        return this;
    }

    private void channelOptions(Map<ChannelOption<?>, Object> newChannelOptions) {
        @SuppressWarnings("unchecked")
        final ClientFactoryOptionValue<Map<ChannelOption<?>, Object>> castOptions =
                (ClientFactoryOptionValue<Map<ChannelOption<?>, Object>>) options.get(
                        ClientFactoryOptions.CHANNEL_OPTIONS);
        if (castOptions == null) {
            options.put(ClientFactoryOptions.CHANNEL_OPTIONS,
                        ClientFactoryOptions.CHANNEL_OPTIONS.newValue(ImmutableMap.copyOf(newChannelOptions)));
        } else {
            final ImmutableMap.Builder<ChannelOption<?>, Object> builder =
                    ImmutableMap.builderWithExpectedSize(newChannelOptions.size());
            castOptions.value().forEach((channelOption, value) -> {
                if (!newChannelOptions.containsKey(channelOption)) {
                    builder.put(channelOption, value);
                }
            });
            builder.putAll(newChannelOptions);

            options.put(ClientFactoryOptions.CHANNEL_OPTIONS,
                        ClientFactoryOptions.CHANNEL_OPTIONS.newValue(builder.build()));
        }
    }

    /**
     * Disables the verification of server's TLS certificate chain. If you want to disable verification for
     * only specific hosts, use {@link #tlsNoVerifyHosts(String...)}.
     * A trust manager set by the TLS customizer takes precedence over this setting.
     * <strong>Note:</strong> You should never use this in production but only for a testing purpose.
     *
     * <p>When called after {@link #tls(ClientTlsSpec)}, this replaces the spec's certificate
     * verification settings.
     *
     * @see InsecureTrustManagerFactory
     * @see #tlsCustomizer(Consumer)
     */
    public ClientFactoryBuilder tlsNoVerify() {
        checkState(insecureHosts.isEmpty(), "tlsNoVerify() and tlsNoVerifyHosts() are mutually exclusive.");
        ensureNoTlsProvider();
        if (explicitTlsSpec) {
            clientTlsSpec = clientTlsSpec.toBuilder()
                                         .trustManagerFactory(InsecureTrustManagerFactory.INSTANCE)
                                         .verifierFactories(ImmutableList.of())
                                         .build();
        }
        tlsNoVerifySet = true;
        return this;
    }

    /**
     * Disables the verification of server's TLS certificate chain for specific hosts. If you want to disable
     * all verification, use {@link #tlsNoVerify()} .
     * A trust manager set by the TLS customizer takes precedence over this setting.
     * <strong>Note:</strong> You should never use this in production but only for a testing purpose.
     *
     * <p>When using {@link #tls(ClientTlsSpec)}, configure the hosts on
     * {@link ClientTlsSpecBuilder#tlsNoVerifyHosts(String...)}.
     *
     * @see #tlsCustomizer(Consumer)
     */
    public ClientFactoryBuilder tlsNoVerifyHosts(String... insecureHosts) {
        checkState(!tlsNoVerifySet, "tlsNoVerify() and tlsNoVerifyHosts() are mutually exclusive.");
        ensureNoTlsProvider();
        this.insecureHosts.addAll(Arrays.asList(insecureHosts));
        return this;
    }

    /**
     * Configures SSL or TLS for client certificate authentication with the specified {@code keyCertChainFile}
     * and cleartext {@code keyFile}.
     *
     * @deprecated Use {@link #tls(TlsKeyPair)} or {@link #tlsProvider(TlsProvider)} instead.
     */
    @Deprecated
    @Override
    public ClientFactoryBuilder tls(File keyCertChainFile, File keyFile) {
        return (ClientFactoryBuilder) TlsSetters.super.tls(keyCertChainFile, keyFile);
    }

    /**
     * Configures SSL or TLS for client certificate authentication with the specified {@code keyCertChainFile},
     * {@code keyFile} and {@code keyPassword}.
     *
     * @deprecated Use {@link #tls(TlsKeyPair)} or {@link #tlsProvider(TlsProvider)} instead.
     */
    @Deprecated
    @Override
    public ClientFactoryBuilder tls(File keyCertChainFile, File keyFile, @Nullable String keyPassword) {
        return (ClientFactoryBuilder) TlsSetters.super.tls(keyCertChainFile, keyFile, keyPassword);
    }

    /**
     * Configures SSL or TLS for client certificate authentication with the specified
     * {@code keyCertChainInputStream} and cleartext {@code keyInputStream}.
     *
     * @deprecated Use {@link #tls(TlsKeyPair)} or {@link #tlsProvider(TlsProvider)} instead.
     */
    @Deprecated
    @Override
    public ClientFactoryBuilder tls(InputStream keyCertChainInputStream, InputStream keyInputStream) {
        return (ClientFactoryBuilder) TlsSetters.super.tls(keyCertChainInputStream, keyInputStream);
    }

    /**
     * Configures SSL or TLS for client certificate authentication with the specified
     * {@code keyCertChainInputStream} and {@code keyInputStream} and {@code keyPassword}.
     *
     * @deprecated Use {@link #tls(TlsKeyPair)} or {@link #tlsProvider(TlsProvider)} instead.
     */
    @Deprecated
    @Override
    public ClientFactoryBuilder tls(InputStream keyCertChainInputStream, InputStream keyInputStream,
                                    @Nullable String keyPassword) {
        requireNonNull(keyCertChainInputStream, "keyCertChainInputStream");
        requireNonNull(keyInputStream, "keyInputStream");
        return (ClientFactoryBuilder) TlsSetters.super.tls(keyCertChainInputStream, keyInputStream,
                                                           keyPassword);
    }

    /**
     * Configures SSL or TLS for client certificate authentication with the specified cleartext
     * {@link PrivateKey} and {@link X509Certificate} chain.
     *
     * @deprecated Use {@link #tls(TlsKeyPair)} or {@link #tlsProvider(TlsProvider)} instead.
     */
    @Deprecated
    @Override
    public ClientFactoryBuilder tls(PrivateKey key, X509Certificate... keyCertChain) {
        return (ClientFactoryBuilder) TlsSetters.super.tls(key, keyCertChain);
    }

    /**
     * Configures SSL or TLS for client certificate authentication with the specified cleartext
     * {@link PrivateKey} and {@link X509Certificate} chain.
     *
     * @deprecated Use {@link #tls(TlsKeyPair)} with {@link TlsKeyPair#of(PrivateKey, Iterable)} instead.
     */
    @Deprecated
    @Override
    public ClientFactoryBuilder tls(PrivateKey key, Iterable<? extends X509Certificate> keyCertChain) {
        return (ClientFactoryBuilder) TlsSetters.super.tls(key, keyCertChain);
    }

    /**
     * Configures SSL or TLS for client certificate authentication with the specified {@link PrivateKey},
     * {@code keyPassword} and {@link X509Certificate} chain.
     *
     * @deprecated Use {@link #tls(TlsKeyPair)} with {@link TlsKeyPair#of(PrivateKey, X509Certificate...)}
     *             instead.
     */
    @Deprecated
    @Override
    public ClientFactoryBuilder tls(PrivateKey key, @Nullable String keyPassword,
                                    X509Certificate... keyCertChain) {
        return (ClientFactoryBuilder) TlsSetters.super.tls(key, keyPassword, keyCertChain);
    }

    /**
     * Configures SSL or TLS for client certificate authentication with the specified {@link PrivateKey},
     * {@code keyPassword} and {@link X509Certificate} chain.
     *
     * @deprecated Use {@link #tls(TlsKeyPair)} with {@link TlsKeyPair#of(PrivateKey, Iterable)} instead.
     */
    @Deprecated
    @Override
    public ClientFactoryBuilder tls(PrivateKey key, @Nullable String keyPassword,
                                    Iterable<? extends X509Certificate> keyCertChain) {
        return (ClientFactoryBuilder) TlsSetters.super.tls(key, keyPassword, keyCertChain);
    }

    /**
     * Configures SSL or TLS for client certificate authentication with the specified {@link TlsKeyPair}.
     */
    @Override
    public ClientFactoryBuilder tls(TlsKeyPair tlsKeyPair) {
        requireNonNull(tlsKeyPair, "tlsKeyPair");
        checkTlsKeyAllowed();
        staticTlsSettingsSet = true;
        clientTlsSpec = clientTlsSpec.toBuilder().tlsKeyPair(tlsKeyPair).build();
        return this;
    }

    /**
     * Configures the default TLS settings using the specified {@link ClientTlsSpec}.
     * Configure the TLS engine and unsafe cipher policy on the spec.
     * For explicit HTTP/1 requests, the factory uses HTTP/1 ALPN when deriving a spec from these settings.
     *
     * <pre>{@code
     * ClientTlsSpec tlsSpec = ClientTlsSpec.builder()
     *                                      .tlsVersion(TlsVersion.TLS_1_3)
     *                                      .build();
     *
     * ClientFactory factory = ClientFactory.builder()
     *                                      .tls(tlsSpec)
     *                                      .build();
     * }</pre>
     *
     * @throws IllegalStateException if static TLS settings or a TLS provider are already configured
     */
    @UnstableApi
    public ClientFactoryBuilder tls(ClientTlsSpec tlsSpec) {
        requireNonNull(tlsSpec, "tlsSpec");
        ensureNoTlsProvider();
        checkState(!staticTlsSettingsSet && !options.containsKey(ClientFactoryOptions.TLS_CUSTOMIZER),
                   "Cannot combine tls(ClientTlsSpec) with another tls() call or tlsCustomizer()");
        staticTlsSettingsSet = true;
        explicitTlsSpec = true;
        clientTlsSpec = tlsSpec;
        return this;
    }

    /**
     * Configures SSL or TLS for client certificate authentication with the specified {@link KeyManagerFactory}.
     */
    @Override
    public ClientFactoryBuilder tls(KeyManagerFactory keyManagerFactory) {
        requireNonNull(keyManagerFactory, "keyManagerFactory");
        checkTlsKeyAllowed();
        staticTlsSettingsSet = true;
        clientTlsSpec = clientTlsSpec.toBuilder().keyManagerFactory(keyManagerFactory).build();
        return this;
    }

    /**
     * {@inheritDoc}
     * @deprecated Configure TLS settings using {@link #tls(ClientTlsSpec)}.
     */
    @Deprecated
    @Override
    public ClientFactoryBuilder tlsCustomizer(Consumer<? super SslContextBuilder> tlsCustomizer) {
        requireNonNull(tlsCustomizer, "tlsCustomizer");
        ensureNoTlsProvider();
        staticTlsSettingsSet = true;
        @SuppressWarnings("unchecked")
        final ClientFactoryOptionValue<Consumer<? super SslContextBuilder>> oldTlsCustomizerValue =
                (ClientFactoryOptionValue<Consumer<? super SslContextBuilder>>)
                        options.get(ClientFactoryOptions.TLS_CUSTOMIZER);

        final Consumer<? super SslContextBuilder> oldTlsCustomizer =
                oldTlsCustomizerValue == null ? ClientFactoryOptions.TLS_CUSTOMIZER.defaultValue()
                                              : oldTlsCustomizerValue.value();
        if (oldTlsCustomizer == ClientFactoryOptions.TLS_CUSTOMIZER.defaultValue()) {
            option(ClientFactoryOptions.TLS_CUSTOMIZER, tlsCustomizer);
        } else {
            option(ClientFactoryOptions.TLS_CUSTOMIZER, b -> {
                oldTlsCustomizer.accept(b);
                tlsCustomizer.accept(b);
            });
        }
        return this;
    }

    /**
     * Sets the {@link TlsProvider} that provides {@link TlsKeyPair}s for client certificate authentication.
     *
     * <p>Note: This method and {@link #tlsProvider(ClientTlsProvider)} are mutually exclusive.
     * Calling one will clear the other.
     * <pre>
     * ClientFactory
     *   .builder()
     *   .tlsProvider(
     *     TlsProvider.builder()
     *                // Set the default key pair.
     *                .keyPair(TlsKeyPair.of(...))
     *                // Set the key pair for "example.com".
     *                .keyPair("example.com", TlsKeyPair.of(...))
     *                .build())
     * </pre>
     */
    @UnstableApi
    public ClientFactoryBuilder tlsProvider(TlsProvider tlsProvider) {
        requireNonNull(tlsProvider, "tlsProvider");
        checkState(!staticTlsSettingsSet,
                   "Cannot configure the TlsProvider because static TLS settings have been set already.");
        this.tlsProvider = tlsProvider;
        clientTlsProvider = null;
        tlsConfig = null;
        return this;
    }

    /**
     * Sets the {@link TlsProvider} that provides {@link TlsKeyPair}s for client certificate authentication.
     *
     * <p>Non-empty trusted certificate lists from the provider override the trust material in
     * {@code tlsConfig}.
     * A TLS customizer can still replace the resulting trust manager.
     *
     * @throws IllegalArgumentException if {@code tlsConfig} contains a key pair or key manager factory
     */
    @UnstableApi
    public ClientFactoryBuilder tlsProvider(TlsProvider tlsProvider, ClientTlsConfig tlsConfig) {
        requireNonNull(tlsConfig, "tlsConfig");
        if (tlsConfig instanceof ClientTlsSpec) {
            final ClientTlsSpec spec = (ClientTlsSpec) tlsConfig;
            checkArgument(spec.tlsKeyPair() == null && spec.keyManagerFactory() == null,
                          "tlsConfig must not contain local TLS key material; " +
                          "supply the key material through the TLS provider instead");
        }
        tlsProvider(tlsProvider);
        this.tlsConfig = tlsConfig;
        return this;
    }

    /**
     * Sets the {@link ClientTlsProvider} which resolves TLS configuration per request.
     *
     * <p>Note: This method and {@link #tlsProvider(TlsProvider)} are mutually exclusive.
     * Calling one will clear the other.
     */
    @UnstableApi
    public ClientFactoryBuilder tlsProvider(ClientTlsProvider clientTlsProvider) {
        requireNonNull(clientTlsProvider, "clientTlsProvider");
        checkState(!staticTlsSettingsSet,
                   "Cannot configure the ClientTlsProvider because static TLS settings have been set " +
                   "already.");
        this.clientTlsProvider = clientTlsProvider;
        tlsProvider = null;
        tlsConfig = null;
        return this;
    }

    private void checkTlsKeyAllowed() {
        ensureNoTlsProvider();
        checkState(!explicitTlsSpec, "TLS has already been configured with a ClientTlsSpec");
    }

    private void ensureNoTlsProvider() {
        checkState(tlsProvider == null && clientTlsProvider == null,
                   "Cannot configure TLS settings because a TlsProvider has been set.");
    }

    /**
     * Allows the bad cipher suites listed in
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#appendix-A">RFC7540</a> for TLS handshake.
     *
     * <p>Note that enabling this option increases the security risk of your connection.
     * Use it only when you must communicate with a legacy system that does not support
     * secure cipher suites.
     * See <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-9.2.2">Section 9.2.2, RFC7540</a> for
     * more information. This option is disabled by default.
     *
     * @deprecated It's not recommended to enable this option. Use it only when you have no other way to
     *             communicate with an insecure peer than this.
     */
    @Deprecated
    public ClientFactoryBuilder tlsAllowUnsafeCiphers() {
        return tlsAllowUnsafeCiphers(true);
    }

    /**
     * Allows the bad cipher suites listed in
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#appendix-A">RFC7540</a> for TLS handshake.
     *
     * <p>Note that enabling this option increases the security risk of your connection.
     * Use it only when you must communicate with a legacy system that does not support
     * secure cipher suites.
     * See <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-9.2.2">Section 9.2.2, RFC7540</a> for
     * more information. This option is disabled by default.
     *
     * @param tlsAllowUnsafeCiphers Whether to allow the unsafe ciphers
     *
     * @deprecated It's not recommended to enable this option. Use it only when you have no other way to
     *             communicate with an insecure peer than this.
     */
    @Deprecated
    public ClientFactoryBuilder tlsAllowUnsafeCiphers(boolean tlsAllowUnsafeCiphers) {
        option(ClientFactoryOptions.TLS_ALLOW_UNSAFE_CIPHERS, tlsAllowUnsafeCiphers);
        return this;
    }

    /**
     * Sets the {@link TlsEngineType} that will be used for processing TLS connections.
     *
     * @param tlsEngineType the {@link TlsEngineType} to use
     */
    @UnstableApi
    public ClientFactoryBuilder tlsEngineType(TlsEngineType tlsEngineType) {
        option(ClientFactoryOptions.TLS_ENGINE_TYPE, tlsEngineType);
        return this;
    }

    /**
     * Sets the factory that creates a {@link AddressResolverGroup} which resolves remote addresses into
     * {@link InetSocketAddress}es.
     *
     * @throws IllegalStateException if {@link #domainNameResolverCustomizer(Consumer)} was called already.
     */
    public ClientFactoryBuilder addressResolverGroupFactory(
            Function<? super EventLoopGroup,
                    ? extends AddressResolverGroup<? extends InetSocketAddress>> addressResolverGroupFactory) {
        requireNonNull(addressResolverGroupFactory, "addressResolverGroupFactory");
        checkState(dnsResolverGroupCustomizer == null,
                   "addressResolverGroupFactory() and domainNameResolverCustomizer() are mutually exclusive.");
        option(ClientFactoryOptions.ADDRESS_RESOLVER_GROUP_FACTORY, addressResolverGroupFactory);
        return this;
    }

    /**
     * Adds the specified {@link Consumer} which customizes the given {@link DnsNameResolverBuilder}.
     * This method is useful when you want to change the behavior of the default domain name resolver, such as
     * changing the DNS server list.
     *
     * @throws IllegalStateException if {@link #addressResolverGroupFactory(Function)} was called already.
     */
    public ClientFactoryBuilder domainNameResolverCustomizer(
            Consumer<? super DnsResolverGroupBuilder> dnsResolverGroupCustomizer) {
        requireNonNull(dnsResolverGroupCustomizer, "dnsResolverGroupCustomizer");
        checkState(!options.containsKey(ClientFactoryOptions.ADDRESS_RESOLVER_GROUP_FACTORY),
                   "addressResolverGroupFactory() and domainNameResolverCustomizer() are mutually exclusive.");
        if (this.dnsResolverGroupCustomizer == null) {
            //noinspection unchecked
            this.dnsResolverGroupCustomizer = (Consumer<DnsResolverGroupBuilder>) dnsResolverGroupCustomizer;
        } else {
            this.dnsResolverGroupCustomizer =
                    this.dnsResolverGroupCustomizer.andThen(dnsResolverGroupCustomizer);
        }
        return this;
    }

    /**
     * Sets the specified {@link Predicate} to validate the IP address of a remote server.
     * If the predicate returns {@code false}, the request to the server will be rejected.
     * By default, all IP addresses are accepted.
     */
    @UnstableApi
    public ClientFactoryBuilder ipAddressFilter(Predicate<? super InetSocketAddress> ipAddressFilter) {
        option(ClientFactoryOptions.IP_ADDRESS_FILTER, ipAddressFilter);
        return this;
    }

    /**
     * Sets the
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.9.2">initial connection flow-control
     * window size</a>. The HTTP/2 connection is first established with
     * {@value Http2CodecUtil#DEFAULT_WINDOW_SIZE} bytes of connection flow-control window size,
     * and it is changed if and only if {@code http2InitialConnectionWindowSize} is set.
     * Note that this setting affects the connection-level window size, not the window size of streams.
     *
     * @see #http2InitialStreamWindowSize(int)
     */
    public ClientFactoryBuilder http2InitialConnectionWindowSize(int http2InitialConnectionWindowSize) {
        checkArgument(http2InitialConnectionWindowSize >= DEFAULT_WINDOW_SIZE,
                      "http2InitialConnectionWindowSize: %s (expected: >= %s and <= %s)",
                      http2InitialConnectionWindowSize, DEFAULT_WINDOW_SIZE, MAX_INITIAL_WINDOW_SIZE);
        option(ClientFactoryOptions.HTTP2_INITIAL_CONNECTION_WINDOW_SIZE, http2InitialConnectionWindowSize);
        return this;
    }

    /**
     * Sets the
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.5.2">SETTINGS_INITIAL_WINDOW_SIZE</a>
     * for HTTP/2 stream-level flow control. Note that this setting affects the window size of all streams,
     * not the connection-level window size.
     *
     * @see #http2InitialConnectionWindowSize(int)
     */
    public ClientFactoryBuilder http2InitialStreamWindowSize(int http2InitialStreamWindowSize) {
        checkArgument(http2InitialStreamWindowSize > 0,
                      "http2InitialStreamWindowSize: %s (expected: > 0 and <= %s)",
                      http2InitialStreamWindowSize, MAX_INITIAL_WINDOW_SIZE);
        option(ClientFactoryOptions.HTTP2_INITIAL_STREAM_WINDOW_SIZE, http2InitialStreamWindowSize);
        return this;
    }

    /**
     * Sets the threshold ratio of the HTTP/2 stream flow-control window at which a
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.9">WINDOW_UPDATE</a> frame will be sent.
     * When the size of the flow-control window drops below the specified ratio (relative to the initial window
     * size), a {@code WINDOW_UPDATE} frame is triggered to replenish the window.
     *
     * <p>The default value is {@value DefaultHttp2LocalFlowController#DEFAULT_WINDOW_UPDATE_RATIO}.
     * The value must be greater than 0 and less than 1.0.
     *
     * <p>Note: Do not change this value unless you know what you are doing.
     */
    @UnstableApi
    public ClientFactoryBuilder http2StreamWindowUpdateRatio(float http2StreamWindowUpdateRatio) {
        checkArgument(http2StreamWindowUpdateRatio > 0 && http2StreamWindowUpdateRatio < 1.0f,
                      "http2StreamWindowUpdateRatio: %s (expected: > 0 and < 1.0)",
                      http2StreamWindowUpdateRatio);
        option(ClientFactoryOptions.HTTP2_STREAM_WINDOW_UPDATE_RATIO, http2StreamWindowUpdateRatio);
        return this;
    }

    /**
     * Sets the
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.5.2">SETTINGS_MAX_FRAME_SIZE</a>
     * that indicates the size of the largest frame payload that this client is willing to receive.
     */
    public ClientFactoryBuilder http2MaxFrameSize(int http2MaxFrameSize) {
        checkArgument(http2MaxFrameSize >= MAX_FRAME_SIZE_LOWER_BOUND &&
                      http2MaxFrameSize <= MAX_FRAME_SIZE_UPPER_BOUND,
                      "http2MaxFrameSize: %s (expected: >= %s and <= %s)",
                      http2MaxFrameSize, MAX_FRAME_SIZE_LOWER_BOUND, MAX_FRAME_SIZE_UPPER_BOUND);
        option(ClientFactoryOptions.HTTP2_MAX_FRAME_SIZE, http2MaxFrameSize);
        return this;
    }

    /**
     * Sets the
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.5.2">SETTINGS_MAX_HEADER_LIST_SIZE</a>
     * that indicates the maximum size of header list that the client is prepared to accept, in octets.
     */
    public ClientFactoryBuilder http2MaxHeaderListSize(long http2MaxHeaderListSize) {
        checkArgument(http2MaxHeaderListSize > 0 &&
                      http2MaxHeaderListSize <= 0xFFFFFFFFL,
                      "http2MaxHeaderListSize: %s (expected: a positive 32-bit unsigned integer)",
                      http2MaxHeaderListSize);
        option(ClientFactoryOptions.HTTP2_MAX_HEADER_LIST_SIZE, http2MaxHeaderListSize);
        return this;
    }

    /**
     * Sets the maximum length of an HTTP/1 response initial line.
     */
    public ClientFactoryBuilder http1MaxInitialLineLength(int http1MaxInitialLineLength) {
        checkArgument(http1MaxInitialLineLength >= 0,
                      "http1MaxInitialLineLength: %s (expected: >= 0)",
                      http1MaxInitialLineLength);
        option(ClientFactoryOptions.HTTP1_MAX_INITIAL_LINE_LENGTH, http1MaxInitialLineLength);
        return this;
    }

    /**
     * Sets the maximum length of all headers in an HTTP/1 response.
     */
    public ClientFactoryBuilder http1MaxHeaderSize(int http1MaxHeaderSize) {
        checkArgument(http1MaxHeaderSize >= 0,
                      "http1MaxHeaderSize: %s (expected: >= 0)",
                      http1MaxHeaderSize);
        option(ClientFactoryOptions.HTTP1_MAX_HEADER_SIZE, http1MaxHeaderSize);
        return this;
    }

    /**
     * Sets the maximum length of each chunk in an HTTP/1 response content.
     * The content or a chunk longer than this value will be split into smaller chunks
     * so that their lengths never exceed it.
     */
    public ClientFactoryBuilder http1MaxChunkSize(int http1MaxChunkSize) {
        checkArgument(http1MaxChunkSize >= 0,
                      "http1MaxChunkSize: %s (expected: >= 0)",
                      http1MaxChunkSize);
        option(ClientFactoryOptions.HTTP1_MAX_CHUNK_SIZE, http1MaxChunkSize);
        return this;
    }

    /**
     * Sets the idle timeout of a socket connection. The connection is closed if there is no request in
     * progress for the given amount of time. By default, HTTP/2 PING frames do not prevent connection from
     * closing. Use the method {@link ClientFactoryBuilder#idleTimeout(Duration, boolean)} to set whether to
     * prevent connection from closing when an HTTP/2 PING frame or the response of {@code "OPTIONS * HTTP/1.1"}
     * is received.
     */
    public ClientFactoryBuilder idleTimeout(Duration idleTimeout) {
        return idleTimeoutMillis(requireNonNull(idleTimeout, "idleTimeout").toMillis());
    }

    /**
     * Sets the idle timeout of a socket connection. The connection is closed if there is no request in
     * progress for the given amount of time. If {@code keepAliveOnPing} is true, the idle timeout is reset
     * when an HTTP/2 PING frame or the response of {@code "OPTIONS * HTTP/1.1"} is received.
     */
    @UnstableApi
    public ClientFactoryBuilder idleTimeout(Duration idleTimeout, boolean keepAliveOnPing) {
        return idleTimeoutMillis(requireNonNull(idleTimeout, "idleTimeout").toMillis(), keepAliveOnPing);
    }

    /**
     * Sets the idle timeout of a socket connection in milliseconds. The connection is closed if there is no
     * request in progress for the given amount of time.
     */
    public ClientFactoryBuilder idleTimeoutMillis(long idleTimeoutMillis) {
        return idleTimeoutMillis(idleTimeoutMillis, Flags.defaultClientKeepAliveOnPing());
    }

    /**
     * Sets the idle timeout of a socket connection. The connection is closed if there is no request in
     * progress for the given amount of time. If {@code keepAliveOnPing} is true, the idle timeout is reset
     * when an HTTP/2 PING frame or the response of {@code "OPTIONS * HTTP/1.1"} is received.
     */
    @UnstableApi
    public ClientFactoryBuilder idleTimeoutMillis(long idleTimeoutMillis, boolean keepAliveOnPing) {
        checkArgument(idleTimeoutMillis >= 0, "idleTimeoutMillis: %s (expected: >= 0)", idleTimeoutMillis);
        option(ClientFactoryOptions.IDLE_TIMEOUT_MILLIS, idleTimeoutMillis);
        option(ClientFactoryOptions.KEEP_ALIVE_ON_PING, keepAliveOnPing);
        return this;
    }

    /**
     * Sets the PING interval in milliseconds.
     * When neither read nor write was performed for the given {@code pingIntervalMillis},
     * a <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.7">PING</a> frame is sent for HTTP/2
     * or an <a href="https://datatracker.ietf.org/doc/html/rfc7231#section-4.3.7">OPTIONS</a> request with
     * an asterisk ("*") is sent for HTTP/1.
     *
     * <p>Note that this settings is only in effect when {@link #idleTimeoutMillis(long)}} or
     * {@link #idleTimeout(Duration)} is greater than the specified PING interval.
     *
     * <p>The minimum allowed PING interval is {@value #MIN_PING_INTERVAL_MILLIS} milliseconds.
     * {@code 0} means the client will not send a PING.
     *
     * @throws IllegalArgumentException if the specified {@code pingIntervalMillis} is smaller than
     *                                  {@value #MIN_PING_INTERVAL_MILLIS} milliseconds.
     */
    public ClientFactoryBuilder pingIntervalMillis(long pingIntervalMillis) {
        checkArgument(pingIntervalMillis == 0 || pingIntervalMillis >= MIN_PING_INTERVAL_MILLIS,
                      "pingIntervalMillis: %s (expected: >= %s or == 0)", pingIntervalMillis,
                      MIN_PING_INTERVAL_MILLIS);
        option(ClientFactoryOptions.PING_INTERVAL_MILLIS, pingIntervalMillis);
        return this;
    }

    /**
     * Sets the PING interval.
     * When neither read nor write was performed for the given {@code pingInterval},
     * a <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-6.7">PING</a> frame is sent for HTTP/2
     * or an <a href="https://datatracker.ietf.org/doc/html/rfc7231#section-4.3.7">OPTIONS</a> request with
     * an asterisk ("*") is sent for HTTP/1.
     *
     * <p>Note that this settings is only in effect when {@link #idleTimeoutMillis(long)}} or
     * {@link #idleTimeout(Duration)} is greater than the specified PING interval.
     *
     * <p>The minimum allowed PING interval is {@value #MIN_PING_INTERVAL_MILLIS} milliseconds.
     * {@code 0} means the client will not send a PING.
     *
     * @throws IllegalArgumentException if the specified {@code pingInterval} is smaller than
     *                                  {@value #MIN_PING_INTERVAL_MILLIS} milliseconds.
     */
    public ClientFactoryBuilder pingInterval(Duration pingInterval) {
        pingIntervalMillis(requireNonNull(pingInterval, "pingInterval").toMillis());
        return this;
    }

    /**
     * Sets the maximum allowed age of a connection in millis for keep-alive. A connection is disconnected
     * after the specified {@code maxConnectionAgeMillis} since the connection was established.
     * This option is disabled by default, which means unlimited.
     *
     * @param maxConnectionAgeMillis the maximum connection age in millis. {@code 0} disables the limit.
     * @throws IllegalArgumentException if the specified {@code maxConnectionAgeMillis} is smaller than
     *                                  {@value #MIN_MAX_CONNECTION_AGE_MILLIS} milliseconds.
     */
    public ClientFactoryBuilder maxConnectionAgeMillis(long maxConnectionAgeMillis) {
        checkArgument(maxConnectionAgeMillis >= MIN_MAX_CONNECTION_AGE_MILLIS || maxConnectionAgeMillis == 0,
                      "maxConnectionAgeMillis: %s (expected: >= %s or == 0)",
                      maxConnectionAgeMillis, MIN_MAX_CONNECTION_AGE_MILLIS);
        option(ClientFactoryOptions.MAX_CONNECTION_AGE_MILLIS, maxConnectionAgeMillis);
        return this;
    }

    /**
     * Sets the maximum allowed age of a connection for keep-alive. A connection is disconnected
     * after the specified {@code maxConnectionAge} since the connection was established.
     * This option is disabled by default, which means unlimited.
     *
     * @param maxConnectionAge the maximum connection age. {@code 0} disables the limit.
     * @throws IllegalArgumentException if the specified {@code maxConnectionAge} is smaller than
     *                                  {@value #MIN_MAX_CONNECTION_AGE_MILLIS} milliseconds.
     */
    public ClientFactoryBuilder maxConnectionAge(Duration maxConnectionAge) {
        return maxConnectionAgeMillis(requireNonNull(maxConnectionAge, "maxConnectionAge").toMillis());
    }

    /**
     * Sets the jitter rate applied to the maximum connection age, so that connections established at the
     * same time do not reach their maximum age at the same time. If the rate is greater than {@code 0.0},
     * the effective max connection age of each connection is chosen uniformly at random from
     * {@code [max(1 second, maxConnectionAge * (1 - maxConnectionAgeJitterRate)), maxConnectionAge)},
     * so it never exceeds {@code maxConnectionAge}. A {@code maxConnectionAge} of 1 second is not jittered.
     * A connection that reaches its effective max connection age is handled in the same way as a connection
     * that reaches {@code maxConnectionAge} without jitter.
     * The default is {@code 0.1}, which can be overridden with
     * {@link Flags#defaultMaxClientConnectionAgeJitterRate()}. {@code 0.0} disables jitter.
     * This option has no effect when the max connection age is disabled.
     *
     * @param maxConnectionAgeJitterRate the jitter rate between {@code 0.0} and {@code 1.0}, inclusive
     * @throws IllegalArgumentException if the specified {@code maxConnectionAgeJitterRate} is less than
     *                                  {@code 0.0} or greater than {@code 1.0}
     */
    @UnstableApi
    public ClientFactoryBuilder maxConnectionAgeJitterRate(double maxConnectionAgeJitterRate) {
        option(ClientFactoryOptions.MAX_CONNECTION_AGE_JITTER_RATE, maxConnectionAgeJitterRate);
        return this;
    }

    /**
     * Sets the maximum allowed number of requests that can be sent through one connection.
     * This option is disabled by default, which means unlimited.
     *
     * @param maxNumRequestsPerConnection the maximum number of requests per connection.
     *                                    {@code 0} disables the limit.
     */
    public ClientFactoryBuilder maxNumRequestsPerConnection(int maxNumRequestsPerConnection) {
        checkArgument(maxNumRequestsPerConnection >= 0, "maxNumRequestsPerConnection: %s (expected: >= 0)",
                      maxNumRequestsPerConnection);
        option(ClientFactoryOptions.MAX_NUM_REQUESTS_PER_CONNECTION, maxNumRequestsPerConnection);
        return this;
    }

    /**
     * Sets whether to try the HTTP/2 connection preface before the HTTP/1.1 upgrade request when
     * negotiating the protocol version of a cleartext HTTP connection. The client will try both
     * strategies before falling back to HTTP/1.1; this option only controls which strategy is
     * attempted first.
     */
    public ClientFactoryBuilder useHttp2Preface(boolean useHttp2Preface) {
        option(ClientFactoryOptions.USE_HTTP2_PREFACE, useHttp2Preface);
        return this;
    }

    /**
     * Sets whether to use HTTP/1.1 instead of HTTP/2. If enabled, the client will not attempt to upgrade to
     * HTTP/2 for {@link SessionProtocol#HTTP} and {@link SessionProtocol#HTTPS}. However, the client will use
     * HTTP/2 if {@link SessionProtocol#H2} or {@link SessionProtocol#H2C} is used.
     * This option is disabled by default.
     */
    @UnstableApi
    public ClientFactoryBuilder preferHttp1(boolean preferHttp1) {
        option(ClientFactoryOptions.PREFER_HTTP1, preferHttp1);
        return this;
    }

    /**
     * Sets whether to use HTTP/2 without ALPN. This is useful if you want to communicate with an HTTP/2
     * server over TLS but the server does not support ALPN.
     */
    @UnstableApi
    public ClientFactoryBuilder useHttp2WithoutAlpn(boolean useHttp2WithoutAlpn) {
        option(ClientFactoryOptions.USE_HTTP2_WITHOUT_ALPN, useHttp2WithoutAlpn);
        return this;
    }

    /**
     * Sets whether to use <a href="https://en.wikipedia.org/wiki/HTTP_pipelining">HTTP pipelining</a> for
     * HTTP/1 connections. This does not affect HTTP/2 connections. This option is disabled by default.
     */
    public ClientFactoryBuilder useHttp1Pipelining(boolean useHttp1Pipelining) {
        option(ClientFactoryOptions.USE_HTTP1_PIPELINING, useHttp1Pipelining);
        return this;
    }

    /**
     * Sets the listener which is notified on a connection pool event.
     * Note that the specified {@link ConnectionPoolListener} will be closed automatically when the
     * {@link ClientFactory} is closed.
     */
    public ClientFactoryBuilder connectionPoolListener(ConnectionPoolListener connectionPoolListener) {
        return connectionPoolListener(connectionPoolListener, true);
    }

    /**
     * Sets the listener which is notified on a connection pool event.
     *
     * <p>If {@code autoClose} is true, {@link ConnectionPoolListener#close()} will be automatically called when
     * the {@link ClientFactory} is closed. Otherwise, you need to close it manually. {@code autoClose} is
     * enabled by default.
     *
     */
    public ClientFactoryBuilder connectionPoolListener(
            ConnectionPoolListener connectionPoolListener, boolean autoClose) {
        option(ClientFactoryOptions.CONNECTION_POOL_LISTENER,
               requireNonNull(connectionPoolListener, "connectionPoolListener"));
        autoCloseConnectionPoolListener = autoClose;
        return this;
    }

    /**
     * Sets the {@link OutlierDetection} which is used to detect unhealthy connections.
     * If an unhealthy connection is detected, it is disabled and a new connection will be created.
     * This option is disabled by default.
     */
    @UnstableApi
    public ClientFactoryBuilder connectionOutlierDetection(OutlierDetection outlierDetection) {
        option(ClientFactoryOptions.CONNECTION_OUTLIER_DETECTION,
               requireNonNull(outlierDetection, "outlierDetection"));
        return this;
    }

    /**
     * Sets the graceful connection shutdown timeout in milliseconds.
     * {@code 0} disables the timeout and closes the connection immediately after sending a GOAWAY frame.
     */
    public ClientFactoryBuilder http2GracefulShutdownTimeout(Duration duration) {
        requireNonNull(duration, "duration");
        return http2GracefulShutdownTimeoutMillis(duration.toMillis());
    }

    /**
     * Sets the graceful connection shutdown timeout in milliseconds.
     * {@code 0} disables the timeout and closes the connection immediately after sending a GOAWAY frame.
     */
    public ClientFactoryBuilder http2GracefulShutdownTimeoutMillis(long http2GracefulShutdownTimeoutMillis) {
        checkArgument(http2GracefulShutdownTimeoutMillis >= 0,
                      "http2GracefulShutdownTimeoutMillis: %s (expected: >= 0)",
                      http2GracefulShutdownTimeoutMillis);
        option(ClientFactoryOptions.HTTP2_GRACEFUL_SHUTDOWN_TIMEOUT_MILLIS,
               http2GracefulShutdownTimeoutMillis);
        return this;
    }

    /**
     * Sets the {@link MeterRegistry} which collects various stats.
     */
    public ClientFactoryBuilder meterRegistry(MeterRegistry meterRegistry) {
        option(ClientFactoryOptions.METER_REGISTRY, requireNonNull(meterRegistry, "meterRegistry"));
        return this;
    }

    /**
     * Sets the {@link ProxyConfig} which contains proxy related configuration.
     */
    public ClientFactoryBuilder proxyConfig(ProxyConfig proxyConfig) {
        requireNonNull(proxyConfig, "proxyConfig");
        option(ClientFactoryOptions.PROXY_CONFIG_SELECTOR, ProxyConfigSelector.of(proxyConfig));
        return this;
    }

    /**
     * Sets the {@link ProxySelector} which determines the {@link ProxyConfig} to be used.
     *
     * <p>This method makes a best effort to provide compatibility with {@link ProxySelector},
     * but it has some limitations. See {@link ProxyConfigSelector#of(ProxySelector)} for more information.
     */
    public ClientFactoryBuilder proxyConfig(ProxySelector proxySelector) {
        requireNonNull(proxySelector, "proxySelector");
        option(ClientFactoryOptions.PROXY_CONFIG_SELECTOR, ProxyConfigSelector.of(proxySelector));
        return this;
    }

    /**
     * Sets the {@link ProxyConfigSelector} which determines the {@link ProxyConfig} to be used.
     */
    public ClientFactoryBuilder proxyConfig(ProxyConfigSelector proxyConfigSelector) {
        requireNonNull(proxyConfigSelector, "proxyConfigSelector");
        option(ClientFactoryOptions.PROXY_CONFIG_SELECTOR, proxyConfigSelector);
        return this;
    }

    /**
     * Sets the {@link Http1HeaderNaming} which converts a lower-cased HTTP/2 header name into
     * another HTTP/1 header name. This is useful when communicating with a legacy system that only supports
     * case-sensitive HTTP/1 headers.
     */
    public ClientFactoryBuilder http1HeaderNaming(Http1HeaderNaming http1HeaderNaming) {
        requireNonNull(http1HeaderNaming, "http1HeaderNaming");
        option(ClientFactoryOptions.HTTP1_HEADER_NAMING, http1HeaderNaming);
        return this;
    }

    /**
     * Adds the specified {@link ClientFactoryOption} and its {@code value}.
     */
    public <T> ClientFactoryBuilder option(ClientFactoryOption<T> option, T value) {
        requireNonNull(option, "option");
        requireNonNull(value, "value");
        return option(option.newValue(value));
    }

    /**
     * Adds the specified {@link ClientFactoryOptionValue}.
     */
    public <T> ClientFactoryBuilder option(ClientFactoryOptionValue<T> optionValue) {
        requireNonNull(optionValue, "optionValue");
        checkState(!explicitTlsSpec || optionValue.option() != ClientFactoryOptions.TLS_CUSTOMIZER,
                   "Cannot combine tls(ClientTlsSpec) with tlsCustomizer()");
        if (ClientFactoryOptions.CHANNEL_OPTIONS == optionValue.option()) {
            @SuppressWarnings("unchecked")
            final Map<ChannelOption<?>, Object> channelOptions =
                    (Map<ChannelOption<?>, Object>) optionValue.value();
            channelOptions(channelOptions);
        } else {
            options.put(optionValue.option(), optionValue);
        }
        return this;
    }

    /**
     * Adds the specified {@link ClientFactoryOptions}.
     */
    public ClientFactoryBuilder options(ClientFactoryOptions options) {
        requireNonNull(options, "options");
        options.forEach(this::option);
        return this;
    }

    private ClientFactoryOptions buildOptions() {
        options.computeIfAbsent(ClientFactoryOptions.EVENT_LOOP_SCHEDULER_FACTORY, k -> {
            final Function<? super EventLoopGroup, ? extends EventLoopScheduler> eventLoopSchedulerFactory =
                    eventLoopGroup -> new DefaultEventLoopScheduler(
                            eventLoopGroup, maxNumEventLoopsPerEndpoint, maxNumEventLoopsPerHttp1Endpoint,
                            maxNumEventLoopsFunctions);
            return ClientFactoryOptions.EVENT_LOOP_SCHEDULER_FACTORY.newValue(eventLoopSchedulerFactory);
        });

        options.computeIfAbsent(ClientFactoryOptions.ADDRESS_RESOLVER_GROUP_FACTORY, k -> {
            final Function<? super EventLoopGroup,
                    ? extends AddressResolverGroup<? extends InetSocketAddress>> addressResolverGroupFactory =
                    eventLoopGroup -> {
                        // FIXME(ikhoon): Remove DefaultAddressResolverGroup registration after fixing Window
                        //                domain name resolution failure.
                        //                https://github.com/line/armeria/issues/2243
                        if (Flags.useJdkDnsResolver() && dnsResolverGroupCustomizer == null) {
                            return DefaultAddressResolverGroup.INSTANCE;
                        }

                        final DnsResolverGroupBuilder builder = new DnsResolverGroupBuilder();
                        if (dnsResolverGroupCustomizer != null) {
                            dnsResolverGroupCustomizer.accept(builder);
                        }

                        if (builder.meterRegistry0() == null) {
                            final ClientFactoryOptionValue<?> opt = options.getOrDefault(
                                    ClientFactoryOptions.METER_REGISTRY,
                                    ClientFactoryOptions.METER_REGISTRY.newValue(
                                            ClientFactoryOptions.of().meterRegistry()));
                            builder.meterRegistry((MeterRegistry) opt.value());
                        }
                        return builder.build(eventLoopGroup);
                    };
            return ClientFactoryOptions.ADDRESS_RESOLVER_GROUP_FACTORY.newValue(addressResolverGroupFactory);
        });

        if (tlsProvider != null) {
            option(ClientFactoryOptions.TLS_PROVIDER, tlsProvider);
            if (tlsConfig != null) {
                option(ClientFactoryOptions.TLS_CONFIG, tlsConfig);
            }
        }

        final ClientFactoryOptions newOptions = ClientFactoryOptions.of(options.values());
        final long maxConnectionAgeMillis = newOptions.maxConnectionAgeMillis();
        long idleTimeoutMillis = newOptions.idleTimeoutMillis();
        final long pingIntervalMillis = newOptions.pingIntervalMillis();
        final ImmutableList.Builder<ClientFactoryOptionValue<?>> adjustedOptionsBuilder =
                ImmutableList.builderWithExpectedSize(2);

        if (maxConnectionAgeMillis != 0 && idleTimeoutMillis > maxConnectionAgeMillis) {
            adjustedOptionsBuilder
                    .add(ClientFactoryOptions.IDLE_TIMEOUT_MILLIS.newValue(maxConnectionAgeMillis));
            idleTimeoutMillis = maxConnectionAgeMillis;
        }

        if (idleTimeoutMillis > 0 && pingIntervalMillis > 0) {
            final long clampedPingIntervalMillis = Math.max(pingIntervalMillis, MIN_PING_INTERVAL_MILLIS);
            if (clampedPingIntervalMillis >= idleTimeoutMillis) {
                adjustedOptionsBuilder.add(ZERO_PING_INTERVAL);
            } else if (pingIntervalMillis == MIN_PING_INTERVAL_MILLIS) {
                // no-op, clampedPingIntervalMillis is equal to pingIntervalMillis
            } else if (clampedPingIntervalMillis == MIN_PING_INTERVAL_MILLIS) {
                adjustedOptionsBuilder.add(MIN_PING_INTERVAL);
            }
        }

        final Map<ChannelOption<?>, Object> newChannelOptions =
                ChannelUtil.applyDefaultChannelOptions(
                        newOptions.channelOptions(), idleTimeoutMillis);
        adjustedOptionsBuilder.add(ClientFactoryOptions.CHANNEL_OPTIONS.newValue(newChannelOptions));

        final List<ClientFactoryOptionValue<?>> adjustedOptions = adjustedOptionsBuilder.build();
        if (!adjustedOptions.isEmpty()) {
            return ClientFactoryOptions.of(newOptions, adjustedOptions);
        } else {
            return newOptions;
        }
    }

    /**
     * Returns a newly-created {@link ClientFactory} based on the properties of this builder.
     */
    public ClientFactory build() {
        final ClientFactoryOptions baseOptions = buildOptions();
        final BootstrapSslContexts bootstrapSslContexts = buildBootstrapSslContexts(baseOptions);
        final ClientFactoryOptions options = buildTlsOptions(baseOptions, bootstrapSslContexts);
        return new DefaultClientFactory(new HttpClientFactory(options, bootstrapSslContexts,
                                                              autoCloseConnectionPoolListener));
    }

    private ClientFactoryOptions buildTlsOptions(ClientFactoryOptions baseOptions,
                                                 BootstrapSslContexts bootstrapSslContexts) {
        final ClientTlsProvider delegate;
        if (clientTlsProvider != null) {
            delegate = clientTlsProvider;
        } else if (tlsProvider != null) {
            ClientTlsConfig providerTlsConfig = firstNonNull(tlsConfig, ClientTlsConfig.NOOP);
            if (providerTlsConfig.engineType() == null &&
                baseOptions.asMap().containsKey(ClientFactoryOptions.TLS_ENGINE_TYPE)) {
                providerTlsConfig = ClientTlsSpec.builder(providerTlsConfig)
                                                 .engineType(baseOptions.tlsEngineType())
                                                 .build();
            }
            delegate = new TlsProviderAdapter(tlsProvider, providerTlsConfig);
        } else {
            delegate = new BootstrapClientTlsProvider(bootstrapSslContexts);
        }
        final ClientTlsProvider effectiveProvider = new NullCheckingClientTlsProvider(delegate);
        return ClientFactoryOptions.of(
                baseOptions,
                ImmutableList.of(ClientFactoryOptions.CLIENT_TLS_PROVIDER.newValue(effectiveProvider)));
    }

    private BootstrapSslContexts buildBootstrapSslContexts(ClientFactoryOptions options) {
        if (explicitTlsSpec) {
            checkState(insecureHosts.isEmpty(), "Configure tlsNoVerifyHosts() on ClientTlsSpec");
            return new BootstrapSslContexts(clientTlsSpec, options);
        }

        final ClientTlsSpecBuilder builder = clientTlsSpec.toBuilder();
        final Map<?, ?> optionMap = options.asMap();
        if (optionMap.containsKey(ClientFactoryOptions.TLS_CUSTOMIZER)) {
            builder.tlsCustomizer(options.tlsCustomizer());
        }
        if (optionMap.containsKey(ClientFactoryOptions.TLS_ENGINE_TYPE)) {
            builder.engineType(options.tlsEngineType());
        }
        if (tlsNoVerifySet) {
            builder.verifierFactories(TlsPeerVerifierFactory.noVerify());
        } else if (!insecureHosts.isEmpty()) {
            builder.verifierFactories(TlsPeerVerifierFactory.insecureHosts(insecureHosts));
        }
        boolean allowsUnsafeCiphers = options.tlsAllowUnsafeCiphers();
        if (options.tlsConfig() != ClientTlsConfig.NOOP) {
            allowsUnsafeCiphers = options.tlsConfig().allowsUnsafeCiphers();
        }
        builder.allowsUnsafeCiphers(allowsUnsafeCiphers);
        return new BootstrapSslContexts(builder.build(), options);
    }

    @Override
    public String toString() {
        final ToStringHelper helper = MoreObjects.toStringHelper(this).omitNullValues();
        helper.add("options", options);

        if (maxNumEventLoopsPerHttp1Endpoint > 0) {
            helper.add("maxNumEventLoopsPerHttp1Endpoint", maxNumEventLoopsPerHttp1Endpoint);
        }
        if (maxNumEventLoopsPerEndpoint > 0) {
            helper.add("maxNumEventLoopsPerEndpoint", maxNumEventLoopsPerEndpoint);
        }
        if (!maxNumEventLoopsFunctions.isEmpty()) {
            helper.add("maxNumEventLoopsFunctions", maxNumEventLoopsFunctions);
        }

        return helper.toString();
    }
}
