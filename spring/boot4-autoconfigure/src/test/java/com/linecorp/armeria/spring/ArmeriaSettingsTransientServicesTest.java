/*
 * Copyright 2026 LINE Corporation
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

package com.linecorp.armeria.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.linecorp.armeria.client.BlockingWebClient;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.server.TransientService;
import com.linecorp.armeria.server.TransientServiceOption;
import com.linecorp.armeria.spring.ArmeriaSettings.Port;
import com.linecorp.armeria.spring.ArmeriaSettingsTransientServicesTest.TestConfiguration;

import jakarta.inject.Inject;

@SpringBootTest(classes = TestConfiguration.class)
@ActiveProfiles({ "local", "transientServicesTest" })
@DirtiesContext
class ArmeriaSettingsTransientServicesTest {

    private static final BlockingQueue<ServiceRequestContext> contexts = new LinkedBlockingQueue<>();

    @SpringBootApplication
    static class TestConfiguration {
        @Bean
        ArmeriaServerConfigurator armeriaServerConfigurator() {
            return server -> {
                server.service("/transient/foo", (ctx, req) -> HttpResponse.of(HttpStatus.OK));
                server.service("/non-transient", (ctx, req) -> HttpResponse.of(HttpStatus.OK));
                server.service("/overlap/foo", (ctx, req) -> HttpResponse.of(HttpStatus.OK));
                server.decorator((delegate, ctx, req) -> {
                    contexts.add(ctx);
                    return delegate.serve(ctx, req);
                });
            };
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class MissingPathPatternConfiguration {
        @Bean
        ArmeriaServerConfigurator armeriaServerConfigurator() {
            return server -> server.service("/", (ctx, req) -> HttpResponse.of(HttpStatus.OK));
        }
    }

    @LocalArmeriaPort
    int port;

    @Inject
    InternalServices internalServices;

    @BeforeEach
    void setUp() {
        contexts.clear();
    }

    @Test
    void nonMatchingServiceIsNotTransient() throws Exception {
        final ServiceRequestContext ctx = request(port, "/non-transient");
        assertThat(ctx.findService(TransientService.class)).isNull();
        assertThat(ctx.transientServiceOptions()).isEqualTo(TransientServiceOption.allOf());
    }

    @Test
    void matchingServiceBecomesTransient() throws Exception {
        final ServiceRequestContext ctx = request(port, "/transient/foo");
        assertThat(ctx.findService(TransientService.class)).isNotNull();
        assertThat(ctx.transientServiceOptions()).isEmpty();
    }

    @Test
    void overridesTransientServiceOnInternalServicePort() throws Exception {
        final Port internalServicePort = internalServices.internalServicePort();
        assertThat(internalServicePort).isNotNull();
        final ServiceRequestContext ctx = request(internalServicePort.getPort(), "/internal/healthcheck");
        assertThat(ctx.transientServiceOptions())
                .containsExactlyInAnyOrder(TransientServiceOption.WITH_ACCESS_LOGGING,
                                           TransientServiceOption.WITH_METRIC_COLLECTION);
    }

    @Test
    void lastMatchingEntryWins() throws Exception {
        final ServiceRequestContext ctx = request(port, "/overlap/foo");
        assertThat(ctx.transientServiceOptions()).isEmpty();
    }

    @Test
    void missingPathPattern() {
        final SpringApplicationBuilder builder =
                new SpringApplicationBuilder(MissingPathPatternConfiguration.class)
                        .properties("armeria.ports[0].port=0",
                                    "armeria.transient-services[0].transient-service-options=" +
                                    "with-access-logging");
        assertThatThrownBy(() -> builder.run().close())
                .hasRootCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("armeria.transient-services[0].path-pattern must be set");
    }

    private static ServiceRequestContext request(int port, String path) throws InterruptedException {
        final BlockingWebClient client = BlockingWebClient.of("http://127.0.0.1:" + port);
        assertThat(client.get(path).status()).isEqualTo(HttpStatus.OK);
        return contexts.take();
    }
}
