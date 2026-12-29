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

package com.linecorp.armeria.xds.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;

import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;
import com.google.common.io.BaseEncoding;
import com.google.protobuf.Any;

import com.linecorp.armeria.client.BlockingWebClient;
import com.linecorp.armeria.client.ClientFactory;
import com.linecorp.armeria.client.ClientRequestContextCaptor;
import com.linecorp.armeria.client.Clients;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.client.thrift.ThriftClients;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.server.thrift.THttpService;
import com.linecorp.armeria.testing.junit5.server.SelfSignedCertificateExtension;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;
import com.linecorp.armeria.xds.ClusterRoot;
import com.linecorp.armeria.xds.ClusterSnapshot;
import com.linecorp.armeria.xds.XdsBootstrap;
import com.linecorp.armeria.xds.client.endpoint.XdsHttpPreprocessor;
import com.linecorp.armeria.xds.client.endpoint.XdsRpcPreprocessor;

import io.envoyproxy.envoy.config.bootstrap.v3.Bootstrap;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.CertificateValidationContext.SystemRootCerts;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.SubjectAltNameMatcher;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.SubjectAltNameMatcher.SanType;
import io.envoyproxy.envoy.extensions.transport_sockets.tls.v3.UpstreamTlsContext;
import io.envoyproxy.envoy.type.matcher.v3.StringMatcher;
import testing.xds.EchoService;

class UpstreamSniTest {

    private static final String TLS_OPTIONS = "sni: fixed.example.com\nauto_host_sni: true\n";

    @RegisterExtension
    @Order(0)
    static final XdsCertificateExtension cert =
            new XdsCertificateExtension(new SelfSignedCertificateExtension(
                    "localhost", new SecureRandom(), 2048,
                    Instant.now().minus(1, ChronoUnit.DAYS), Instant.now().plus(365, ChronoUnit.DAYS),
                    ImmutableList.of("*.example.com")));

