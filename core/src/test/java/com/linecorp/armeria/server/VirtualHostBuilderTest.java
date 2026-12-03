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

package com.linecorp.armeria.server;

import static com.linecorp.armeria.common.HttpStatus.OK;
import static com.linecorp.armeria.internal.server.annotation.AnnotatedBeanFactoryRegistryTest.noopDependencyInjector;
import static com.linecorp.armeria.server.RoutingContextTest.virtualHost;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableSet;

import com.linecorp.armeria.common.Flags;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.RequestTarget;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.SuccessFunction;
import com.linecorp.armeria.common.TlsKeyPair;
import com.linecorp.armeria.common.TlsVersion;
import com.linecorp.armeria.common.util.TlsEngineType;
import com.linecorp.armeria.internal.common.SslContextFactory;

import io.netty.handler.ssl.JdkSslContext;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.OpenSslContext;
import io.netty.handler.ssl.SslContextBuilder;

class VirtualHostBuilderTest {

    private static final VirtualHostBuilder template = Server.builder().virtualHostTemplate;
    private static final SslContextFactory sslContextFactory = new SslContextFactory(Flags.meterRegistry());

    @ParameterizedTest
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void customizerUsesExplicitEngineWhenPresent(boolean withVirtualHost, boolean explicitEngine) {
        final TlsEngineType defaultEngine = Flags.tlsEngineType();
        final TlsEngineType customizerEngine = defaultEngine == TlsEngineType.JDK ? TlsEngineType.OPENSSL
                                                                                : TlsEngineType.JDK;
        if (!explicitEngine && customizerEngine == TlsEngineType.OPENSSL) {
            assumeThat(OpenSsl.isAvailable()).isTrue();
        }

        final Consumer<SslContextBuilder> customizer = b -> b.sslProvider(customizerEngine.sslProvider());
        final String hostname = "tls.example";
        final ServerBuilder serverBuilder = Server.builder()
                                                  .https(0)
                                                  .tlsSelfSigned()
                                                  .service("/", (ctx, req) -> HttpResponse.of(OK));
        if (withVirtualHost) {
            final VirtualHostBuilder virtualHostBuilder = serverBuilder.virtualHost(hostname)
                                                                      .tlsSelfSigned()
                                                                      .tlsCustomizer(customizer);
            if (explicitEngine) {
                virtualHostBuilder.tlsEngineType(defaultEngine);
            }
        } else {
            serverBuilder.tlsCustomizer(customizer);
            if (explicitEngine) {
                serverBuilder.tlsEngineType(defaultEngine);
            }
        }

        try (Server server = serverBuilder.build()) {
            final VirtualHost vhost = withVirtualHost ? server.config().findVirtualHost(hostname, 443)
                                                       : server.config().defaultVirtualHost();
            final ServerTlsSpec spec = requireNonNull(vhost.serverTlsSpec());
            assertThat(spec.engineType()).isEqualTo(explicitEngine ? defaultEngine : null);
            final TlsEngineType expectedEngine = explicitEngine ? defaultEngine : customizerEngine;
            final Class<?> expectedContext =
                    expectedEngine == TlsEngineType.JDK ? JdkSslContext.class : OpenSslContext.class;
            assertThat(vhost.sslContext()).isInstanceOf(expectedContext);
        }
    }

    @Test
    void serverTlsSpecToBuilderPreservesHostname() {
        final ServerTlsSpec spec = ServerTlsSpec.builder()
                                                .tlsKeyPair(TlsKeyPair.ofSelfSigned("example.com"))
                                                .hostnamePattern("example.com")
                                                .build();
        spec.validate();
        assertThat(spec.clientAuth()).isNull();
        assertThat(spec.toBuilder().build()).isEqualTo(spec);
    }

    @Test
    void tlsSpecAndCustomizerAreMutuallyExclusive() {
        final ServerTlsSpec spec = ServerTlsSpec.builder().tlsKeyPair(TlsKeyPair.ofSelfSigned()).build();
        assertThatThrownBy(() -> Server.builder().tls(spec).tlsCustomizer(b -> {}))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tlsCustomizer");
        assertThatThrownBy(() -> Server.builder().virtualHost("example.com").tlsCustomizer(b -> {}).tls(spec))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tlsCustomizer");
    }

    @Test
    void staticTlsSpecIsValidatedWhenBuildingServer() {
        final ServerTlsSpec spec = ServerTlsSpec.builder()
                                                .tlsKeyPair(TlsKeyPair.ofSelfSigned("localhost"))
                                                .tlsVersion(TlsVersion.TLS_1_2)
                                                .ciphers("TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384")
                                                .build();
        assertThat(spec.alpnProtocols()).isNull();
        assertThatThrownBy(spec::validate).isInstanceOf(IllegalStateException.class)
                                         .hasMessageContaining("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");
        final ServerBuilder server = Server.builder().tls(spec).service("/", (ctx, req) -> HttpResponse.of(OK));
        assertThatThrownBy(server::build).isInstanceOf(IllegalStateException.class)
                                         .hasMessageContaining("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");
    }

