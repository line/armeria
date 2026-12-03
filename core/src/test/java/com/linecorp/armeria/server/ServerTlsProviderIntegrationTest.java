/*
 * Copyright 2026 LY Corporation
 *
 * LY Corporation licenses this file to you under the Apache License,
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

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.nio.channels.ClosedChannelException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.linecorp.armeria.client.BlockingWebClient;
import com.linecorp.armeria.client.ClientFactory;
import com.linecorp.armeria.client.ClientTlsSpec;
import com.linecorp.armeria.client.UnprocessedRequestException;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.Flags;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.TlsKeyPair;
import com.linecorp.armeria.common.TlsProvider;
import com.linecorp.armeria.common.TlsVersion;
import com.linecorp.armeria.common.util.UnmodifiableFuture;
import com.linecorp.armeria.internal.common.util.CertificateUtil;
import com.linecorp.armeria.internal.testing.MockAddressResolverGroup;
import com.linecorp.armeria.testing.junit5.common.EventLoopExtension;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslProvider;

class ServerTlsProviderIntegrationTest {

    private static final TlsKeyPair defaultKeyPair = TlsKeyPair.ofSelfSigned("default");
    private static final TlsKeyPair apiKeyPair = TlsKeyPair.ofSelfSigned("api-vhost");
    private static final TlsKeyPair providerKeyPair = TlsKeyPair.ofSelfSigned("from-provider");

    private static final TlsKeyPair mtlsKeyPair = TlsKeyPair.ofSelfSigned("mtls.example.com");
    private static final TlsKeyPair clientKeyPair = TlsKeyPair.ofSelfSigned("client.example.com");

    private static final AtomicReference<ServerTlsProvider> providerRef = new AtomicReference<>();

    @RegisterExtension
    private static final EventLoopExtension eventLoop = new EventLoopExtension();

    // Single server with a delegating provider + static TLS fallback + vhost
    @RegisterExtension
    static final ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) throws Exception {
            final ServerTlsProvider delegating = ctx -> providerRef.get().serverTlsSpec(ctx);
            sb.https(0)
              .tlsProvider(delegating)
              .tls(ServerTlsSpec.builder().tlsKeyPair(defaultKeyPair).tlsVersion(TlsVersion.TLS_1_2).build())
              .service("/protocol", (ctx, req) ->
                      HttpResponse.of(requireNonNull(ctx.sslSession()).getProtocol()))
              .service("/", (ctx, req) -> {
                  final String cn = CertificateUtil.getHostname(ctx.sslSession());
                  return HttpResponse.of("default:" + cn);
              })
              .virtualHost("api.example.com")
              .tls(apiKeyPair)
              .service("/", (ctx, req) -> {
                  final String cn = CertificateUtil.getHostname(ctx.sslSession());
                  return HttpResponse.of("api:" + cn);
              });
            sb.virtualHost("mtls.example.com")
              .tls(ServerTlsSpec.builder().keyManagerFactory(keyManagerFactory(mtlsKeyPair))
                                .trustManagerFactory(trustManagerFactory(clientKeyPair))
                                .tlsCustomizer(builder -> builder.clientAuth(ClientAuth.NONE))
                                .clientAuth(ClientAuth.REQUIRE).tlsVersion(TlsVersion.TLS_1_2).build());
        }
    };

    private static KeyManagerFactory keyManagerFactory(TlsKeyPair keyPair) throws Exception {
        final KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        final char[] password = {};
        store.setKeyEntry("identity", keyPair.privateKey(), password,
                          keyPair.certificateChain().toArray(new X509Certificate[0]));
        final KeyManagerFactory factory =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(store, password);
        return factory;
    }

    private static TrustManagerFactory trustManagerFactory(TlsKeyPair trusted) throws Exception {
        final KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("peer", trusted.certificateChain().get(0));
        final TrustManagerFactory factory =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        return factory;
    }

    @BeforeEach
    void setUp() {
        // Reset to a working provider so server stays healthy between tests
        providerRef.set(ServerTlsProvider.of(ctx ->
                ServerTlsSpec.builder().tlsKeyPair(defaultKeyPair).build()));
    }

    @Test
    void providerUsesExplicitClientAuthOverConfigCustomizer() throws Exception {
        final AtomicBoolean customizerCalled = new AtomicBoolean();
        final ServerTlsConfigBuilder configBuilder = ServerTlsConfig.builder();
        final ServerTlsConfig config = configBuilder.clientAuth(ClientAuth.REQUIRE)
                                                    .trustManagerFactory(trustManagerFactory(defaultKeyPair))
                                                    .tlsVersion(TlsVersion.TLS_1_2)
                                                    .tlsCustomizer(builder -> {
                                                        customizerCalled.set(true);
                                                        builder.clientAuth(ClientAuth.NONE);
                                                    })
                                                    .build();

        final TlsProvider provider = TlsProvider.builder()
                                                .keyPair(defaultKeyPair)
                                                .trustedCertificates(clientKeyPair.certificateChain())
                                                .build();
        try (Server localServer = Server.builder()
                                        .https(0)
                                        .tlsProvider(provider, config)
                                        .service("/", (ctx, req) -> HttpResponse.of("ok"))
                                        .build();
             ClientFactory anonymous = ClientFactory.builder().tlsNoVerify().build();
             ClientFactory authenticated = ClientFactory.builder()
                                                        .tlsNoVerify()
                                                        .tls(clientKeyPair)
                                                        .build()) {
            localServer.start().join();
            final String uri = "https://127.0.0.1:" + localServer.activeLocalPort();
            final BlockingWebClient anonymousClient = WebClient.builder(uri)
                                                               .factory(anonymous)
                                                               .build()
                                                               .blocking();
            assertThatThrownBy(() -> anonymousClient.get("/"))
                    .isInstanceOf(UnprocessedRequestException.class);

            final BlockingWebClient authenticatedClient = WebClient.builder(uri)
                                                                   .factory(authenticated)
                                                                   .build()
                                                                   .blocking();
            assertThat(authenticatedClient.get("/").contentUtf8()).isEqualTo("ok");
            assertThat(customizerCalled).isTrue();
        }
    }

    @Test
    void syncProvider() {
        providerRef.set(ServerTlsProvider.of(ctx -> {
            return ServerTlsSpec.builder().tlsKeyPair(providerKeyPair).build();
        }));
        try (ClientFactory factory = ClientFactory.builder().tlsNoVerify().build()) {
            final BlockingWebClient client = WebClient.builder(server.uri(SessionProtocol.HTTPS))
                                                      .factory(factory)
                                                      .build()
                                                      .blocking();
            assertThat(client.get("/").contentUtf8()).isEqualTo("default:from-provider");
        }
    }

    @Test
    void asyncProvider() {
        providerRef.set(ctx -> {
            final CompletableFuture<ServerTlsSpec> future = new CompletableFuture<>();
            eventLoop.get().schedule(() -> {
                future.complete(ServerTlsSpec.builder()
                                             .tlsKeyPair(providerKeyPair)
                                             .build());
            }, 500, TimeUnit.MILLISECONDS);
            return future;
        });
        try (ClientFactory factory = ClientFactory.builder().tlsNoVerify().build()) {
            final BlockingWebClient client = WebClient.builder(server.uri(SessionProtocol.HTTPS))
                                                      .factory(factory)
                                                      .build()
                                                      .blocking();
            assertThat(client.get("/").contentUtf8()).isEqualTo("default:from-provider");
        }
    }

    @Test
    void providerReturnsNull_fallsBackToStaticTls() {
        providerRef.set(ctx -> UnmodifiableFuture.completedFuture(null));
        try (ClientFactory factory = ClientFactory.builder().tlsNoVerify().build()) {
            final BlockingWebClient client = WebClient.builder(server.uri(SessionProtocol.HTTPS))
                                                      .factory(factory)
                                                      .build()
                                                      .blocking();
            assertThat(client.get("/").contentUtf8()).isEqualTo("default:default");
        }
    }

    @Test
    void staticVirtualHostSpecRequiresTrustedClientCertificate() throws Exception {
        providerRef.set(ServerTlsProvider.of(ctx -> null));
        final ClientTlsSpec anonymous =
                ClientTlsSpec.builder().trustManagerFactory(trustManagerFactory(mtlsKeyPair))
                             .tlsVersion(TlsVersion.TLS_1_2).build();
        final ClientTlsSpec authenticated = anonymous.toBuilder()
                                                     .keyManagerFactory(keyManagerFactory(clientKeyPair))
                                                     .alpnProtocols(SessionProtocol.H2).build();
        try (ClientFactory factory = ClientFactory.builder().addressResolverGroupFactory(
                unused -> MockAddressResolverGroup.localhost())
                .tls(authenticated).build()) {
            final BlockingWebClient client = WebClient.builder("h2://mtls.example.com:" + server.httpsPort())
                                                      .factory(factory).build().blocking();
            assertThat(client.get("/protocol").contentUtf8()).isEqualTo("TLSv1.2");
            final BlockingWebClient http1Client =
                    WebClient.builder("h1://mtls.example.com:" + server.httpsPort())
                             .factory(factory).build().blocking();
            assertThat(http1Client.get("/protocol").contentUtf8()).isEqualTo("TLSv1.2");
            assertThatThrownBy(() -> client.prepare().clientTlsSpec(anonymous).get("/").execute())
                    .isInstanceOf(UnprocessedRequestException.class);
        }
    }

    @Test
    void staticTlsVersionsApplyOnlyToFallbackConnections() {
        assumeThat(SslProvider.isTlsv13Supported(Flags.tlsEngineType().sslProvider())).isTrue();
        final ServerTlsSpec spec = ServerTlsSpec.builder().tlsKeyPair(providerKeyPair)
                                                .tlsVersion(TlsVersion.TLS_1_3).build();
        providerRef.set(ServerTlsProvider.of(ctx -> "dynamic.example.com".equals(ctx.sniHostname()) ?
                                                    spec : null));
        try (ClientFactory factory = ClientFactory.builder().tlsNoVerify().addressResolverGroupFactory(
                unused -> MockAddressResolverGroup.localhost()).build()) {
            final BlockingWebClient client = WebClient.builder().factory(factory).build().blocking();
            assertThat(client.get("h2://dynamic.example.com:" + server.httpsPort() + "/protocol").contentUtf8())
                    .isEqualTo("TLSv1.3");
            assertThat(client.get("h2://static.example.com:" + server.httpsPort() + "/protocol").contentUtf8())
                    .isEqualTo("TLSv1.2");
        }
    }

    @Test
    void providerTakesPriorityOverStaticTls() {
        providerRef.set(ServerTlsProvider.of(ctx ->
                ServerTlsSpec.builder().tlsKeyPair(providerKeyPair).build()));
        try (ClientFactory factory = ClientFactory.builder().tlsNoVerify().build()) {
            final BlockingWebClient client = WebClient.builder(server.uri(SessionProtocol.HTTPS))
                                                      .factory(factory)
                                                      .build()
                                                      .blocking();
            // Provider cert ("from-provider") should be used, not static ("default")
            assertThat(client.get("/").contentUtf8()).isEqualTo("default:from-provider");
        }
    }

    @Test
    void selectiveFallback_providerHandlesHostname() {
        providerRef.set(ctx -> {
            if ("api.example.com".equals(ctx.sniHostname())) {
                return UnmodifiableFuture.completedFuture(
                        ServerTlsSpec.builder().tlsKeyPair(providerKeyPair).build());
            }
            return UnmodifiableFuture.completedFuture(null);
        });
        try (ClientFactory factory = ClientFactory.builder()
                                                  .tlsNoVerify()
                                                  .addressResolverGroupFactory(
                                                          unused -> MockAddressResolverGroup.localhost())
                                                  .build()) {
            assertThat(WebClient.builder("https://api.example.com:" + server.httpsPort())
                                .factory(factory)
                                .build()
                                .blocking()
                                .get("/")
                                .contentUtf8()).isEqualTo("api:from-provider");
        }
    }

    @Test
    void selectiveFallback_providerReturnsNull_usesVhostTls() {
        // Provider returns null for all hostnames → falls back to per-vhost static TLS
        providerRef.set(ctx -> UnmodifiableFuture.completedFuture(null));
        try (ClientFactory factory = ClientFactory.builder()
                                                  .tlsNoVerify()
                                                  .addressResolverGroupFactory(
                                                          unused -> MockAddressResolverGroup.localhost())
                                                  .build()) {
            // api.example.com → provider returns null → falls back to api vhost's own TLS cert
            assertThat(WebClient.builder("https://api.example.com:" + server.httpsPort())
                                .factory(factory)
                                .build()
                                .blocking()
                                .get("/")
                                .contentUtf8()).isEqualTo("api:api-vhost");

            // unknown hostname → provider returns null → falls back to default vhost TLS
            assertThat(WebClient.builder("https://unknown.example.com:" + server.httpsPort())
                                .factory(factory)
                                .build()
                                .blocking()
                                .get("/")
                                .contentUtf8()).isEqualTo("default:default");
        }
    }

    @Test
    void providerThrows_connectionFails() {
        providerRef.set(ServerTlsProvider.of(ctx -> {
            throw new RuntimeException("provider failed");
        }));
        try (ClientFactory factory = ClientFactory.builder().tlsNoVerify().build()) {
            final BlockingWebClient client = WebClient.builder(server.uri(SessionProtocol.HTTPS))
                                                      .factory(factory)
                                                      .build()
                                                      .blocking();
            assertThatThrownBy(() -> client.get("/"))
                    .isInstanceOf(UnprocessedRequestException.class)
                    .hasCauseInstanceOf(ClosedChannelException.class);
        }
    }

    @Test
    void providerCompletesExceptionally_connectionFails() {
        providerRef.set(ctx -> {
            return UnmodifiableFuture.exceptionallyCompletedFuture(new RuntimeException("async failure"));
        });
        try (ClientFactory factory = ClientFactory.builder().tlsNoVerify().build()) {
            final BlockingWebClient client = WebClient.builder(server.uri(SessionProtocol.HTTPS))
                                                      .factory(factory)
                                                      .build()
                                                      .blocking();
            assertThatThrownBy(() -> client.get("/"))
                    .isInstanceOf(UnprocessedRequestException.class)
                    .hasCauseInstanceOf(ClosedChannelException.class);
        }
    }

    @Test
    void providerReturnsNullFuture_connectionFails() {
        providerRef.set(ctx -> null);
        try (ClientFactory factory = ClientFactory.builder().tlsNoVerify().build()) {
            final BlockingWebClient client = WebClient.builder(server.uri(SessionProtocol.HTTPS))
                                                      .factory(factory)
                                                      .build()
                                                      .blocking();
            assertThatThrownBy(() -> client.get("/"))
                    .isInstanceOf(UnprocessedRequestException.class)
                    .hasCauseInstanceOf(ClosedChannelException.class);
        }
    }
}
