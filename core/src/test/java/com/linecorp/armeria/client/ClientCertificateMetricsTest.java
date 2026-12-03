/*
 * Copyright 2023 LINE Corporation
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.InputStream;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Calendar;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.assertj.core.api.AbstractDoubleAssert;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.LoggerFactory;

import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.metric.MoreMeterBinders;
import com.linecorp.armeria.common.metric.MoreMeters;
import com.linecorp.armeria.internal.common.util.SelfSignedCertificate;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.server.ServerTlsCertificateMetricsTest;
import com.linecorp.armeria.testing.junit5.server.SelfSignedCertificateExtension;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class ClientCertificateMetricsTest {

    private static final String RESOURCE_PATH_PREFIX =
            "/testing/core/" + ServerTlsCertificateMetricsTest.class.getSimpleName() + '/';

    @RegisterExtension
    static SelfSignedCertificateExtension certificate = new SelfSignedCertificateExtension(
            "armeria.dev", Instant.now().minusSeconds(30),
            Instant.now().plus(10, ChronoUnit.DAYS).plus(1, ChronoUnit.HOURS));

    @RegisterExtension
    static ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) throws Exception {
            sb.service("/", (ctx, req) -> HttpResponse.delayed(HttpResponse.of(200),
                                                               Duration.of(3, ChronoUnit.SECONDS)));
        }
    };

    @Test
    void shouldMeasureClientCertValidityInClientFactory() {
        final MeterRegistry meterRegistry = new SimpleMeterRegistry();
        try (ClientFactory factory = ClientFactory.builder()
                                                  .tls(certificate.tlsKeyPair())
                                                  .meterRegistry(meterRegistry)
                                                  .build()) {
            final HttpResponse res = server.webClient(cb -> cb.factory(factory)).get("/");
            await().untilAsserted(() -> {
                final Map<String, Double> metrics = MoreMeters.measureAll(meterRegistry);
                assertThat(metrics.get("armeria.client.tls.certificate.validity.days" +
                                       "#value{hostname=armeria.dev}"))
                        .withFailMessage("Expected value not in %s", metrics)
                        .isEqualTo(10d);
                assertThat(metrics.get("armeria.client.tls.certificate.validity" +
                                       "#value{hostname=armeria.dev}"))
                        .withFailMessage("Expected value not in %s", metrics)
                        .isEqualTo(1);
            });
            assertThat(res.aggregate().join().status().code()).isEqualTo(200);
        }
    }

    @Test
    void shouldRegisterCertificateMetricsOncePerClientFactory() {
        // See https://github.com/line/armeria/issues/6734
        // A ClientFactory internally creates several SslContexts that differ only in their ALPN
        // protocols but share the same certificate metrics. The metrics must be registered only once,
        // otherwise Micrometer logs a "Gauge has been already registered" warning and the shared
        // gauges are unregistered as soon as the first context is released.
        final Logger micrometerLogger =
                (Logger) LoggerFactory.getLogger("io.micrometer.core.instrument.MeterRegistry");
        final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
        logAppender.start();
        micrometerLogger.addAppender(logAppender);
        try {
            final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
            try (ClientFactory factory = ClientFactory.builder()
                                                      .tls(certificate.tlsKeyPair())
                                                      .meterRegistry(meterRegistry)
                                                      .build()) {
                assertThat(meterRegistry.find("armeria.client.tls.certificate.validity").gauges())
                        .hasSize(1);
                assertThat(meterRegistry.find("armeria.client.tls.certificate.validity.days").gauges())
                        .hasSize(1);
            }
            assertThat(logAppender.list)
                    .withFailMessage("Certificate metrics were registered more than once: %s",
                                     logAppender.list)
                    .noneMatch(event -> {
                        final String message = event.getFormattedMessage();
                        return message.contains("already registered") &&
                               message.contains("armeria.client.tls.certificate.validity");
                    });
        } finally {
            micrometerLogger.detachAppender(logAppender);
            logAppender.stop();
        }
    }

    @Test
    void releasesHttp1ContextWhenDefaultContextCreationFails() {
        final MeterRegistry meterRegistry = new SimpleMeterRegistry();
        final String validity = "armeria.client.tls.certificate.validity";
        final AtomicInteger attempts = new AtomicInteger();
        final IllegalStateException cause = new IllegalStateException("SSL context creation failed");
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .tlsKeyPair(certificate.tlsKeyPair())
                                                .tlsCustomizer(builder -> {
                                                    if (attempts.incrementAndGet() == 2) {
                                                        assertThat(meterRegistry.find(validity).gauges())
                                                                .hasSize(1);
                                                        throw cause;
                                                    }
                                                })
                                                .build();

        assertThatThrownBy(() -> ClientFactory.builder()
                                              .tls(spec)
                                              .meterRegistry(meterRegistry)
                                              .build()
                                              .close()).isSameAs(cause);
        assertThat(meterRegistry.find(validity).gauges()).isEmpty();
    }

    @Test
    void measureCertificateChainFile() throws CertificateException {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final InputStream certificateChain = getClass()
                .getResourceAsStream(RESOURCE_PATH_PREFIX + "certificate-chain.pem");
        MoreMeterBinders.certificateMetrics(certificateChain, new MeterIdPrefix("valid", "tagA", "value"))
                        .bindTo(registry);

        final String validityName = "valid.tls.certificate.validity";
        final String validityDaysName = "valid.tls.certificate.validity.days";
        assertThatGauge(registry, validityName, "localhost").isOne();
        assertThatGauge(registry, validityDaysName, "localhost").isPositive();
        assertThatGauge(registry, validityName, "test.root.armeria").isOne();
        assertThatGauge(registry, validityDaysName, "test.root.armeria").isPositive();
    }

    @Test
    void measureExpiredCertificate() throws CertificateException {
        final Calendar calendar = Calendar.getInstance();
        calendar.add(Calendar.DAY_OF_MONTH, -1);
        final java.util.Date notAfter = calendar.getTime();
        calendar.add(Calendar.DAY_OF_MONTH, -1);
        final java.util.Date notBefore = calendar.getTime();
        final SelfSignedCertificate ssc = new SelfSignedCertificate("armeria.dev", notBefore, notAfter);

        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MoreMeterBinders.certificateMetrics(ssc.certificate(), new MeterIdPrefix("expired"))
                        .bindTo(registry);
        assertThatGauge(registry, "expired.tls.certificate.validity", "armeria.dev").isZero();
        assertThatGauge(registry, "expired.tls.certificate.validity.days", "armeria.dev").isEqualTo(-1);
    }

    private static AbstractDoubleAssert<?> assertThatGauge(MeterRegistry meterRegistry, String gaugeName,
                                                           String cn, String... tags) {
        final Gauge gauge = meterRegistry.find(gaugeName).tag("hostname", cn).tags(tags).gauge();
        assertThat(gauge).isNotNull();
        return assertThat(gauge.value());
    }
}