    @Test
    void defaultVirtualHost() {
        final ServerBuilder sb = Server.builder();
        final Server server = sb.defaultVirtualHost()
                                .service("/test", (ctx, req) -> HttpResponse.of(OK))
                                .and().build();

        final VirtualHost virtualHost = server.config().defaultVirtualHost();
        assertThat(virtualHost.hostnamePattern()).isEqualTo("*");
        assertThat(virtualHost.defaultHostname()).isNotEqualTo("*");
    }

    @Test
    void withDefaultVirtualHost() {
        final ServerBuilder sb = Server.builder();

        final Server server = sb.withDefaultVirtualHost(builder -> {
            builder.defaultHostname("foo")
                   .service("/test", (ctx, req) -> HttpResponse.of(OK));
        }).build();

        final VirtualHost virtualHost = server.config().defaultVirtualHost();
        assertThat(virtualHost.hostnamePattern()).isEqualTo("*");
        assertThat(virtualHost.defaultHostname()).isEqualTo("foo");
    }

    @Test
    void defaultVirtualHostSetDefaultHostname() {
        final ServerBuilder sb = Server.builder();
        sb.defaultHostname("foo");
        final Server server = sb.defaultVirtualHost()
                                .service("/test", (ctx, req) -> HttpResponse.of(OK))
                                .and().build();

        final VirtualHost virtualHost = server.config().defaultVirtualHost();
        assertThat(virtualHost.hostnamePattern()).isEqualTo("*");
        assertThat(virtualHost.defaultHostname()).isEqualTo("foo");
    }

    @Test
    void tlsSelfSignedWithLongDefaultHostname() {
        // The hostname of some machines exceeds the 64-character common name limit of RFC 5280.
        final String hostname = "very-long-hostname-" + Strings.repeat("a", 42) + ".local";
        final Server server = Server.builder()
                                    .defaultHostname(hostname)
                                    .tlsSelfSigned()
                                    .service("/test", (ctx, req) -> HttpResponse.of(OK))
                                    .build();

        assertThat(server.config().defaultVirtualHost().defaultHostname()).isEqualTo(hostname);
    }

    @Test
    void defaultVirtualHostWithImplicitStyle() {
        final ServerBuilder sb = Server.builder();
        final Server server = sb.service("/test", (ctx, req) -> HttpResponse.of(OK)).build();

        final VirtualHost virtualHost = server.config().defaultVirtualHost();
        assertThat(virtualHost.hostnamePattern()).isEqualTo("*");
    }

    @Test
    void virtualHostWithHostnamePattern() {
        final ServerBuilder sb = Server.builder();
        final Server server = sb.virtualHost("*.foo.com")
                                .service("/test", (ctx, req) -> HttpResponse.of(OK))
                                .and()
                                .build();

        final List<VirtualHost> virtualHosts = server.config().virtualHosts();
        assertThat(virtualHosts.size()).isEqualTo(2);

        final VirtualHost virtualHost = virtualHosts.get(0);
        assertThat(virtualHost.hostnamePattern()).isEqualTo("*.foo.com");
        assertThat(virtualHost.defaultHostname()).isEqualTo("foo.com");

        final VirtualHost defaultVirtualHost = virtualHosts.get(1);
        assertThat(defaultVirtualHost).isEqualTo(server.config().defaultVirtualHost());
    }

    @ParameterizedTest
    @CsvSource({ "foo, foo", "bar, *.bar", "a.baz, *.baz" })
    void virtualHostWithDefaultHostnameAndHostnamePattern(String defaultHostname, String hostnamePattern) {
        final ServerBuilder sb = Server.builder();
        final Server server = sb.virtualHost(defaultHostname, hostnamePattern)
                                .service("/test", (ctx, req) -> HttpResponse.of(OK))
                                .and()
                                .build();

        final List<VirtualHost> virtualHosts = server.config().virtualHosts();
        assertThat(virtualHosts.size()).isEqualTo(2);

        final VirtualHost virtualHost = virtualHosts.get(0);
        assertThat(virtualHost.hostnamePattern()).isEqualTo(hostnamePattern);
        assertThat(virtualHost.defaultHostname()).isEqualTo(defaultHostname);

        final VirtualHost defaultVirtualHost = virtualHosts.get(1);
        assertThat(defaultVirtualHost).isEqualTo(server.config().defaultVirtualHost());
    }

