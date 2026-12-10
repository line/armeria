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

import static com.linecorp.armeria.client.ClientFactoryBuilder.MIN_PING_INTERVAL_MILLIS;
import static com.linecorp.armeria.internal.common.util.ChannelUtilTest.TCP_USER_TIMEOUT_BUFFER_MILLIS;
import static io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS;
import static io.netty.channel.ChannelOption.SO_LINGER;
import static io.netty.channel.epoll.EpollChannelOption.TCP_USER_TIMEOUT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.function.Consumer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.linecorp.armeria.common.Flags;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.TlsKeyPair;
import com.linecorp.armeria.common.TlsPeerVerifierFactory;
import com.linecorp.armeria.common.TlsProvider;
import com.linecorp.armeria.common.util.TlsEngineType;
import com.linecorp.armeria.common.util.TransportType;
import com.linecorp.armeria.internal.common.util.MinifiedBouncyCastleProvider;

import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.ChannelOption;
import io.netty.handler.ssl.JdkSslContext;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.OpenSslContext;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.resolver.DefaultAddressResolverGroup;
import io.netty.util.ReferenceCountUtil;

class ClientFactoryBuilderTest {

    @Test
    void tlsSpecAndLegacyTlsAreMutuallyExclusive() throws Exception {
        final ClientTlsSpec spec = ClientTlsSpec.of();
        final TlsKeyPair keyPair = TlsKeyPair.ofSelfSigned("client.example");
        final KeyManagerFactory keyManagerFactory =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        assertThatThrownBy(() -> ClientFactory.builder().tls(spec).tls(keyPair))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ClientFactory.builder().tls(keyPair).tls(spec))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ClientFactory.builder().tls(spec).tls(keyManagerFactory))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ClientFactory.builder().tls(keyManagerFactory).tls(spec))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void tlsSpecAndFactoryInsecureHostsAreMutuallyExclusive() {
        final ClientTlsSpec spec = ClientTlsSpec.of();
        final ClientFactoryBuilder specFirst = ClientFactory.builder().tls(spec).tlsNoVerifyHosts("localhost");
        final ClientFactoryBuilder hostsFirst = ClientFactory.builder().tlsNoVerifyHosts("localhost").tls(spec);
        assertThatThrownBy(specFirst::build)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tlsNoVerifyHosts");
        assertThatThrownBy(hostsFirst::build)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tlsNoVerifyHosts");
    }

    @Test
    void emptyFactoryInsecureHostsAreIgnored() {
        final ClientTlsSpec spec = ClientTlsSpec.of();
        final ClientRequestContext ctx = mock(ClientRequestContext.class);
        when(ctx.sessionProtocol()).thenReturn(SessionProtocol.HTTPS);
        try (ClientFactory factory1 = ClientFactory.builder().tlsNoVerifyHosts().tls(spec).build();
             ClientFactory factory2 = ClientFactory.builder().tls(spec).tlsNoVerifyHosts().build()) {
            assertThat(factory1.options().clientTlsProvider().clientTlsSpec(ctx).verifierFactories()).isNull();
            assertThat(factory2.options().clientTlsProvider().clientTlsSpec(ctx).verifierFactories()).isNull();
        }
        assertThatCode(() -> ClientFactory.builder().tlsNoVerifyHosts().tlsNoVerify())
                .doesNotThrowAnyException();
    }

    @Test
    void tlsSpecAndCustomizerAreMutuallyExclusive() {
        final ClientTlsSpec spec = ClientTlsSpec.of();
        assertThatThrownBy(() -> ClientFactory.builder().tls(spec).tlsCustomizer(b -> {}))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tlsCustomizer");
        assertThatThrownBy(() -> ClientFactory.builder().tlsCustomizer(b -> {}).tls(spec))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tlsCustomizer");
        assertThatThrownBy(() -> ClientFactory.builder().tls(spec)
                                              .option(ClientFactoryOptions.TLS_CUSTOMIZER, b -> {}))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tlsCustomizer");
        assertThatThrownBy(() -> ClientFactory.builder().option(ClientFactoryOptions.TLS_CUSTOMIZER, b -> {})
                                              .tls(spec))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tlsCustomizer");
    }

    @Test
    void tlsSpecPreservesItsPeerVerification() {
        final TlsPeerVerifierFactory verifier = delegate -> delegate;
        final ClientTlsSpec spec = ClientTlsSpec.builder().verifierFactories(verifier).build();
        try (ClientFactory factory = ClientFactory.builder().tlsNoVerify().tls(spec).build()) {
            final ClientRequestContext ctx = mock(ClientRequestContext.class);
            when(ctx.sessionProtocol()).thenReturn(SessionProtocol.HTTPS);
            assertThat(factory.options().clientTlsProvider().clientTlsSpec(ctx))
                    .extracting(ClientTlsSpec::verifierFactories).isEqualTo(spec.verifierFactories());
        }
    }

    @Test
    void tlsCustomizerTakesPrecedenceOverSpecSettings() {
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .engineType(TlsEngineType.JDK)
                                                .tlsCustomizer(b -> b.endpointIdentificationAlgorithm("LDAPS"))
                                                .build();
        assertThat(endpointIdentificationAlgorithm(spec)).isEqualTo("LDAPS");
        assertThat(endpointIdentificationAlgorithm(
                spec.toBuilder().endpointIdentificationAlgorithm("HTTPS").build())).isEqualTo("LDAPS");
    }

    @ParameterizedTest
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void customizerCanOverrideExplicitEngine(boolean withProvider, boolean explicitEngine) {
        final TlsEngineType defaultEngine = Flags.tlsEngineType();
        final TlsEngineType customizerEngine = defaultEngine == TlsEngineType.JDK ? TlsEngineType.OPENSSL
                                                                                : TlsEngineType.JDK;
        if (customizerEngine == TlsEngineType.OPENSSL) {
            assumeThat(OpenSsl.isAvailable()).isTrue();
        }
        final ClientRequestContext ctx = mock(ClientRequestContext.class);
        when(ctx.sessionProtocol()).thenReturn(SessionProtocol.HTTPS);

        final Consumer<SslContextBuilder> customizer = b -> b.sslProvider(customizerEngine.sslProvider());
        final ClientFactoryBuilder builder = ClientFactory.builder();
        if (withProvider) {
            final ClientTlsConfig config = ClientTlsConfig.builder().tlsCustomizer(customizer).build();
            builder.tlsProvider(hostname -> null, config);
        } else {
            builder.tlsCustomizer(customizer);
        }
        if (explicitEngine) {
            builder.tlsEngineType(defaultEngine);
        }

        try (ClientFactory factory = builder.build()) {
            final ClientTlsSpec spec = factory.options().clientTlsProvider().clientTlsSpec(ctx);
            assertThat(spec.engineType()).isEqualTo(explicitEngine ? defaultEngine : null);
            final SslContext context = spec.toSslContext();
            try {
                assertThat(context).isInstanceOf(customizerEngine == TlsEngineType.JDK ? JdkSslContext.class
                                                                                      : OpenSslContext.class);
            } finally {
                ReferenceCountUtil.release(context);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({ "false, JDK", "true, OPENSSL" })
    void providerUsesConfiguredEngine(boolean withConfig, TlsEngineType expectedEngine) {
        final ClientFactoryBuilder builder = ClientFactory.builder().tlsEngineType(TlsEngineType.JDK);
        final TlsProvider tlsProvider = hostname -> null;
        if (withConfig) {
            final ClientTlsConfig config = ClientTlsConfig.builder().engineType(expectedEngine).build();
            builder.tlsProvider(tlsProvider, config);
        } else {
            builder.tlsProvider(tlsProvider);
        }

        final ClientRequestContext ctx = mock(ClientRequestContext.class);
        when(ctx.sessionProtocol()).thenReturn(SessionProtocol.HTTPS);
        try (ClientFactory factory = builder.build()) {
            assertThat(factory.options().clientTlsProvider().clientTlsSpec(ctx).engineType())
                    .isEqualTo(expectedEngine);
        }
    }

    @Test
    void tlsProviderRejectsConfigWithLocalKeyMaterial() throws Exception {
        final TlsProvider provider = hostname -> null;
        final ClientTlsSpec keyPairSpec = ClientTlsSpec.builder().tlsKeyPair(TlsKeyPair.ofSelfSigned()).build();
        final KeyManagerFactory keyManagerFactory =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        final ClientTlsSpec keyManagerSpec =
                ClientTlsSpec.builder().keyManagerFactory(keyManagerFactory).build();
        final ClientFactoryBuilder builder = ClientFactory.builder();

        assertThatThrownBy(() -> builder.tlsProvider(provider, keyPairSpec))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tlsConfig must not contain local TLS key material");
        assertThatThrownBy(() -> builder.tlsProvider(provider, keyManagerSpec))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("tlsConfig must not contain local TLS key material");

        assertThat(builder.tls(keyPairSpec)).isSameAs(builder);
    }

    @Test
    void providerCertificatesOverrideSharedTrustConfig() throws Exception {
        final TlsKeyPair keyPair = TlsKeyPair.ofSelfSigned("peer.example");
        final TlsProvider provider = TlsProvider.builder()
                                                .keyPair(keyPair)
                                                .trustedCertificates("peer.example", keyPair.certificateChain())
                                                .build();
        final TrustManagerFactory trustManagerFactory =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        final ClientTlsConfig config = ClientTlsConfig.builder()
                                                      .trustManagerFactory(trustManagerFactory)
                                                      .build();
        final ClientRequestContext ctx = mock(ClientRequestContext.class);
        when(ctx.sessionProtocol()).thenReturn(SessionProtocol.HTTPS);

        try (ClientFactory factory = ClientFactory.builder().tlsProvider(provider, config).build()) {
            final ClientTlsProvider tlsProvider = factory.options().clientTlsProvider();
            when(ctx.sniHostname()).thenReturn("peer.example");
            final ClientTlsSpec providerSpec = tlsProvider.clientTlsSpec(ctx);
            assertThat(providerSpec.trustedCertificates())
                    .containsExactlyElementsOf(keyPair.certificateChain());
            assertThat(providerSpec.trustManagerFactory()).isNull();

            when(ctx.sniHostname()).thenReturn("other.example");
            final ClientTlsSpec fallbackSpec = tlsProvider.clientTlsSpec(ctx);
            assertThat(fallbackSpec.trustManagerFactory()).isSameAs(trustManagerFactory);
        }
    }

    @Test
    void reusedLegacyCustomizerOverridesExplicitTlsSpec() {
        final ClientRequestContext ctx = mock(ClientRequestContext.class);
        when(ctx.sessionProtocol()).thenReturn(SessionProtocol.HTTPS);
        try (ClientFactory legacyFactory = ClientFactory.builder()
                                                        .tlsEngineType(TlsEngineType.JDK)
                                                        .tlsCustomizer(b -> b.endpointIdentificationAlgorithm(
                                                                "LDAPS"))
                                                        .build()) {
            final ClientTlsSpec legacySpec = legacyFactory.options().clientTlsProvider().clientTlsSpec(ctx);
            assertThat(endpointIdentificationAlgorithm(legacySpec)).isEqualTo("LDAPS");

            final ClientTlsSpec spec = legacySpec.toBuilder().endpointIdentificationAlgorithm("HTTPS").build();
            try (ClientFactory factory = ClientFactory.builder().tls(spec).build()) {
                final ClientTlsSpec effectiveSpec = factory.options().clientTlsProvider().clientTlsSpec(ctx);
                assertThat(endpointIdentificationAlgorithm(effectiveSpec)).isEqualTo("LDAPS");
            }
        }
    }

    private static String endpointIdentificationAlgorithm(ClientTlsSpec spec) {
        final SslContext context = spec.toSslContext();
        SSLEngine engine = null;
        try {
            engine = context.newEngine(ByteBufAllocator.DEFAULT, "localhost", 443);
            return engine.getSSLParameters().getEndpointIdentificationAlgorithm();
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void addressResolverGroupFactoryAndDomainNameResolverCustomizerAreMutuallyExclusive() {
        final ClientFactoryBuilder builder1 = ClientFactory.builder();
        builder1.addressResolverGroupFactory(eventLoopGroup -> null);
        assertThatThrownBy(() -> builder1.domainNameResolverCustomizer(b -> {
        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mutually exclusive");

        final ClientFactoryBuilder builder2 = ClientFactory.builder();
        builder2.domainNameResolverCustomizer(b -> {
        });
        assertThatThrownBy(() -> builder2.addressResolverGroupFactory(eventLoopGroup -> null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mutually exclusive");
    }

    @Test
    void maxNumEventLoopsAndEventLoopSchedulerFactoryAreMutuallyExclusive() {
        final ClientFactoryBuilder builder1 = ClientFactory.builder();
        builder1.maxNumEventLoopsPerEndpoint(2);

        assertThatThrownBy(() -> builder1.eventLoopSchedulerFactory(
                eventLoopGroup -> mock(EventLoopScheduler.class))).isInstanceOf(IllegalStateException.class);

        final ClientFactoryBuilder builder2 = ClientFactory.builder();
        builder2.eventLoopSchedulerFactory(eventLoopGroup -> mock(EventLoopScheduler.class));

        assertThatThrownBy(() -> builder2.maxNumEventLoopsPerEndpoint(2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mutually exclusive");
    }

    @Test
    void tlsNoVerifyAndTlsNoVerifyHostsAreMutuallyExclusive() {
        final ClientFactoryBuilder builder1 = ClientFactory.builder();
        builder1.tlsNoVerify();

        assertThatThrownBy(() -> builder1.tlsNoVerifyHosts("localhost"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mutually exclusive");

        final ClientFactoryBuilder builder2 = ClientFactory.builder();
        builder2.tlsNoVerifyHosts("localhost");

        assertThatThrownBy(builder2::tlsNoVerify)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mutually exclusive");
    }

    @Test
    void shouldInheritClientFactoryOptions() {
        try (ClientFactory factory1 = ClientFactory.builder()
                                                   .maxNumEventLoopsPerEndpoint(2)
                                                   .connectTimeoutMillis(5000)
                                                   .build();
             ClientFactory factory2 = ClientFactory.builder()
                                                   .options(factory1.options())
                                                   .idleTimeoutMillis(30000)
                                                   .build()) {

            final ClientFactoryOptions factory1Option = factory1.options();
            final ClientFactoryOptions factory2Option = factory2.options();
            for (ClientFactoryOptionValue<?> optionValue : factory2.options()) {
                final ClientFactoryOption<?> option = optionValue.option();
                if (option.compareTo(ClientFactoryOptions.IDLE_TIMEOUT_MILLIS) == 0) {
                    assertThat(factory1Option.get(option)).isNotEqualTo(factory2Option.get(option));
                } else if (option.compareTo(ClientFactoryOptions.CLIENT_TLS_PROVIDER) == 0) {
                    // Always rebuilt by build(), so identity differs.
                    continue;
                } else {
                    assertThat(factory1Option.get(option)).isEqualTo(factory2Option.get(option));
                }
            }
        }
    }

    @Test
    void shouldPreserveChannelOptionInClientFactory() {
        try (ClientFactory factory = ClientFactory.builder()
                                                  .options(ClientFactoryOptions.of())
                                                  .build()) {
            final Map<ChannelOption<?>, Object> channelOptions =
                    factory.options().get(ClientFactoryOptions.CHANNEL_OPTIONS);
            final int connectTimeoutMillis = (int) channelOptions.get(CONNECT_TIMEOUT_MILLIS);
            assertThat(connectTimeoutMillis).isEqualTo(Flags.defaultConnectTimeoutMillis());
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "com.linecorp.armeria.useJdkDnsResolver", matches = "true")
    void useDefaultAddressResolverGroup() {
        final DefaultClientFactory clientFactory = (DefaultClientFactory) ClientFactory.ofDefault();
        assertThat(clientFactory.addressResolverGroup()).isSameAs(DefaultAddressResolverGroup.INSTANCE);
    }

    @Test
    @DisabledIfSystemProperty(named = "com.linecorp.armeria.useJdkDnsResolver", matches = "true")
    void useRefreshingAddressResolverGroup() {
        final DefaultClientFactory clientFactory = (DefaultClientFactory) ClientFactory.ofDefault();
        assertThat(clientFactory.addressResolverGroup()).isInstanceOf(RefreshingAddressResolverGroup.class);
    }

    @ParameterizedTest
    @CsvSource({ "pkcs5.key", "pkcs8.key" })
    void shouldAllowPkcsPrivateKeys(String privateKeyPath) {
        final String resourceRoot =
                '/' + MinifiedBouncyCastleProvider.class.getPackage().getName().replace('.', '/') + '/';
        ClientFactory.builder().tlsCustomizer(sslCtxBuilder -> {
            sslCtxBuilder.keyManager(
                    getClass().getResourceAsStream(resourceRoot + "test.crt"),
                    getClass().getResourceAsStream(resourceRoot + privateKeyPath));
        }).build().close();
    }

    @Test
    void positivePingIntervalShouldBeGreaterThan1Second() {
        try (ClientFactory factory1 = ClientFactory.builder()
                                                   .idleTimeoutMillis(10000)
                                                   .pingIntervalMillis(0)
                                                   .build()) {
            assertThat(factory1.options().idleTimeoutMillis()).isEqualTo(10000);
            assertThat(factory1.options().pingIntervalMillis()).isEqualTo(0);

            assertThatThrownBy(() -> {
                ClientFactory.builder()
                             .idleTimeoutMillis(10000)
                             .pingIntervalMillis(MIN_PING_INTERVAL_MILLIS - 1)
                             .build();
            }).isInstanceOf(IllegalArgumentException.class)
              .hasMessageContaining("(expected: >= " + MIN_PING_INTERVAL_MILLIS + " or == 0)");
        }

        try (ClientFactory factory2 = ClientFactory.builder()
                                                   .idleTimeoutMillis(10000)
                                                   .pingIntervalMillis(10000)
                                                   .build()) {
            assertThat(factory2.options().idleTimeoutMillis()).isEqualTo(10000);
            assertThat(factory2.options().pingIntervalMillis()).isEqualTo(0);
        }

        try (ClientFactory factory3 = ClientFactory.builder()
                                                   .idleTimeoutMillis(15000)
                                                   .pingIntervalMillis(MIN_PING_INTERVAL_MILLIS)
                                                   .build()) {
            assertThat(factory3.options().idleTimeoutMillis()).isEqualTo(15000);
            assertThat(factory3.options().pingIntervalMillis()).isEqualTo(MIN_PING_INTERVAL_MILLIS);
        }

        try (ClientFactory factory4 = ClientFactory.builder()
                                                   .idleTimeoutMillis(15000)
                                                   .pingIntervalMillis(14999)
                                                   .build()) {
            assertThat(factory4.options().idleTimeoutMillis()).isEqualTo(15000);
            assertThat(factory4.options().pingIntervalMillis()).isEqualTo(14999);
        }
    }

    @CsvSource({
            "0,     10000",
            "15000, 20000",
            "20000, 15000",
    })
    @ParameterizedTest
    void pingIntervalShouldBeLessThanIdleTimeout(long idleTimeoutMillis, long pingIntervalMillis) {
        try (ClientFactory factory = ClientFactory.builder()
                                                  .idleTimeoutMillis(idleTimeoutMillis)
                                                  .pingIntervalMillis(pingIntervalMillis)
                                                  .build()) {
            assertThat(factory.options().idleTimeoutMillis()).isEqualTo(idleTimeoutMillis);
            if (idleTimeoutMillis > 0 && pingIntervalMillis >= idleTimeoutMillis) {
                assertThat(factory.options().pingIntervalMillis()).isEqualTo(0);
            } else {
                assertThat(factory.options().pingIntervalMillis()).isEqualTo(pingIntervalMillis);
            }
        }
    }

    @CsvSource({
            "9999,  0",
            "9999,  10000",
            "10000, 10000",
            "10000, 10001",
            "0,     10001",
    })
    @ParameterizedTest
    void clampedIdleTimeout(long idleTimeoutMillis, long maxConnectionAgeMillis) {
        try (ClientFactory factory = ClientFactory.builder()
                                                  .idleTimeoutMillis(idleTimeoutMillis)
                                                  .maxConnectionAgeMillis(maxConnectionAgeMillis)
                                                  .build()) {
            assertThat(factory.options().maxConnectionAgeMillis()).isEqualTo(maxConnectionAgeMillis);

            if (maxConnectionAgeMillis == 0) {
                // Preserve the specified idleTimeoutMillis
                assertThat(factory.options().idleTimeoutMillis()).isEqualTo(idleTimeoutMillis);
            } else if (maxConnectionAgeMillis > 0) {
                assertThat(factory.options().idleTimeoutMillis())
                        .isEqualTo(Math.min(idleTimeoutMillis, maxConnectionAgeMillis));
            }
        }
    }

    @Test
    void clampedIdleTimeoutShouldAdjustPingTimeout() {
        final int idleTimeoutMillis = 3000;
        final int maxConnectionAgeMillis = 1000;
        final int pingIntervalMillis = 2000;
        try (ClientFactory factory = ClientFactory.builder()
                                                  .idleTimeoutMillis(idleTimeoutMillis)
                                                  .maxConnectionAgeMillis(maxConnectionAgeMillis)
                                                  .pingIntervalMillis(pingIntervalMillis)
                                                  .build()) {
            // idleTimeout should not be greater than maxConnectionAge.
            assertThat(factory.options().idleTimeoutMillis()).isEqualTo(maxConnectionAgeMillis);
            // pingInterval should be disabled because idleTimeout will work first.
            assertThat(factory.options().pingIntervalMillis()).isEqualTo(0);
        }
    }

    @Test
    void maxConnectionAgeJitterRate() {
        try (ClientFactory factory = ClientFactory.builder()
                                                  .maxConnectionAgeJitterRate(0.1)
                                                  .build()) {
            assertThat(factory.options().maxConnectionAgeJitterRate()).isEqualTo(0.1);
        }
    }

    @Test
    void maxConnectionAgeJitterRateDefaultsToFlag() {
        try (ClientFactory factory = ClientFactory.builder().build()) {
            assertThat(factory.options().maxConnectionAgeJitterRate())
                    .isEqualTo(Flags.defaultMaxClientConnectionAgeJitterRate())
                    .isEqualTo(0.1);
        }
    }

    @Test
    void invalidMaxConnectionAgeJitterRate() {
        assertThatThrownBy(() -> ClientFactory.builder().maxConnectionAgeJitterRate(-0.1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected: >= 0.0 and <= 1.0");
        assertThatThrownBy(() -> ClientFactory.builder().maxConnectionAgeJitterRate(1.1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected: >= 0.0 and <= 1.0");
        assertThatThrownBy(() -> ClientFactory.builder().maxConnectionAgeJitterRate(Double.NaN))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected: >= 0.0 and <= 1.0");
    }

    @Test
    void invalidMaxConnectionAgeJitterRateOption() {
        assertThatThrownBy(() -> ClientFactory.builder().option(
                ClientFactoryOptions.MAX_CONNECTION_AGE_JITTER_RATE, 1.1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected: >= 0.0 and <= 1.0");
    }

    @Test
    void defaultTcpUserTimeoutSet() {
        assumeThat(Flags.transportType()).isEqualTo(TransportType.EPOLL);

        final int lingerMillis = 100;
        final int idleTimeoutMillis = 10_000;
        try (ClientFactory factory = ClientFactory.builder()
                                                  .idleTimeoutMillis(idleTimeoutMillis)
                                                  .channelOption(SO_LINGER, lingerMillis)
                                                  .build()) {
            assertThat(factory.options().channelOptions()).containsOnly(
                    entry(TCP_USER_TIMEOUT, idleTimeoutMillis + TCP_USER_TIMEOUT_BUFFER_MILLIS),
                    entry(SO_LINGER, lingerMillis),
                    entry(CONNECT_TIMEOUT_MILLIS, (int) Flags.defaultConnectTimeoutMillis()));
        }

        // user defined value is respected
        final int userDefinedValue = 3000;
        try (ClientFactory factory = ClientFactory.builder()
                                                  .idleTimeoutMillis(idleTimeoutMillis)
                                                  .channelOption(SO_LINGER, lingerMillis)
                                                  .channelOption(TCP_USER_TIMEOUT, userDefinedValue)
                                                  .build()) {
            assertThat(factory.options().channelOptions()).containsOnly(
                    entry(TCP_USER_TIMEOUT, userDefinedValue), entry(SO_LINGER, lingerMillis),
                    entry(CONNECT_TIMEOUT_MILLIS, (int) Flags.defaultConnectTimeoutMillis()));
        }
    }

    @Test
    void defaultKeepAliveOnPingSet() {
        try (ClientFactory factory = ClientFactory.builder().build()) {
            assertThat(factory.options().keepAliveOnPing()).isFalse();
        }

        try (ClientFactory factory = ClientFactory.builder().idleTimeoutMillis(1000, true).build()) {
            assertThat(factory.options().keepAliveOnPing()).isTrue();
        }
    }

    @Test
    void emptyProcessorValidation() {
        final ClientPreprocessors preprocessors = ClientPreprocessors.of();
        assertThatThrownBy(() -> Clients.newClient(preprocessors, WebClient.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("At least one preprocessor must be set");
    }

    @Test
    void undefinedUriClientNeedsOneHttpPreprocessor() {
        final ClientPreprocessors preprocessors =
                ClientPreprocessors.ofRpc(RpcPreprocessor.of(SessionProtocol.HTTP, Endpoint.of("1.2.3.4")));
        assertThatThrownBy(() -> Clients.newClient(preprocessors, WebClient.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("At least one preprocessor must be specified for http-based clients");
    }
}
