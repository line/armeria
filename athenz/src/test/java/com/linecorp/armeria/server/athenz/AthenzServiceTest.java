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

package com.linecorp.armeria.server.athenz;

import static com.linecorp.armeria.server.athenz.AthenzDocker.FOO_SERVICE;
import static com.linecorp.armeria.server.athenz.AthenzDocker.TEST_DOMAIN_NAME;
import static com.linecorp.armeria.server.athenz.AthenzDocker.TEST_SERVICE;
import static com.linecorp.armeria.server.athenz.AthenzDocker.USER_ROLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.time.Duration;
import java.util.Arrays;

import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

import com.linecorp.armeria.client.BlockingWebClient;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.client.athenz.AthenzClient;
import com.linecorp.armeria.client.athenz.ZtsBaseClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.athenz.AthenzTokenHeader;
import com.linecorp.armeria.common.athenz.TokenType;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.server.ServerListener;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.util.AsciiString;

@EnabledIfDockerAvailable
class AthenzServiceTest {

    @Order(1)
    @RegisterExtension
    static final AthenzExtension athenzExtension = new AthenzExtension();

    private static final MeterRegistry serviceMetrics = new SimpleMeterRegistry();

    @Order(2)
    @RegisterExtension
    static ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            final ZtsBaseClient ztsBaseClient = athenzExtension.newZtsBaseClient(TEST_SERVICE);
            sb.serverListener(ServerListener.builder()
                                            .whenStopped(s -> ztsBaseClient.close())
                                            .build());
            authorizer = AthenzAuthorizer.builder(ztsBaseClient)
                                         .policyConfig(new AthenzPolicyConfig(TEST_DOMAIN_NAME))
                                         .build();

            // Test service with multiple custom headers
            sb.service("/api/custom", (ctx, req) -> HttpResponse.of("OK"));
            sb.decorator("/api/custom", AthenzService.builder(authorizer)
                                                     .action("obtain")
                                                     .resource("files")
                                                     .tokenHeader(new CustomHeader("X-Company-Token"),
                                                                  new CustomHeader("X-Alt-Token"),
                                                                  TokenType.ACCESS_TOKEN)
                                                     .newDecorator());

