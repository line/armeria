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
package com.linecorp.armeria.internal.common.util;

import static com.linecorp.armeria.internal.common.util.SslContextUtil.BAD_HTTP2_CIPHERS;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.net.URI;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import javax.net.ssl.KeyManager;
import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLContextSpi;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

import org.assertj.core.api.AbstractThrowableAssert;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;

import com.linecorp.armeria.client.ClientFactory;
import com.linecorp.armeria.client.ClientFactoryBuilder;
import com.linecorp.armeria.client.ClientTlsSpec;
import com.linecorp.armeria.client.ClientTlsSpecBuilder;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.Flags;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.TlsKeyPair;
import com.linecorp.armeria.common.TlsPeerVerifierFactory;
import com.linecorp.armeria.common.TlsVersion;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.util.Exceptions;
import com.linecorp.armeria.common.util.SystemInfo;
import com.linecorp.armeria.common.util.TlsEngineType;
import com.linecorp.armeria.server.Server;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.server.ServerTlsProvider;
import com.linecorp.armeria.server.ServerTlsSpec;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.JdkSslContext;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.OpenSslContext;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import io.netty.handler.ssl.util.SimpleTrustManagerFactory;
import io.netty.util.ReferenceCountUtil;

class SslContextUtilTest {

    private static final TlsKeyPair serverKeyPair = TlsKeyPair.ofSelfSigned("localhost");

