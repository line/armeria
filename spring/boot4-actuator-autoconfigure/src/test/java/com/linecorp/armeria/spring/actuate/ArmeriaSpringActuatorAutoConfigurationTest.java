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

package com.linecorp.armeria.spring.actuate;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.linecorp.armeria.spring.actuate.WebOperationService.toMediaType;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.endpoint.ApiVersion;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.collect.ImmutableMap;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.server.Server;
import com.linecorp.armeria.server.ServiceConfig;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.server.TransientServiceOption;
import com.linecorp.armeria.spring.ArmeriaServerConfigurator;
import com.linecorp.armeria.spring.ArmeriaSettings.Port;
import com.linecorp.armeria.spring.InternalServices;
import com.linecorp.armeria.spring.actuate.ArmeriaSpringActuatorAutoConfigurationTest.TestConfiguration;

import io.prometheus.client.exporter.common.TextFormat;
import jakarta.inject.Inject;
import reactor.test.StepVerifier;

/**
 * This uses {@link com.linecorp.armeria.spring.ArmeriaAutoConfiguration} for integration tests.
 * {@code application-autoConfTest.yml} will be loaded with minimal settings to make it work.
 */
@SpringBootTest(classes = TestConfiguration.class)
@ActiveProfiles({ "local", "autoConfTest" })
@DirtiesContext
@EnableTestMetrics
@EnableAutoConfiguration
@ImportAutoConfiguration(ArmeriaSpringActuatorAutoConfiguration.class)
@Timeout(unit = TimeUnit.MILLISECONDS, value = 30_000L)
class ArmeriaSpringActuatorAutoConfigurationTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> JSON_MAP =
            new TypeReference<Map<String, Object>>() {};

    static final String TEST_LOGGER_NAME = "com.linecorp.armeria.spring.actuate.testing.TestLogger";

    // We use this logger to test the /loggers endpoint, so set the name manually instead of using class name.
    @SuppressWarnings("unused")
    private static final Logger TEST_LOGGER = LoggerFactory.getLogger(TEST_LOGGER_NAME);

    @SpringBootApplication
    static class TestConfiguration {
        @Bean
        public SettableHealthIndicator settableHealth() {
            return new SettableHealthIndicator();
        }

        @Bean
        public ArmeriaServerConfigurator serverConfigurator() {
            return sb -> sb.requestTimeoutMillis(TIMEOUT_MILLIS);
        }
    }

    private static final long TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(30);

    @Inject
    private Server server;

    @Inject
    private SettableHealthIndicator settableHealth;

    private WebClient client;

    @BeforeEach
    void setUp() {
        client = WebClient.builder(newUrl("h2c", server.activeLocalPort()))
                          .responseTimeoutMillis(TIMEOUT_MILLIS)
                          .maxResponseLength(0)
                          .build();
        settableHealth.setHealthy();
    }

    @Test
    void testHealth() throws Exception {
        final AggregatedHttpResponse res = client.get("/internal/actuator/health").aggregate().get();
        assertThat(res.status()).isEqualTo(HttpStatus.OK);
        assertThat(res.contentType()).isEqualTo(toMediaType(ApiVersion.LATEST.getProducedMimeType()));

        final Map<String, Object> values = OBJECT_MAPPER.readValue(res.content().array(), JSON_MAP);
        assertThat(values).containsEntry("status", "UP");
    }

    @Test
    void testHealth_down() throws Exception {
        settableHealth.setUnhealthy();
        final AggregatedHttpResponse res = client.get("/internal/actuator/health").aggregate().get();
        assertThat(res.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        final Map<String, Object> values = OBJECT_MAPPER.readValue(res.content().array(), JSON_MAP);
        assertThat(values).containsEntry("status", "DOWN");
    }

    @Test
    void testOptions() throws Exception {
        final AggregatedHttpResponse res = client.options("/internal/actuator/health").aggregate().get();
        // CORS not enabled by default.
        assertThat(res.status()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
    }

    @Test
    void testLoggers() throws Exception {
        final String loggerPath = "/internal/actuator/loggers/" + TEST_LOGGER_NAME;
        AggregatedHttpResponse res = client.get(loggerPath).aggregate().get();
        assertThat(res.status()).isEqualTo(HttpStatus.OK);
        assertThat(res.contentType()).isEqualTo(toMediaType(ApiVersion.LATEST.getProducedMimeType()));

        Map<String, Object> values = OBJECT_MAPPER.readValue(res.content().array(), JSON_MAP);
        assertThat(values).containsEntry("effectiveLevel", "DEBUG");

        res = client.execute(RequestHeaders.of(HttpMethod.POST, loggerPath,
                                               HttpHeaderNames.CONTENT_TYPE, MediaType.JSON_UTF_8),
                             OBJECT_MAPPER.writeValueAsBytes(ImmutableMap.of("configuredLevel", "info")))
                    .aggregate().get();
        assertThat(res.status()).isEqualTo(HttpStatus.NO_CONTENT);

        res = client.get(loggerPath).aggregate().get();
        values = OBJECT_MAPPER.readValue(res.content().array(), JSON_MAP);
        assertThat(values).containsEntry("effectiveLevel", "INFO");

        client.post(loggerPath, OBJECT_MAPPER.writeValueAsBytes(ImmutableMap.of()))
              .aggregate().get();
    }

    @Test
    void testPrometheus() throws Exception {
        final AggregatedHttpResponse res = client.get("/internal/actuator/prometheus").aggregate().get();
        assertThat(res.status()).isEqualTo(HttpStatus.OK);
        assertThat(res.contentType()).isEqualTo(MediaType.parse(TextFormat.CONTENT_TYPE_004));
        assertThat(res.contentAscii()).startsWith("# HELP ");
    }

    @Test
    void testHeapDump() throws Exception {
        final HttpResponse res = client.get("/internal/actuator/heapdump");
        final AtomicLong remainingBytes = new AtomicLong();
        StepVerifier.create(res)
                    .assertNext(obj -> {
                        assertThat(obj).isInstanceOf(ResponseHeaders.class);
                        final ResponseHeaders headers = (ResponseHeaders) obj;
                        assertThat(headers.status()).isEqualTo(HttpStatus.OK);
                        assertThat(headers.contentType()).isEqualTo(MediaType.OCTET_STREAM);
                        assertThat(headers.get(HttpHeaderNames.CONTENT_DISPOSITION))
                                // e.g. attachment;filename=heap-2022-01-19-22-064029423405632482108.hprof
                                .startsWith("attachment;filename=heap");
                        final long contentLength = headers.getLong(HttpHeaderNames.CONTENT_LENGTH, -1);
                        assertThat(contentLength).isPositive();
                        remainingBytes.set(contentLength);
                    })
                    .thenConsumeWhile(obj -> {
                        assertThat(obj).isInstanceOf(HttpData.class);
                        final HttpData data = (HttpData) obj;
                        final long newRemainingBytes = remainingBytes.addAndGet(-data.length());
                        assertThat(newRemainingBytes).isNotNegative();
                        return newRemainingBytes > 0; // Stop at the last HttpData.
                    })
                    .expectNextCount(1) // Skip the last HttpData.
                    .verifyComplete();

        assertThat(remainingBytes).hasValue(0);
    }

    @Test
    void testLinks() throws Exception {
        final AggregatedHttpResponse res = client.get("/internal/actuator").aggregate().get();
        assertThat(res.status()).isEqualTo(HttpStatus.OK);
        assertThat(res.contentType()).isEqualTo(toMediaType(ApiVersion.LATEST.getProducedMimeType()));
        final Map<String, Object> values = OBJECT_MAPPER.readValue(res.content().array(), JSON_MAP);
        assertThat(values).containsKey("_links");
    }

    @Test
    void testMissingMediaType() throws Exception {
        final String loggerPath = "/internal/actuator/loggers/" + TEST_LOGGER_NAME;
        final AggregatedHttpResponse res =
                client.execute(RequestHeaders.of(HttpMethod.POST, loggerPath),
                               OBJECT_MAPPER.writeValueAsBytes(ImmutableMap.of("configuredLevel", "debug")))
                      .aggregate().get();
        assertThat(res.status()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void testInvalidMediaType() throws Exception {
        final String loggerPath = "/internal/actuator/loggers/" + TEST_LOGGER_NAME;
        final AggregatedHttpResponse res =
                client.execute(RequestHeaders.of(HttpMethod.POST, loggerPath,
                                                 HttpHeaderNames.CONTENT_TYPE, MediaType.PROTOBUF),
                               OBJECT_MAPPER.writeValueAsBytes(ImmutableMap.of("configuredLevel", "info")))
                      .aggregate().get();
        assertThat(res.status()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    }

    @Test
    void testAcceptJsonMediaTypes() throws Exception {
        final RequestHeaders req = RequestHeaders.of(
                HttpMethod.GET, "/internal/actuator/health", HttpHeaderNames.ACCEPT, MediaType.JSON);
        final AggregatedHttpResponse res = client.execute(req).aggregate().get();
        assertThat(res.contentType()).isEqualTo(MediaType.JSON);
    }

    @Test
    void testLinksAcceptJsonMediaTypes() throws Exception {
        final RequestHeaders req = RequestHeaders.of(
                HttpMethod.GET, "/internal/actuator", HttpHeaderNames.ACCEPT, MediaType.JSON);
        final AggregatedHttpResponse res = client.execute(req).aggregate().get();
        assertThat(res.contentType()).isEqualTo(MediaType.JSON);
    }

    @Test
    void testAcceptV2MediaTypes() throws Exception {
        final MediaType v2MediaType = toMediaType(ApiVersion.V2.getProducedMimeType());
        final RequestHeaders req = RequestHeaders.of(
                HttpMethod.GET, "/internal/actuator/health", HttpHeaderNames.ACCEPT, v2MediaType);
        final AggregatedHttpResponse res = client.execute(req).aggregate().get();
        assertThat(res.contentType()).isEqualTo(v2MediaType);
    }

    @Test
    void testLinksAcceptV2MediaTypes() throws Exception {
        final MediaType v2MediaType = toMediaType(ApiVersion.V2.getProducedMimeType());
        final RequestHeaders req = RequestHeaders.of(
                HttpMethod.GET, "/internal/actuator", HttpHeaderNames.ACCEPT, v2MediaType);
        final AggregatedHttpResponse res = client.execute(req).aggregate().get();
        assertThat(res.contentType()).isEqualTo(v2MediaType);
    }

    @Test
    void testAcceptV3MediaTypes() throws Exception {
        final MediaType v3MediaType = toMediaType(ApiVersion.V3.getProducedMimeType());
        final RequestHeaders req = RequestHeaders.of(
                HttpMethod.GET, "/internal/actuator/health", HttpHeaderNames.ACCEPT, v3MediaType);
        final AggregatedHttpResponse res = client.execute(req).aggregate().get();
        assertThat(res.contentType()).isEqualTo(v3MediaType);
    }

    @Test
    void testLinksAcceptV3MediaTypes() throws Exception {
        final MediaType v3MediaType = toMediaType(ApiVersion.V3.getProducedMimeType());
        final RequestHeaders req = RequestHeaders.of(
                HttpMethod.GET, "/internal/actuator", HttpHeaderNames.ACCEPT, v3MediaType);
        final AggregatedHttpResponse res = client.execute(req).aggregate().get();
        assertThat(res.contentType()).isEqualTo(v3MediaType);
    }

    @Test
    void testAcceptDefaultMediaTypes() throws Exception {
        final AggregatedHttpResponse res = client.get("/internal/actuator/health").aggregate().get();
        assertThat(res.contentType()).isEqualTo(toMediaType(ApiVersion.LATEST.getProducedMimeType()));
    }

    @Test
    void testLinksAcceptDefaultMediaTypes() throws Exception {
        final AggregatedHttpResponse res = client.get("/internal/actuator").aggregate().get();
        assertThat(res.contentType()).isEqualTo(toMediaType(ApiVersion.LATEST.getProducedMimeType()));
    }

    @Test
    void testInfo() throws Exception {
        final AggregatedHttpResponse res = client.get("/internal/actuator/info").aggregate().get();
        assertThat(res.status()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void testCustomInfo() throws Exception {
        final AggregatedHttpResponse res = client.get("/internal/actuator/custom-info").aggregate().get();
        assertThat(res.status()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void testTransientService() {
        final List<ServiceConfig> serviceConfigs =
                server.serviceConfigs().stream()
                      .filter(config -> config.route().patternString().startsWith("/internal/actuator"))
                      .collect(toImmutableList());
        assertThat(serviceConfigs).isNotEmpty();
        for (ServiceConfig serviceConfig : serviceConfigs) {
            assertThat(serviceConfig.transientServiceOptions()).isEmpty();
        }
    }

    @Nested
    @SpringBootTest(classes = ArmeriaSpringActuatorAutoConfigurationCorsTest.TestConfiguration.class)
    @ActiveProfiles({ "local", "autoConfTest", "autoConfTestCors" })
    @DirtiesContext
    @EnableTestMetrics
    @EnableAutoConfiguration
    @ImportAutoConfiguration(ArmeriaSpringActuatorAutoConfiguration.class)
    @Timeout(10)
    static class ArmeriaSpringActuatorAutoConfigurationCorsTest {

        @SpringBootApplication
        static class TestConfiguration {}

        @Inject
        private Server server;

        private WebClient client;

        @BeforeEach
        void setUp() {
            client = WebClient.of(newUrl("h2c", server.activeLocalPort()));
        }

        @Test
        void testOptions() {
            final HttpRequest req = HttpRequest.of(RequestHeaders.of(
                    HttpMethod.OPTIONS, "/internal/actuator/health",
                    HttpHeaderNames.ORIGIN, "https://example.com",
                    HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET"));
            final AggregatedHttpResponse res = client.execute(req).aggregate().join();
            assertThat(res.status()).isEqualTo(HttpStatus.OK);
            assertThat(res.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN))
                    .isEqualTo("https://example.com");
            assertThat(res.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_METHODS))
                    .isEqualTo("GET,POST");
            assertThat(res.headers().contains(HttpHeaderNames.ACCESS_CONTROL_MAX_AGE)).isTrue();
            assertThat(res.status()).isNotEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        }
    }

    @SpringBootTest(
            classes = ArmeriaSpringActuatorAutoConfigurationDisableDiscoveryTest.TestConfiguration.class)
    @ActiveProfiles({ "local", "autoConfTest", "autoConfTestDisableDiscovery" })
    @DirtiesContext
    @Timeout(10)
    static class ArmeriaSpringActuatorAutoConfigurationDisableDiscoveryTest {

        @SpringBootApplication
        static class TestConfiguration {}

        @Inject
        private Server server;

        private WebClient client;

        @BeforeEach
        void setUp() {
            client = WebClient.of(newUrl("h2c", server.activeLocalPort()));
        }

        @Test
        void testLinks() throws Exception {
            final AggregatedHttpResponse res = client.get("/internal/actuator").aggregate().get();
            assertThat(res.status()).isEqualTo(HttpStatus.NOT_FOUND);
        }
    }

    @SpringBootTest(
            classes = ArmeriaSpringActuatorAutoConfigurationHealthStatusTest.TestConfiguration.class)
    @ActiveProfiles({ "local", "autoConfTest", "autoConfTestHealthStatus" })
    @DirtiesContext
    @Timeout(10)
    static class ArmeriaSpringActuatorAutoConfigurationHealthStatusTest {

        @SpringBootApplication
        static class TestConfiguration {
            @Bean
            public SettableHealthIndicator settableHealth() {
                return new SettableHealthIndicator();
            }
        }

        @Inject
        private Server server;
        @Inject
        private SettableHealthIndicator settableHealth;
        private WebClient client;

        @BeforeEach
        void setUp() {
            client = WebClient.of(newUrl("h2c", server.activeLocalPort()));
        }

        @Test
        void testHealth_down() throws Exception {
            settableHealth.setUnhealthy();
            final AggregatedHttpResponse res = client.get("/internal/actuator/health").aggregate().get();
            assertThat(res.status()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    @SpringBootTest(
            classes = ArmeriaSpringActuatorAutoConfigurationTransientServicesTest.TestConfiguration.class)
    @ActiveProfiles({ "local", "autoConfTest", "autoConfTestTransientServices" })
    @DirtiesContext
    @Timeout(10)
    static class ArmeriaSpringActuatorAutoConfigurationTransientServicesTest {

        private static final BlockingQueue<ServiceRequestContext> contexts = new LinkedBlockingQueue<>();
        private static final Set<String> accessLoggedPaths = ConcurrentHashMap.newKeySet();

        @SpringBootApplication
        static class TestConfiguration {
            @Bean
            public ArmeriaServerConfigurator serverConfigurator() {
                return sb -> sb.accessLogWriter(log -> accessLoggedPaths.add(log.context().path()), false)
                               .decorator((delegate, ctx, req) -> {
                                   contexts.add(ctx);
                                   return delegate.serve(ctx, req);
                               });
            }
        }

        @Inject
        private Server server;

        @Inject
        private InternalServices internalServices;

        @BeforeEach
        void setUp() {
            contexts.clear();
            accessLoggedPaths.clear();
        }

        @Test
        void transientServicesOverridesActuatorOnInternalServicePort() throws Exception {
            final Port internalServicePort = internalServices.internalServicePort();
            assertThat(internalServicePort).isNotNull();
            final ServiceRequestContext ctx = request(internalServicePort.getPort(),
                                                      "/internal/actuator/health");
            assertThat(ctx.findService(WebOperationService.class)).isNotNull();
            assertThat(ctx.transientServiceOptions())
                    .containsExactlyInAnyOrder(TransientServiceOption.WITH_ACCESS_LOGGING,
                                               TransientServiceOption.WITH_METRIC_COLLECTION);
            await().atMost(5, TimeUnit.SECONDS)
                   .untilAsserted(() -> assertThat(accessLoggedPaths).contains("/internal/actuator/health"));
        }

        @Test
        void healthGroupAdditionalPathIsTransientByDefault() throws Exception {
            final ServiceRequestContext ctx = request(server.activeLocalPort(), "/custom-health");
            assertThat(ctx.findService(WebOperationService.class)).isNotNull();
            assertThat(ctx.transientServiceOptions()).isEmpty();
        }

        private static ServiceRequestContext request(int port, String path) throws InterruptedException {
            WebClient.of(newUrl("http", port)).blocking().get(path);
            return contexts.take();
        }
    }

    private static String newUrl(String scheme, int port) {
        return scheme + "://127.0.0.1:" + port;
    }
}