            // Test service with header Iterable
            sb.service("/api/iterable", (ctx, req) -> HttpResponse.of("OK"));
            sb.decorator("/api/iterable", AthenzService.builder(authorizer)
                                                       .action("read")
                                                       .resource("custom")
                                                       .meterRegistry(serviceMetrics)
                                                       .meterIdPrefix(new MeterIdPrefix("iterable"))
                                                       .tokenHeader(Arrays.asList(
                                                               new CustomHeader("X-List-Token-1"),
                                                               new CustomHeader("X-List-Token-2"),
                                                               TokenType.YAHOO_ROLE_TOKEN))
                                                       .newDecorator());
        }
    };

    private static AthenzAuthorizer authorizer;

    @Test
    void customHeaderIsAcceptedByServer() {
        final AggregatedHttpResponse response =
                get("/api/custom", new CustomHeader("X-Company-Token"), FOO_SERVICE);
        assertThat(response.status()).isEqualTo(HttpStatus.OK);
        assertThat(response.contentUtf8()).isEqualTo("OK");
    }

    @Test
    void accessTokenHeaderIsAcceptedInMultiHeaderConfig() {
        // Send token via Authorization header (ACCESS_TOKEN)
        final AggregatedHttpResponse response =
                get("/api/custom", TokenType.ACCESS_TOKEN, FOO_SERVICE);
        assertThat(response.status()).isEqualTo(HttpStatus.OK);
        assertThat(response.contentUtf8()).isEqualTo("OK");
    }

    @Test
    void iterableHeadersAreAccepted() {
        final AggregatedHttpResponse response =
                get("/api/iterable", new CustomHeader("X-List-Token-2"), FOO_SERVICE);
        assertThat(response.status()).isEqualTo(HttpStatus.OK);
        assertThat(response.contentUtf8()).isEqualTo("OK");
        assertThat(serviceMetrics.get("iterable.token.authorization")
                                 .tags("result", "allowed", "resource", "custom", "action", "read")
                                 .timer()
                                 .count())
                .isOne();
    }

    @Test
    void rejectsHeaderConfiguredOnlyOnOtherRoute() {
        assertThat(get("/api/iterable", TokenType.ACCESS_TOKEN, FOO_SERVICE).status())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/custom", TokenType.YAHOO_ROLE_TOKEN, FOO_SERVICE).status())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void rejectsAuthorizerSettingsOnServiceBuilder() {
        final AthenzServiceBuilder builder = AthenzService.builder(authorizer);
        assertThatIllegalStateException()
                .isThrownBy(() -> builder.policyConfig(new AthenzPolicyConfig(TEST_DOMAIN_NAME)))
                .withMessageContaining("policyConfig");
        assertThatIllegalStateException()
                .isThrownBy(() -> builder.oauth2KeysRefreshInterval(Duration.ofHours(1)))
                .withMessageContaining("oauth2KeysRefreshInterval");
        assertThatIllegalStateException()
                .isThrownBy(() -> builder.oauth2KeysPath("/oauth2/keys?rfc=true"))
                .withMessageContaining("oauth2KeysPath");
        assertThatIllegalStateException()
                .isThrownBy(() -> builder.maxTokenCacheSize(10240))
                .withMessageContaining("maxTokenCacheSize");
    }

    @Test
    void requiresPolicyConfigWhenBuildingFromZtsClient() {
        try (ZtsBaseClient ztsBaseClient = athenzExtension.newZtsBaseClient(TEST_SERVICE)) {
            assertThatIllegalStateException()
                    .isThrownBy(() -> AthenzService.builder(ztsBaseClient)
                                                   .resource("files")
                                                   .action("obtain")
                                                   .newDecorator())
                    .withMessageContaining("policyConfig");
        }
    }

    @Test
    void unauthorizedWithUnknownHeader() {
        final AggregatedHttpResponse response =
                get("/api/custom", new CustomHeader("X-Unknown-Token"), FOO_SERVICE);
        assertThat(response.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void unauthorizedWithInvalidTokenValue() {
        final BlockingWebClient client = WebClient.builder(server.httpUri())
                                                  .build()
                                                  .blocking();
        final AggregatedHttpResponse response =
                client.execute(RequestHeaders.builder()
                                             .method(HttpMethod.GET)
                                             .path("/api/custom")
                                             .add("X-Company-Token", "invalid-token")
                                             .build());
        assertThat(response.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void unauthorizedWhenNoValidHeaderPresent() {
        final BlockingWebClient client = WebClient.builder(server.httpUri())
                                                  .build()
                                                  .blocking();

        final AggregatedHttpResponse response = client.get("/api/custom");
        assertThat(response.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private AggregatedHttpResponse get(String path, AthenzTokenHeader header, String serviceName) {
        try (ZtsBaseClient ztsBaseClient = athenzExtension.newZtsBaseClient(serviceName)) {
            final BlockingWebClient client =
                    WebClient.builder(server.httpUri())
                             .decorator(AthenzClient.builder(ztsBaseClient)
                                                    .domainName(TEST_DOMAIN_NAME)
                                                    .roleNames(USER_ROLE)
                                                    .tokenHeader(header)
                                                    .newDecorator())
                             .build()
                             .blocking();
            return client.get(path);
        }
    }

    private static final class CustomHeader implements AthenzTokenHeader {
        private final String headerName;
        private final AsciiString asciiHeaderName;

        CustomHeader(String headerName) {
            this.headerName = headerName;
            this.asciiHeaderName = AsciiString.of(headerName);
        }

        @Override
        public String name() {
            return "CUSTOM_" + headerName.toUpperCase().replace('-', '_');
        }

        @Override
        public AsciiString headerName() {
            return asciiHeaderName;
        }

        @Override
        public String authScheme() {
            return null;
        }

        @Override
        public boolean isRoleToken() {
            return true;
        }
    }
}