    @RegisterExtension
    static final ServerExtension httpsServer = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.https(0).tls(serverKeyPair)
              .service("/", (ctx, req) -> HttpResponse.of(requireNonNull(ctx.sslSession()).getProtocol()));
        }
    };

    @Test
    void openSsl() {
        final Set<TlsVersion> supportedProtocols = SslContextUtil.supportedTlsVersions(SslProvider.OPENSSL);
        assertThat(supportedProtocols).contains(TlsVersion.TLS_1_2, TlsVersion.TLS_1_3);
    }

    @Test
    void jdkSsl() {
        final Set<TlsVersion> supportedProtocols = SslContextUtil.supportedTlsVersions(SslProvider.JDK);
        if (SystemInfo.javaVersion() >= 11) {
            assertThat(supportedProtocols).contains(TlsVersion.TLS_1_2, TlsVersion.TLS_1_3);
        } else {
            assertThat(supportedProtocols).contains(TlsVersion.TLS_1_2);
        }
    }

    @Test
    void checkVersionsSupported() {
        assertThatThrownBy(() -> {
            SslContextUtil.checkVersionsSupported(ImmutableSet.of(TlsVersion.TLS_1_3),
                                                  ImmutableList.of("TLSv1.2"), SslProvider.JDK.name());
        }).isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Unsupported TLS protocol: TLSv1.3 for JDK");
    }

    @Test
    void validatesVersionsAgainstCustomizedProvider() {
        final Provider provider = new Tls12Provider();
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .tlsVersion(TlsVersion.TLS_1_3)
                                                .tlsCustomizer(b -> b.sslProvider(SslProvider.JDK)
                                                                     .sslContextProvider(provider))
                                                .build();
        assertThatThrownBy(() -> ReferenceCountUtil.release(spec.toSslContext()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported TLS protocol: TLSv1.3 for " + provider.getName());
    }

    @Test
    void repeatedNoVerifyKeepsCustomizerTrustPrecedence() {
        final AtomicBoolean trustManagerRequested = new AtomicBoolean();
        final TrustManagerFactory trustManagerFactory = new SimpleTrustManagerFactory() {
            @Override
            protected void engineInit(KeyStore keyStore) {}

            @Override
            protected void engineInit(ManagerFactoryParameters parameters) {}

            @Override
            protected TrustManager[] engineGetTrustManagers() {
                trustManagerRequested.set(true);
                return new TrustManager[0];
            }
        };
        final TlsPeerVerifierFactory noVerify = TlsPeerVerifierFactory.noVerify();
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .engineType(TlsEngineType.JDK)
                                                .verifierFactories(noVerify, noVerify)
                                                .tlsCustomizer(b -> b.trustManager(trustManagerFactory))
                                                .build();

        ReferenceCountUtil.release(spec.toSslContext());
        assertThat(trustManagerRequested).isTrue();
    }

    @Test
    void skipsHttp2CipherValidationForCustomizerCipherSuites() {
        final String cipher = getBadCipher();
        assumeThat(cipher).isNotNull();
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .tlsVersion(TlsVersion.TLS_1_2)
                                                .ciphers("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256")
                                                .tlsCustomizer(builder -> builder.ciphers(ImmutableList.of(
                                                        "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", cipher)))
                                                .build();
        final SslContext sslContext = spec.toSslContext();
        try {
            assertThat(sslContext.cipherSuites()).contains(cipher);
        } finally {
            ReferenceCountUtil.release(sslContext);
        }
    }

    @Test
    void rejectsEmptyFilteredCipherSuites() {
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .alpnProtocols(SessionProtocol.H1)
                                                .engineType(TlsEngineType.JDK)
                                                .ciphers("unsupported-cipher")
                                                .build();
        assertThatThrownBy(spec::toSslContext)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SSLContext has no cipher suites enabled");
    }

    @Test
    void tlsSpecForUnsafeTlsCipher() {
        final String cipher = getBadCipher();
        assumeThat(cipher).isNotNull();

        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .ciphers("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", cipher)
                                                .build();
        final ClientTlsSpec customizedSpec =
                spec.toBuilder().tlsCustomizer(builder -> builder.ciphers(ImmutableList.of(
                        "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"))).build();
        assertThatThrownBy(() -> ReferenceCountUtil.release(customizedSpec.toSslContext()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("bad cipher suite");

        final SslContext sslContext = spec.toBuilder()
                                          .allowsUnsafeCiphers(true)
                                          .build()
                                          .toSslContext();
        ReferenceCountUtil.release(sslContext);
    }

    @ParameterizedTest
    @EnumSource(value = TlsEngineType.class, names = { "JDK", "OPENSSL" })
    void tls13OnlySpecsNegotiateHttp2(TlsEngineType engineType) {
        if (engineType == TlsEngineType.OPENSSL) {
            assumeThat(OpenSsl.isAvailable()).isTrue();
        }
        assumeThat(SslContextUtil.supportedTlsVersions(engineType.sslProvider())).contains(TlsVersion.TLS_1_3);

        final ServerTlsSpec serverTlsSpec = ServerTlsSpec.builder()
                                                        .tlsKeyPair(TlsKeyPair.ofSelfSigned("localhost"))
                                                        .engineType(engineType)
                                                        .tlsVersion(TlsVersion.TLS_1_3)
                                                        .ciphers("TLS_AES_256_GCM_SHA384")
                                                        .build();
        final ClientTlsSpec clientTlsSpec = ClientTlsSpec.builder()
                                                        .verifierFactories(TlsPeerVerifierFactory.noVerify())
                                                        .engineType(engineType)
                                                        .tlsVersion(TlsVersion.TLS_1_3)
                                                        .ciphers("TLS_AES_256_GCM_SHA384")
                                                        .build();
        assertTls13Only(serverTlsSpec.toSslContext(), engineType);
        assertTls13Only(clientTlsSpec.toSslContext(), engineType);

        try (Server server = Server.builder()
                                   .https(0)
                                   .tlsProvider(ServerTlsProvider.of(ctx -> serverTlsSpec))
                                   .service("/", (ctx, req) -> HttpResponse.of(
                                           requireNonNull(ctx.sslSession()).getProtocol()))
                                   .build();
             ClientFactory clientFactory = ClientFactory.builder().tlsEngineType(engineType).build()) {
            server.start().join();
            final WebClient client = WebClient.builder("h2://127.0.0.1:" + server.activeLocalPort())
                                              .factory(clientFactory)
                                              .build();
            assertThat(client.blocking().prepare().clientTlsSpec(clientTlsSpec).get("/")
                             .execute().contentUtf8()).isEqualTo("TLSv1.3");
        }
    }

    private static void assertTls13Only(SslContext sslContext, TlsEngineType engineType) {
        SSLEngine engine = null;
        try {
            final Class<? extends SslContext> contextType =
                    engineType == TlsEngineType.JDK ? JdkSslContext.class : OpenSslContext.class;
            assertThat(sslContext).isInstanceOf(contextType);
            engine = sslContext.newEngine(ByteBufAllocator.DEFAULT);
            assertThat(engine.getEnabledProtocols()).filteredOn(protocol -> !"SSLv2Hello".equals(protocol))
                                                    .containsExactly("TLSv1.3");
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(sslContext);
        }
    }

    @ParameterizedTest
    @EnumSource(value = TlsEngineType.class, names = { "JDK", "OPENSSL" })
    void tls13OnlyDoesNotRequireTls12Cipher(TlsEngineType engineType) {
        if (engineType == TlsEngineType.OPENSSL) {
            assumeThat(OpenSsl.isAvailable()).isTrue();
        }
        assumeThat(SslContextUtil.supportedTlsVersions(engineType.sslProvider())).contains(TlsVersion.TLS_1_3);

        final ClientFactory factory =
                ClientFactory.builder().tlsNoVerify()
                             .tlsEngineType(engineType)
                             .tlsCustomizer(builder -> {
                                 builder.protocols("TLSv1.3");
                                 builder.ciphers(ImmutableList.of("TLS_AES_256_GCM_SHA384"));
                             })
                             .build();
        try (ClientFactory ignored = factory) {
            final WebClient client = WebClient.builder(httpsServer.uri(SessionProtocol.H2))
                                              .factory(factory).build();
            assertThat(client.blocking().get("/").contentUtf8()).isEqualTo("TLSv1.3");
        }
    }

    @Test
    void tlsNoVerifyAfterSpecPreservesTlsVersion() {
        final TlsKeyPair otherKeyPair = TlsKeyPair.ofSelfSigned("other.example");
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .engineType(TlsEngineType.JDK)
                                                .tlsVersion(TlsVersion.TLS_1_2)
                                                .trustedCertificates(otherKeyPair.certificateChain())
                                                .build();
        try (ClientFactory factory = ClientFactory.builder()
                                                  .tls(spec)
                                                  .tlsNoVerify()
                                                  .build()) {
            final WebClient client = WebClient.builder(httpsServer.uri(SessionProtocol.HTTPS))
                                              .factory(factory)
                                              .build();
            assertThat(client.blocking().get("/").contentUtf8()).isEqualTo("TLSv1.2");
        }
    }

    @ParameterizedTest
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void customizerTrustTakesPrecedenceOverNoVerify(boolean withSpec, boolean perHost) {
        final URI uri = httpsServer.uri(SessionProtocol.HTTPS);
        final TlsKeyPair unrelatedKeyPair = TlsKeyPair.ofSelfSigned("unrelated.example");
        final Consumer<SslContextBuilder> customizer =
                builder -> builder.trustManager(unrelatedKeyPair.certificateChain());
        try (ClientFactory factory = noVerifyFactory(uri, withSpec, perHost, null)) {
            final WebClient client = WebClient.builder(uri).factory(factory).build();
            assertThat(client.blocking().get("/").status().isSuccess()).isTrue();
        }
        try (ClientFactory factory = noVerifyFactory(uri, withSpec, perHost, customizer)) {
            final WebClient client = WebClient.builder(uri).factory(factory).build();
            assertThatThrownBy(() -> client.blocking().get("/"))
                    .hasCauseInstanceOf(SSLHandshakeException.class);
        }
    }

    private static ClientFactory noVerifyFactory(URI uri, boolean withSpec, boolean perHost,
                                                 @Nullable Consumer<SslContextBuilder> customizer) {
        final ClientFactoryBuilder builder = ClientFactory.builder().tlsEngineType(TlsEngineType.JDK);
        if (withSpec) {
            final ClientTlsSpecBuilder specBuilder = ClientTlsSpec.builder().engineType(TlsEngineType.JDK);
            if (customizer != null) {
                specBuilder.tlsCustomizer(customizer);
            }
            if (perHost) {
                specBuilder.tlsNoVerifyHosts(uri.getHost());
            }
            builder.tls(specBuilder.build());
        } else if (customizer != null) {
            builder.tlsCustomizer(customizer);
        }
        if (!perHost) {
            builder.tlsNoVerify();
        } else if (!withSpec) {
            builder.tlsNoVerifyHosts(uri.getHost());
        }
        return builder.build();
    }

    @ParameterizedTest
    @CsvSource({ "false, false", "true, false", "false, true" })
    void customizerTrustTakesPrecedenceOverExplicitTrust(boolean mixedVerifiers, boolean perHostException) {
        final TlsKeyPair unrelatedKeyPair = TlsKeyPair.ofSelfSigned("unrelated.example");
        final ClientTlsSpecBuilder builder =
                ClientTlsSpec.builder()
                             .engineType(TlsEngineType.JDK)
                             .trustedCertificates((mixedVerifiers ? serverKeyPair : unrelatedKeyPair)
                                                          .certificateChain());
        if (perHostException) {
            builder.tlsNoVerifyHosts("ignored.example");
        } else if (mixedVerifiers) {
            builder.verifierFactories(
                    TlsPeerVerifierFactory.noVerify(), delegate -> (chain, auth, engine) -> {
                        throw new CertificateException("Rejected by the explicit peer verifier");
                    });
        }
        final URI uri = httpsServer.uri(SessionProtocol.HTTPS);
        try (ClientFactory factory = ClientFactory.builder().tls(builder.build()).build()) {
            final WebClient client = WebClient.builder(uri).factory(factory).build();
            final AbstractThrowableAssert<?, ?> assertion =
                    assertThatThrownBy(() -> client.blocking().get("/"))
                            .hasCauseInstanceOf(SSLHandshakeException.class);
            if (mixedVerifiers) {
                assertion.hasRootCauseMessage("Rejected by the explicit peer verifier");
            }
        }
        builder.tlsCustomizer(sslBuilder -> sslBuilder.trustManager(serverKeyPair.certificateChain()));
        try (ClientFactory factory = ClientFactory.builder().tls(builder.build()).build()) {
            final WebClient client = WebClient.builder(uri).factory(factory).build();
            assertThat(client.blocking().get("/").status().isSuccess()).isTrue();
        }
    }

    @Test
    void validatesDeclaredTls12CiphersEvenWhenCustomizerDisablesTls12() {
        assumeThat(SslContextUtil.supportedTlsVersions(SslProvider.JDK)).contains(TlsVersion.TLS_1_3);
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .engineType(TlsEngineType.JDK)
                                                .tlsVersion(TlsVersion.TLS_1_2)
                                                .ciphers("TLS_AES_256_GCM_SHA384",
                                                         "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256")
                                                .tlsCustomizer(b -> b.protocols("TLSv1.3"))
                                                .build();
        assertThatThrownBy(() -> ReferenceCountUtil.release(spec.toSslContext()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");
    }

    @Test
    void skipsTls12CipherValidationWhenOnlyCustomizerEnablesTls12() {
        assumeThat(SslContextUtil.supportedTlsVersions(SslProvider.JDK)).contains(TlsVersion.TLS_1_3);
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .engineType(TlsEngineType.JDK)
                                                .tlsVersion(TlsVersion.TLS_1_3)
                                                .tlsCustomizer(builder -> {
                                                    builder.protocols("TLSv1.2");
                                                    builder.ciphers(ImmutableList.of(
                                                            "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"));
                                                })
                                                .build();
        final SslContext sslContext = spec.toSslContext();
        final SSLEngine engine = sslContext.newEngine(ByteBufAllocator.DEFAULT);
        try {
            assertThat(engine.getEnabledProtocols()).filteredOn(protocol -> !"SSLv2Hello".equals(protocol))
                                                    .containsExactly("TLSv1.2");
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(sslContext);
        }
    }

    @Test
    void validatesTls12CiphersWithDefaultAlpn() {
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .engineType(TlsEngineType.JDK)
                                                .tlsVersion(TlsVersion.TLS_1_2)
                                                .ciphers("TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384")
                                                .build();
        assertThat(spec.alpnProtocols()).isNull();
        assertThatThrownBy(spec::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");
        assertThatThrownBy(spec::toSslContext)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");

        final SslContext http1Context = spec.toBuilder().alpnProtocols(SessionProtocol.H1).build()
                                            .toSslContext();
        ReferenceCountUtil.release(http1Context);
    }

    @Test
    void validateRequiredHttp2Cipher() {
        assertThatCode(() -> {
            SslContextUtil.validateRequiredHttp2Cipher(
                    ImmutableSet.of("TLS_AES_256_GCM_SHA384"), false, ImmutableSet.of(TlsVersion.TLS_1_3));
        }).doesNotThrowAnyException();

        assertThatCode(() -> {
            SslContextUtil.validateRequiredHttp2Cipher(
                    ImmutableSet.of("TLS_AES_256_GCM_SHA384", "TLS_RSA_WITH_AES_128_CBC_SHA"), false,
                    ImmutableSet.of(TlsVersion.TLS_1_3));
            SslContextUtil.validateRequiredHttp2Cipher(
                    ImmutableSet.of("TLS_AES_256_GCM_SHA384", "TLS_RSA_WITH_AES_128_CBC_SHA"), false,
                    ImmutableSet.of(TlsVersion.TLS_1_3));
        }).doesNotThrowAnyException();

        assertThatThrownBy(() -> {
            SslContextUtil.validateRequiredHttp2Cipher(
                    ImmutableSet.of("TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"), false,
                    ImmutableSet.of(TlsVersion.TLS_1_2));
        }).isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("TLS without the TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256 cipher suite");

        assertThatCode(() -> {
            SslContextUtil.validateRequiredHttp2Cipher(
                    ImmutableSet.of("TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"), true,
                    ImmutableSet.of(TlsVersion.TLS_1_2));
        }).doesNotThrowAnyException();

        assertThatCode(() -> {
            SslContextUtil.validateRequiredHttp2Cipher(
                    ImmutableSet.of("TLS_AES_128_GCM_SHA256"), false,
                    ImmutableSet.of(TlsVersion.TLS_1_2, TlsVersion.TLS_1_3));
        }).doesNotThrowAnyException();
    }

    @Nullable
    private static String getBadCipher() {
        for (String cipher : BAD_HTTP2_CIPHERS) {
            try {
                final SslContext sslCtx = MinifiedBouncyCastleProvider.call(() -> {
                    final SslContextBuilder builder = SslContextBuilder.forClient();
                    final SslProvider provider = Flags.tlsEngineType().sslProvider();
                    builder.sslProvider(provider);
                    builder.protocols("TLSv1.2")
                           .ciphers(ImmutableList.of(cipher), SupportedCipherSuiteFilter.INSTANCE);

                    try {
                        return builder.build();
                    } catch (SSLException e) {
                        return Exceptions.throwUnsafely(e);
                    }
                });
                final boolean supported = sslCtx.cipherSuites().contains(cipher);
                ReferenceCountUtil.release(sslCtx);
                if (supported) {
                    return cipher;
                }
            } catch (Exception e) {
                continue;
            }
        }
        return null;
    }

    private static final class Tls12Provider extends Provider {
        Tls12Provider() {
            super("TestTLS12", 1.0, "A test provider that advertises TLS 1.2");
            putService(new Service(this, "SSLContext", "TLS", Tls12ContextSpi.class.getName(),
                                   ImmutableList.of(), ImmutableMap.of()) {
                @Override
                public Object newInstance(Object constructorParameter) throws NoSuchAlgorithmException {
                    return new Tls12ContextSpi();
                }
            });
        }
    }

    private static final class Tls12ContextSpi extends SSLContextSpi {
        private final SSLContext delegate;

        Tls12ContextSpi() throws NoSuchAlgorithmException {
            delegate = SSLContext.getInstance("TLS");
        }

        @Override
        protected void engineInit(KeyManager[] keyManagers, TrustManager[] trustManagers, SecureRandom random)
                throws KeyManagementException {
            delegate.init(keyManagers, trustManagers, random);
        }

        @Override
        protected SSLSocketFactory engineGetSocketFactory() {
            return delegate.getSocketFactory();
        }

        @Override
        protected SSLServerSocketFactory engineGetServerSocketFactory() {
            return delegate.getServerSocketFactory();
        }

        @Override
        protected SSLEngine engineCreateSSLEngine() {
            return delegate.createSSLEngine();
        }

        @Override
        protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return delegate.createSSLEngine(host, port);
        }

        @Override
        protected SSLSessionContext engineGetServerSessionContext() {
            return delegate.getServerSessionContext();
        }

        @Override
        protected SSLSessionContext engineGetClientSessionContext() {
            return delegate.getClientSessionContext();
        }

        @Override
        protected SSLParameters engineGetSupportedSSLParameters() {
            final SSLParameters parameters = delegate.getSupportedSSLParameters();
            parameters.setProtocols(new String[] { "TLSv1.2" });
            return parameters;
        }
    }
}