    @RegisterExtension
    @Order(1)
    static final ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.tls(cert.tlsKeyPair());
            sb.service("/", (ctx, req) -> HttpResponse.of(sniAndConnection(ctx)));
            sb.service("/thrift", THttpService.of((EchoService.Iface) () ->
                    sniAndConnection(ServiceRequestContext.current())));
        }
    };

    static Stream<Arguments> sniSelection() {
        return Stream.of("http_protocol_options", "http2_protocol_options").flatMap(protocol -> Stream.of(
                arguments(protocol, "sni: fixed.example.com\n", "", false,
                          "route.example.com", "fixed.example.com"),
                arguments(protocol, "sni: fixed.example.com.\n", "", false,
                          "route.example.com", "fixed.example.com"),
                arguments(protocol, "sni: ' fixed.example.com. '\n", "", false,
                          "route.example.com", "fixed.example.com"),
                arguments(protocol, TLS_OPTIONS, "endpoint.example.com", false,
                          "route.example.com", "endpoint.example.com"),
                arguments(protocol, TLS_OPTIONS, "endpoint.example.com.", false,
                          "route.example.com", "endpoint.example.com"),
                arguments(protocol, TLS_OPTIONS, "", false, "route.example.com", "fixed.example.com"),
                arguments(protocol, "", "", true, "route.example.com", "route.example.com"),
                arguments(protocol, TLS_OPTIONS, "endpoint.example.com", true,
                          "route.example.com", "route.example.com"),
                arguments(protocol, TLS_OPTIONS, "endpoint.example.com", true,
                          "route.example.com:8443", "route.example.com"),
                arguments(protocol, TLS_OPTIONS, "endpoint.example.com", true, "", "original.example.com"),
                arguments(protocol, TLS_OPTIONS, "endpoint.example.com", true,
                          "127.0.0.1:8443", "endpoint.example.com"),
                arguments(protocol, TLS_OPTIONS, "", true, "[::1]:8443", "fixed.example.com"),
                arguments(protocol, TLS_OPTIONS, "", true, "127.0.0.1.:8443", "fixed.example.com"),
                arguments(protocol, TLS_OPTIONS, "endpoint.example.com", true,
                          "route.example.com.:8443", "route.example.com"),
                arguments(protocol, "sni: fixed.example.com\n", "endpoint.example.com", false,
                          "route.example.com", "fixed.example.com"),
                arguments(protocol, "", "endpoint.example.com", false,
                          "route.example.com", "endpoint.example.com")
        ));
    }

    @ParameterizedTest
    @MethodSource
    void sniSelection(String protocol, String tlsOptions, String endpointHostname, boolean autoSni,
                      String rewrittenAuthority, String expectedSni) {
        final Bootstrap bootstrap = bootstrap(protocol, tlsOptions, endpointHostname, autoSni,
                                              rewrittenAuthority);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             XdsHttpPreprocessor preprocessor = XdsHttpPreprocessor.ofListener("listener", xdsBootstrap);
             ClientRequestContextCaptor captor = Clients.newContextCaptor()) {
            final BlockingWebClient client = WebClient.of(preprocessor).blocking();
            assertThat(request(client)).startsWith(expectedSni + '|');
            assertThat(captor.get().sniHostname()).isEqualTo(expectedSni);
        }
    }

    @Test
    void thriftUsesRewrittenAuthorityForSni() throws Exception {
        final Bootstrap bootstrap = bootstrap("http_protocol_options", TLS_OPTIONS, "", true);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             XdsRpcPreprocessor preprocessor = XdsRpcPreprocessor.ofListener("listener", xdsBootstrap)) {
            final EchoService.Iface client = ThriftClients.builder(preprocessor)
                                                         .path("/thrift")
                                                         .build(EchoService.Iface.class);
            assertThat(client.echoAuth()).startsWith("route.example.com|");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "http_protocol_options", "http2_protocol_options" })
    void clusterOnlyRequestsUseAutoSni(String protocol) throws Exception {
        final Bootstrap bootstrap = bootstrap(protocol, TLS_OPTIONS, "endpoint.example.com", true);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             ClusterRoot root = xdsBootstrap.clusterRoot("cluster");
             ClientRequestContextCaptor captor = Clients.newContextCaptor()) {
            final CompletableFuture<ClusterSnapshot> cluster = new CompletableFuture<>();
            root.addSnapshotWatcher((snapshot, error) -> {
                if (snapshot != null) {
                    cluster.complete(snapshot);
                } else if (error != null) {
                    cluster.completeExceptionally(error);
                }
            });
            // GrpcServicesPreprocessor uses this path without a route or ROUTE_CLUSTER attribute.
            final BlockingWebClient client =
                    WebClient.of(cluster.get(10, TimeUnit.SECONDS).preprocessor()).blocking();
            assertThat(request(client)).startsWith("original.example.com|");
            assertThat(captor.get().sniHostname()).isEqualTo("original.example.com");
        }
    }

    @Test
    void autoHostSniUsesDnsClusterHostname() {
        final Bootstrap.Builder bootstrap = bootstrap("http_protocol_options", TLS_OPTIONS, "", false)
                .toBuilder();
        final Cluster.Builder cluster = bootstrap.getStaticResourcesBuilder().getClustersBuilder(0);
        cluster.setType(Cluster.DiscoveryType.STRICT_DNS);
        cluster.getLoadAssignmentBuilder().getEndpointsBuilder(0).getLbEndpointsBuilder(0)
               .getEndpointBuilder().getAddressBuilder().getSocketAddressBuilder().setAddress("localhost");
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap.build());
             XdsHttpPreprocessor preprocessor = XdsHttpPreprocessor.ofListener("listener", xdsBootstrap);
             ClientRequestContextCaptor captor = Clients.newContextCaptor()) {
            final BlockingWebClient client = WebClient.of(preprocessor).blocking();
            // Netty omits the SNI extension for single-label names, but the DNS hostname must still
            // take precedence over the fixed SNI and be used for certificate hostname verification.
            assertThat(request(client)).startsWith("|");
            assertThat(captor.get().sniHostname()).isEqualTo("localhost");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void authorityFromClientOptions(boolean additionalHeader) {
        final Bootstrap bootstrap = bootstrap("http_protocol_options", TLS_OPTIONS, "", true, "");
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             XdsHttpPreprocessor preprocessor = XdsHttpPreprocessor.ofListener("listener", xdsBootstrap)) {
            final BlockingWebClient client = WebClient.builder(preprocessor)
                    .addHeader(HttpHeaderNames.AUTHORITY, "default.example.com")
                    .decorator((delegate, ctx, req) -> {
                        if (additionalHeader) {
                            ctx.setAdditionalRequestHeader(HttpHeaderNames.AUTHORITY, "additional.example.com");
                        }
                        return delegate.execute(ctx, req);
                    }).build().blocking();
            assertThat(client.get("/").contentUtf8()).startsWith(
                    (additionalHeader ? "additional.example.com" : "default.example.com") + '|');
        }
    }

    @Test
    void certificateIsValidatedAgainstSelectedSni() {
        final Bootstrap bootstrap = bootstrap("http_protocol_options", TLS_OPTIONS, "", true,
                                              "untrusted.example.net");
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             XdsHttpPreprocessor preprocessor = XdsHttpPreprocessor.ofListener("listener", xdsBootstrap)) {
            final BlockingWebClient client = WebClient.of(preprocessor).blocking();
            assertThatThrownBy(() -> request(client))
                    .hasStackTraceContaining("SSLHandshakeException")
                    .hasStackTraceContaining("untrusted.example.net");
        }
    }

    @ParameterizedTest
    @CsvSource({ "true, true", "true, false", "false, true", "false, false" })
    void autoSniSanValidationReplacesConfiguredMatchers(boolean autoSniSanValidation, boolean typed)
            throws Exception {
        final Bootstrap bootstrap = configureTls(
                bootstrap("http_protocol_options", TLS_OPTIONS, "", true), tls -> {
                    tls.setAutoSniSanValidation(autoSniSanValidation);
                    final StringMatcher matcher = StringMatcher.newBuilder()
                                                               .setExact("legacy.example.net").build();
                    if (typed) {
                        tls.getCommonTlsContextBuilder().getValidationContextBuilder()
                           .addMatchTypedSubjectAltNames(SubjectAltNameMatcher.newBuilder()
                                                                             .setSanType(SanType.DNS)
                                                                             .setMatcher(matcher));
                    } else {
                        tls.getCommonTlsContextBuilder().getValidationContextBuilder()
                           .addMatchSubjectAltNames(matcher);
                    }
                });
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             XdsHttpPreprocessor preprocessor = XdsHttpPreprocessor.ofListener("listener", xdsBootstrap)) {
            final BlockingWebClient client = WebClient.of(preprocessor).blocking();
            if (autoSniSanValidation) {
                assertThat(request(client)).startsWith("route.example.com|");
            } else {
                assertThatThrownBy(() -> request(client))
                        .hasStackTraceContaining("Subject alternative name verification failed");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void configuredSanMatchDoesNotOverrideSniValidation(boolean autoSniSanValidation) throws Exception {
        final Bootstrap bootstrap = configureTls(
                bootstrap("http_protocol_options", TLS_OPTIONS, "", true, "untrusted.example.net"), tls -> {
                    tls.setAutoSniSanValidation(autoSniSanValidation);
                    final SubjectAltNameMatcher matcher = SubjectAltNameMatcher.newBuilder()
                            .setSanType(SanType.DNS)
                            .setMatcher(StringMatcher.newBuilder().setExact("localhost"))
                            .build();
                    tls.getCommonTlsContextBuilder().getValidationContextBuilder()
                       .addMatchTypedSubjectAltNames(matcher);
                });
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             XdsHttpPreprocessor preprocessor = XdsHttpPreprocessor.ofListener("listener", xdsBootstrap)) {
            final BlockingWebClient client = WebClient.of(preprocessor).blocking();
            if (autoSniSanValidation) {
                assertThatThrownBy(() -> request(client))
                        .hasStackTraceContaining("SSLHandshakeException")
                        .hasStackTraceContaining("untrusted.example.net");
            } else {
                assertThat(request(client)).startsWith("untrusted.example.net|");
            }
        }
    }

    @ParameterizedTest
    @CsvSource({ "true, true", "true, false", "false, true", "false, false" })
    void autoSniSanValidationPreservesCertificatePins(boolean spki, boolean matching) throws Exception {
        final byte[] encoded = spki ? cert.certificate().getPublicKey().getEncoded()
                                    : cert.certificate().getEncoded();
        final byte[] digest = MessageDigest.getInstance("SHA-256").digest(encoded);
        if (!matching) {
            digest[0] ^= 1;
        }
        final Bootstrap bootstrap = configureTls(
                bootstrap("http_protocol_options", TLS_OPTIONS, "", true), tls -> {
                    if (spki) {
                        tls.getCommonTlsContextBuilder().getValidationContextBuilder()
                           .addVerifyCertificateSpki(Base64.getEncoder().encodeToString(digest));
                    } else {
                        tls.getCommonTlsContextBuilder().getValidationContextBuilder()
                           .addVerifyCertificateHash(BaseEncoding.base16().encode(digest));
                    }
                });
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             XdsHttpPreprocessor preprocessor = XdsHttpPreprocessor.ofListener("listener", xdsBootstrap)) {
            final BlockingWebClient client = WebClient.of(preprocessor).blocking();
            if (matching) {
                assertThat(request(client)).startsWith("route.example.com|");
            } else {
                assertThatThrownBy(() -> request(client))
                        .hasStackTraceContaining("Certificate pin check failed");
            }
        }
    }

    @Test
    void autoSniSanValidationPreservesCaVerification() throws Exception {
        final Bootstrap bootstrap = configureTls(
                bootstrap("http_protocol_options", TLS_OPTIONS, "", true), tls ->
                        tls.getCommonTlsContextBuilder().getValidationContextBuilder()
                           .clearTrustedCa().setSystemRootCerts(SystemRootCerts.getDefaultInstance()));
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             XdsHttpPreprocessor preprocessor = XdsHttpPreprocessor.ofListener("listener", xdsBootstrap)) {
            final BlockingWebClient client = WebClient.of(preprocessor).blocking();
            assertThatThrownBy(() -> request(client)).hasStackTraceContaining("SSLHandshakeException");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "http_protocol_options", "http2_protocol_options" })
    void connectionsArePooledBySni(String protocol) {
        final Bootstrap bootstrap = bootstrap(protocol, TLS_OPTIONS, "", true, "");
        try (ClientFactory factory = ClientFactory.builder().workerGroup(1).build();
             XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             XdsHttpPreprocessor preprocessor = XdsHttpPreprocessor.ofListener("listener", xdsBootstrap)) {
            final BlockingWebClient client = WebClient.builder(preprocessor)
                                                     .factory(factory).build().blocking();
            final String first = request(client, "first.example.com");
            final String second = request(client, "second.example.com");
            assertThat(first).startsWith("first.example.com|");
            assertThat(second).startsWith("second.example.com|");
            assertThat(first.substring(first.indexOf('|'))).isNotEqualTo(second.substring(second.indexOf('|')));
            assertThat(request(client, "first.example.com")).isEqualTo(first);
        }
    }

    private static String request(BlockingWebClient client) {
        return request(client, "original.example.com");
    }

    private static String request(BlockingWebClient client, String authority) {
        final RequestHeaders headers = RequestHeaders.builder(HttpMethod.GET, "/").authority(authority).build();
        return client.execute(HttpRequest.of(headers)).contentUtf8();
    }

    private static Bootstrap configureTls(Bootstrap bootstrap,
                                          Consumer<UpstreamTlsContext.Builder> configurator)
            throws Exception {
        final Bootstrap.Builder builder = bootstrap.toBuilder();
        final Cluster.Builder cluster = builder.getStaticResourcesBuilder().getClustersBuilder(0);
        final UpstreamTlsContext.Builder tls = cluster.getTransportSocket().getTypedConfig()
                                                     .unpack(UpstreamTlsContext.class).toBuilder();
        configurator.accept(tls);
        cluster.getTransportSocketBuilder().setTypedConfig(Any.pack(tls.build()));
        return builder.build();
    }

    private static String sniAndConnection(ServiceRequestContext ctx) {
        final ExtendedSSLSession session = (ExtendedSSLSession) ctx.sslSession();
        assertThat(session).isNotNull();
        final String sni = session.getRequestedServerNames().stream()
                                  .filter(SNIHostName.class::isInstance)
                                  .map(SNIHostName.class::cast)
                                  .map(SNIHostName::getAsciiName)
                                  .findFirst().orElse("");
        return sni + '|' + ctx.remoteAddress();
    }

    private static Bootstrap bootstrap(String protocol, String tlsOptions,
                                       String endpointHostname, boolean autoSni) {
        return bootstrap(protocol, tlsOptions, endpointHostname, autoSni, "route.example.com");
    }

    private static Bootstrap bootstrap(String protocol, String tlsOptions,
                                       String endpointHostname, boolean autoSni, String rewrittenAuthority) {
        // language=YAML
        final String yaml = """
                static_resources:
                  listeners:
                  - name: listener
                    api_listener:
                      api_listener:
                        "@type": type.googleapis.com/envoy.extensions.filters.network.\
                http_connection_manager.v3.HttpConnectionManager
                        stat_prefix: http
                        route_config:
                          name: route
                          virtual_hosts:
                          - name: service
                            domains: ["*"]
                            routes:
                            - match: {prefix: /}
                              route:
                                cluster: cluster
                                host_rewrite_literal: "%s"
                        http_filters:
                        - name: envoy.filters.http.router
                          typed_config:
                            "@type": type.googleapis.com/envoy.extensions.filters.http.router.v3.Router
                  clusters:
                  - name: cluster
                    type: STATIC
                    load_assignment:
                      cluster_name: cluster
                      endpoints:
                      - lb_endpoints:
                        - endpoint:
                            hostname: "%s"
                            address:
                              socket_address:
                                address: 127.0.0.1
                                port_value: %d
                    typed_extension_protocol_options:
                      envoy.extensions.upstreams.http.v3.HttpProtocolOptions:
                        "@type": type.googleapis.com/envoy.extensions.upstreams.http.v3.HttpProtocolOptions
                        explicit_http_config: {%s: {}}
                        upstream_http_protocol_options:
                          auto_sni: %s
                    transport_socket:
                      name: envoy.transport_sockets.tls
                      typed_config:
                        "@type": type.googleapis.com/envoy.extensions.transport_sockets.\
                tls.v3.UpstreamTlsContext
                %s\
                        auto_sni_san_validation: true
                        common_tls_context:
                          validation_context:
                            trusted_ca:
                              filename: '%s'
                """.formatted(rewrittenAuthority, endpointHostname, server.httpsPort(), protocol, autoSni,
                              tlsOptions.indent(8), cert.certificateFile().getAbsolutePath());
        return XdsResourceReader.fromYaml(yaml, Bootstrap.class);
    }
}
