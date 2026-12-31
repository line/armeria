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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.slf4j.LoggerFactory;

import com.linecorp.armeria.client.BlockingWebClient;
import com.linecorp.armeria.client.ClientFactory;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.TlsProvider;
import com.linecorp.armeria.testing.junit5.server.SelfSignedCertificateExtension;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.handler.ssl.ClientAuth;

class ServerTlsHandshakeFailureLoggingTest {

    @Order(0)
    @RegisterExtension
    static SelfSignedCertificateExtension sscServer = new SelfSignedCertificateExtension();

    @Order(0)
    @RegisterExtension
    static SelfSignedCertificateExtension sscClient = new SelfSignedCertificateExtension();

    @Order(1)
    @RegisterExtension
    static ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            final TlsProvider tlsProvider = TlsProvider.builder()
                                                       .keyPair(sscServer.tlsKeyPair())
                                                       .trustedCertificates(sscServer.certificate())
                                                       .build();
            final ServerTlsConfig tlsConfig = ServerTlsConfig.builder()
                                                             .clientAuth(ClientAuth.REQUIRE)
                                                             .build();
            sb.tlsProvider(tlsProvider, tlsConfig);
            sb.service("/", (ctx, req) -> HttpResponse.of(HttpStatus.OK));
        }
    };

    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(HttpServerPipelineConfigurator.class);

    @BeforeEach
    void attachAppender() {
        logAppender.start();
        logger.addAppender(logAppender);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(logAppender);
        logAppender.list.clear();
    }

    @Test
    void shouldLogRootCauseOfHandshakeFailure() {
        final TlsProvider tlsProvider = TlsProvider.builder()
                                                   .keyPair(sscClient.tlsKeyPair())
                                                   .trustedCertificates(sscServer.certificate())
                                                   .build();
        try (ClientFactory factory = ClientFactory.builder()
                                                  .tlsProvider(tlsProvider)
                                                  .build()) {
            final BlockingWebClient client = WebClient.builder(server.httpsUri())
                                                      .factory(factory)
                                                      .build()
                                                      .blocking();
            assertThatThrownBy(() -> client.get("/"));
        }

        await().untilAsserted(() -> {
            assertThat(logAppender.list)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .anySatisfy(message -> assertThat(message).matches(
                            ".* TLS handshake failed: .+ \\(cause: .+\\)"));
        });
    }
}
