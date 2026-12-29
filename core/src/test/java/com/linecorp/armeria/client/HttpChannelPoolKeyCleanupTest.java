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

package com.linecorp.armeria.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

import io.netty.channel.EventLoop;

class HttpChannelPoolKeyCleanupTest {

    private static final int NUM_ENDPOINTS = 10;

    @RegisterExtension
    static final ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.service("/", (ctx, req) -> HttpResponse.of(HttpStatus.OK));
        }
    };

    @ParameterizedTest
    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    void removesPoolKeyWhenLastConnectionCloses(SessionProtocol protocol) throws Exception {
        // The idle timeout closes each connection while it sits in the pool, which is the path that
        // used to leave an empty queue behind.
        try (ClientFactory factory = ClientFactory.builder()
                                                  .workerGroup(1)
                                                  .idleTimeoutMillis(200)
                                                  .build()) {
            sendRequests(factory, protocol);
            await().untilAsserted(() -> assertThat(factory.numConnections()).isZero());
            await().untilAsserted(() -> assertThat(numPoolKeys(factory)).isZero());
        }
    }

    @ParameterizedTest
    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    void keepsPoolKeyWhileConnectionIsOpen(SessionProtocol protocol) throws Exception {
        try (ClientFactory factory = ClientFactory.builder().workerGroup(1).build()) {
            sendRequests(factory, protocol);
            assertThat(factory.numConnections()).isEqualTo(NUM_ENDPOINTS);
            // An HTTP/1 connection returns to the pool only after its response completes.
            await().untilAsserted(() -> assertThat(numPoolKeys(factory)).isEqualTo(NUM_ENDPOINTS));
        }
    }

    private static void sendRequests(ClientFactory factory, SessionProtocol protocol) {
        for (int i = 0; i < NUM_ENDPOINTS; i++) {
            // A distinct host name per request gives every connection its own pool key.
            final Endpoint endpoint = Endpoint.of("endpoint-" + i + ".com", server.httpPort())
                                              .withIpAddr("127.0.0.1");
            final AggregatedHttpResponse res = WebClient.builder(protocol, endpoint)
                                                        .factory(factory)
                                                        .build()
                                                        .get("/")
                                                        .aggregate()
                                                        .join();
            assertThat(res.status()).isEqualTo(HttpStatus.OK);
        }
    }

    private static int numPoolKeys(ClientFactory factory) throws Exception {
        final HttpClientFactory httpClientFactory = (HttpClientFactory) factory.unwrap();
        final EventLoop eventLoop = factory.eventLoopGroup().next();
        final HttpChannelPool pool = httpClientFactory.pool(eventLoop);
        return eventLoop.submit(pool::numPoolKeys).get();
    }
}