    @Test
    void withVirtualHost() {
        final ServerBuilder sb = Server.builder();
        final Server server = sb.withVirtualHost("*.foo", builder -> {
            builder.defaultHostname("foo")
                   .service("/test", (ctx, req) -> HttpResponse.of(OK));
        }).build();

        final List<VirtualHost> virtualHosts = server.config().virtualHosts();
        assertThat(virtualHosts.size()).isEqualTo(2);

        final VirtualHost virtualHost = virtualHosts.get(0);
        assertThat(virtualHost.hostnamePattern()).isEqualTo("*.foo");
        assertThat(virtualHost.defaultHostname()).isEqualTo("foo");
    }

    @Test
    void defaultVirtualHostMixedStyle() {
        final ServerBuilder sb = Server.builder();
        sb.service("/test", (ctx, req) -> HttpResponse.of(OK))
          .defaultVirtualHost().service("/test2", (ctx, req) -> HttpResponse.of(OK));

        final Server server = sb.build();

        final List<ServiceConfig> serviceConfigs = server.config().defaultVirtualHost().serviceConfigs();
        assertThat(serviceConfigs.size()).isEqualTo(2);
    }

    @Test
    void virtualHostWithoutPattern() {
        final VirtualHost h =
                Server.builder()
                      .virtualHost("foo.com")
                      .defaultHostname("foo.com")
                      .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                             sslContextFactory);
        assertThat(h.hostnamePattern()).isEqualTo("foo.com");
        assertThat(h.defaultHostname()).isEqualTo("foo.com");
    }

    @Test
    void virtualHostWithPattern() {
        final VirtualHost h =
                Server.builder().virtualHost("*.foo.com")
                      .defaultHostname("bar.foo.com")
                      .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                             sslContextFactory);
        assertThat(h.hostnamePattern()).isEqualTo("*.foo.com");
        assertThat(h.defaultHostname()).isEqualTo("bar.foo.com");
    }

    @Test
    void accessLoggerCustomization() {
        final VirtualHost h1 =
                Server.builder().virtualHost("*.foo.com")
                      .defaultHostname("bar.foo.com")
                      .accessLogger(host -> LoggerFactory.getLogger("customize.test"))
                      .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                             sslContextFactory);
        assertThat(h1.accessLogger().getName()).isEqualTo("customize.test");

        final VirtualHost h2 =
                Server.builder().virtualHost("*.foo.com")
                      .defaultHostname("bar.foo.com")
                      .accessLogger(LoggerFactory.getLogger("com.foo.test"))
                      .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                             sslContextFactory);
        assertThat(h2.accessLogger().getName()).isEqualTo("com.foo.test");
    }

    @ParameterizedTest
    @CsvSource({
            "unspecified, unspecified, failure",
            "unspecified, disabled,    failure",
            "unspecified, enabled,     success",
            "disabled,    unspecified, failure",
            "disabled,    disabled,    failure",
            "disabled,    enabled,     success",
            "enabled,     unspecified, success",
            "enabled,     disabled,    failure",
            "enabled,     enabled,     success"
    })
    void tlsAllowUnsafeCiphersCustomization(String templateTlsAllowUnsafeCiphers,
                                            String specifiedTlsAllowUnsafeCiphers,
                                            String expectedOutcome) {

        final Consumer<SslContextBuilder> tlsCustomizer = sslCtxBuilder -> {
            // Try to use one of the bad ciphers.
            sslCtxBuilder.ciphers(ImmutableSet.of(
                    "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", // Good cipher suite
                    "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA"     // Bad cipher suite
            ));
        };

        final ServerBuilder serverBuilder = Server.builder();
        switch (templateTlsAllowUnsafeCiphers) {
            case "enabled":
                serverBuilder.tlsAllowUnsafeCiphers();
                break;
            case "disabled":
                serverBuilder.tlsAllowUnsafeCiphers(false);
                break;
            case "unspecified":
                break;
            default:
                throw new Error(templateTlsAllowUnsafeCiphers);
        }

        final VirtualHostBuilder virtualHostBuilder =
                serverBuilder.virtualHost("foo.com")
                             .tlsSelfSigned()
                             .tlsCustomizer(tlsCustomizer);
        switch (specifiedTlsAllowUnsafeCiphers) {
            case "enabled":
                virtualHostBuilder.tlsAllowUnsafeCiphers();
                break;
            case "disabled":
                virtualHostBuilder.tlsAllowUnsafeCiphers(false);
                break;
            case "unspecified":
                break;
            default:
                throw new Error(specifiedTlsAllowUnsafeCiphers);
        }

        switch (expectedOutcome) {
            case "success":
                virtualHostBuilder.build(serverBuilder.virtualHostTemplate, noopDependencyInjector,
                                         null, ServerErrorHandler.ofDefault(), sslContextFactory);
                break;
            case "failure":
                assertThatThrownBy(() -> virtualHostBuilder.build(serverBuilder.virtualHostTemplate,
                                                                  noopDependencyInjector,
                                                                  null,
                                                                  ServerErrorHandler.ofDefault(),
                                                                  sslContextFactory))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("TLS with a bad cipher suite");
                break;
            default:
                throw new Error(expectedOutcome);
        }
    }

    @Test
    void hostnamePatternCannotBeSetForDefaultBuilder() {
        final ServerBuilder sb = Server.builder();
        assertThatThrownBy(() -> sb.defaultVirtualHost().hostnamePattern("CannotSet"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void hostnamePatternCannotBeSetForDefaultBuilder2() {
        final ServerBuilder sb = Server.builder();
        assertThatThrownBy(() -> sb.withDefaultVirtualHost(builder -> builder.hostnamePattern("CannotSet")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void virtualHostWithNull2() {
        final ServerBuilder sb = Server.builder();
        assertThatThrownBy(() -> sb.virtualHost(null, "foo.com")).isInstanceOf(NullPointerException.class);
    }

    @Test
    void virtualHostWithNull3() {
        final ServerBuilder sb = Server.builder();
        assertThatThrownBy(() -> sb.virtualHost(null, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void virtualHostWithMismatch() {
        assertThatThrownBy(() -> {
            Server.builder().virtualHost("foo.com")
                  .defaultHostname("bar.com")
                  .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                         sslContextFactory);
        }).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void virtualHostWithMismatch2() {
        assertThatThrownBy(() -> {
            Server.builder().virtualHost("*.foo.com")
                    .defaultHostname("bar.com")
                    .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                           sslContextFactory);
        }).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void precedenceOfDuplicateRoute() throws Exception {
        final Route routeA = Route.builder().path("/").build();
        final Route routeB = Route.builder().path("/").build();
        final RequestTarget reqTarget = RequestTarget.forServer("/");
        assertThat(reqTarget).isNotNull();

        final VirtualHost virtualHost = new VirtualHostBuilder(Server.builder(), true)
                .service(routeA, (ctx, req) -> HttpResponse.of(200))
                .service(routeB, (ctx, req) -> HttpResponse.of(201))
                .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                       sslContextFactory);
        assertThat(virtualHost.serviceConfigs().size()).isEqualTo(2);
        final RoutingContext routingContext = new DefaultRoutingContext(virtualHost(), "example.com",
                                                                        RequestHeaders.of(HttpMethod.GET, "/"),
                                                                        reqTarget, RoutingStatus.OK,
                                                                        SessionProtocol.H2C);
        final Routed<ServiceConfig> serviceConfig = virtualHost.findServiceConfig(routingContext);
        final HttpResponse res = serviceConfig.value().service().serve(null, null);
        assertThat(res.aggregate().join().status().code()).isEqualTo(200);
    }

    @Test
    void multipartUploadsLocationCustomization() {
        final Path multipartUploadsLocation = FileSystems.getDefault().getPath("logs", "access.log");
        final VirtualHost h1 = new VirtualHostBuilder(Server.builder(), false)
                .multipartUploadsLocation(multipartUploadsLocation)
                .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                       sslContextFactory);
        assertThat(h1.multipartUploadsLocation()).isEqualTo(multipartUploadsLocation);

        final VirtualHost h2 = new VirtualHostBuilder(Server.builder(), false)
                .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                       sslContextFactory);
        assertThat(h2.multipartUploadsLocation()).isEqualTo(template.multipartUploadsLocation());
    }

    @Test
    void defaultLogNameCustomization() {
        final String defaultLogName = "test";
        final VirtualHost h1 = new VirtualHostBuilder(Server.builder(), false)
                .defaultLogName(defaultLogName)
                .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                       sslContextFactory);
        assertThat(h1.defaultLogName()).isEqualTo(defaultLogName);

        final VirtualHost h2 = new VirtualHostBuilder(Server.builder(), false)
                .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                       sslContextFactory);
        assertThat(h2.defaultLogName()).isEqualTo(template.defaultLogName());
    }

    @Test
    void successFunctionCustomization() {
        final SuccessFunction successFunction = (ctx, log) -> false;
        final VirtualHost h1 = new VirtualHostBuilder(Server.builder(), false)
                .successFunction(successFunction)
                .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                       sslContextFactory);
        assertThat(h1.successFunction()).isEqualTo(successFunction);

        final VirtualHost h2 = new VirtualHostBuilder(Server.builder(), false)
                .build(template, noopDependencyInjector, null, ServerErrorHandler.ofDefault(),
                       sslContextFactory);
        assertThat(h2.successFunction()).isEqualTo(template.successFunction());
    }
}
