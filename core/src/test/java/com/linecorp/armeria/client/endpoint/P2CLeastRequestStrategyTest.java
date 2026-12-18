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

package com.linecorp.armeria.client.endpoint;

import static com.linecorp.armeria.client.endpoint.EndpointSelectionStrategy.p2cLeastRequest;
import static com.linecorp.armeria.client.endpoint.EndpointSelectionStrategy.weightedRoundRobin;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.client.retry.Backoff;
import com.linecorp.armeria.client.retry.RetryRule;
import com.linecorp.armeria.client.retry.RetryingClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.internal.client.endpoint.UndefinedEndpointGroup;
import com.linecorp.armeria.server.HttpService;
import com.linecorp.armeria.server.Server;

class P2CLeastRequestStrategyTest {

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void selectsIdleEndpointAfterEndpointUpdate(boolean useFallbackGroup) throws Exception {
        final CompletableFuture<Void> requestReceived = new CompletableFuture<>();
        final CompletionStage<HttpResponse> heldResponse = new CompletableFuture<>();
        final Server first = Server.builder()
                                   .http(0)
                                   .service("/hold", (HttpService) (ctx, req) -> {
                                       requestReceived.complete(null);
                                       return HttpResponse.of(heldResponse);
                                   })
                                   .service("/", (HttpService) (ctx, req) -> HttpResponse.of("first"))
                                   .build();
        final Server second = Server.builder()
                                    .http(0)
                                    .service("/", (HttpService) (ctx, req) -> HttpResponse.of("second"))
                                    .build();
        try (DynamicEndpointGroup group = new DynamicEndpointGroup(p2cLeastRequest())) {
            first.start().join();
            second.start().join();
            final Endpoint firstEndpoint = Endpoint.of("127.0.0.1", first.activeLocalPort());
            final Endpoint secondEndpoint = Endpoint.of("127.0.0.1", second.activeLocalPort());
            group.setEndpoints(ImmutableList.of(firstEndpoint));

            try (EndpointGroup clientGroup = useFallbackGroup ? group.orElse(secondEndpoint) : group) {
                final WebClient client = WebClient.builder(SessionProtocol.HTTP, clientGroup).build();
                final EndpointSelectionStats stats = clientGroup.selectionStats();
                final CompletableFuture<AggregatedHttpResponse> pendingResponse =
                        client.get("/hold").aggregate();
                requestReceived.get(10, TimeUnit.SECONDS);
                assertThat(stats.numActiveSelections(firstEndpoint)).isOne();
                assertThat(stats.numTotalSelections(firstEndpoint)).isOne();

                group.setEndpoints(ImmutableList.of(firstEndpoint, secondEndpoint));
                assertThat(client.get("/").aggregate().join().contentUtf8()).isEqualTo("second");

                heldResponse.toCompletableFuture().complete(HttpResponse.of("completed"));
                assertThat(pendingResponse.join().contentUtf8()).isEqualTo("completed");
                await().untilAsserted(() -> {
                    assertThat(stats.numActiveSelections(firstEndpoint)).isZero();
                    assertThat(stats.numTotalSelections(firstEndpoint)).isOne();
                    assertThat(stats.numTotalSelections(secondEndpoint)).isOne();
                });
            }
        } finally {
            heldResponse.toCompletableFuture().complete(HttpResponse.of("completed"));
            first.stop().join();
            second.stop().join();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void countsRequestSentWhenFirstEndpointBecomesReady(boolean useP2c) throws Exception {
        final Server server = Server.builder()
                                    .http(0)
                                    .service("/", (HttpService) (ctx, req) -> HttpResponse.of("ready"))
                                    .build();
        server.start().join();
        final EndpointSelectionStrategy strategy = useP2c ? p2cLeastRequest() : weightedRoundRobin();
        try (DynamicEndpointGroup group = new DynamicEndpointGroup(strategy)) {
            final Endpoint endpoint = Endpoint.of("127.0.0.1", server.activeLocalPort());
            final EndpointSelectionStats stats = group.selectionStats();
            final WebClient client = WebClient.builder(SessionProtocol.HTTP, group)
                                              .responseTimeoutMillis(10000)
                                              .build();
            // Finish the request before setEndpoints() notifies the stats listener.
            final CompletableFuture<AggregatedHttpResponse> response =
                    group.whenReady().thenApply(unused -> client.get("/").aggregate().join());

            group.setEndpoints(ImmutableList.of(endpoint));

            assertThat(response.join().contentUtf8()).isEqualTo("ready");
            assertThat(stats.numTotalSelections(endpoint)).isOne();
        } finally {
            server.stop().join();
        }
    }

    @Test
    void rejectsNoopStats() {
        assertThatThrownBy(() -> p2cLeastRequest().newSelector(UndefinedEndpointGroup.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("P2C least-request selection requires endpoint selection stats");
    }

    @Test
    void weightedRoundRobinSendsRequestsWithNoopStats() throws Exception {
        final Server server = Server.builder()
                                    .http(0)
                                    .service("/", (HttpService) (ctx, req) -> HttpResponse.of("ok"))
                                    .build();
        server.start().join();
        try (DynamicEndpointGroup group = new DynamicEndpointGroup(weightedRoundRobin()) {
            @Override
            public EndpointSelectionStats selectionStats() {
                return EndpointSelectionStats.noop();
            }
        }) {
            final int port = server.activeLocalPort();
            final Endpoint first = Endpoint.of("127.0.0.1", port);
            final Endpoint second = Endpoint.of("localhost", port).withIpAddr("127.0.0.1");
            group.setEndpoints(ImmutableList.of(first, second));

            final WebClient client = WebClient.builder(SessionProtocol.HTTP, group).build();
            final AggregatedHttpResponse response = client.get("/").aggregate().get(10, TimeUnit.SECONDS);
            assertThat(response.contentUtf8()).isEqualTo("ok");
            assertThatThrownBy(() -> group.selectionStats().numActiveSelections(first))
                    .isInstanceOf(UnsupportedOperationException.class);
        } finally {
            server.stop().join();
        }
    }

    @Test
    void countsEachRetryAttempt() throws Exception {
        final AtomicInteger received = new AtomicInteger();
        final CompletableFuture<Void> retryReceived = new CompletableFuture<>();
        final CompletableFuture<HttpResponse> heldResponse = new CompletableFuture<>();
        final Server server = Server.builder()
                                    .http(0)
                                    .service("/", (HttpService) (ctx, req) -> {
                                        if (received.incrementAndGet() == 1) {
                                            return HttpResponse.of(HttpStatus.SERVICE_UNAVAILABLE);
                                        }
                                        retryReceived.complete(null);
                                        return HttpResponse.of(heldResponse);
                                    })
                                    .build();
        server.start().join();
        try {
            final Endpoint endpoint = Endpoint.of("127.0.0.1", server.activeLocalPort());
            final EndpointSelectionStats stats = endpoint.selectionStats();
            final RetryRule retryRule = RetryRule.builder()
                                                .onServerErrorStatus()
                                                .thenBackoff(Backoff.withoutDelay());
            final WebClient client = WebClient.builder(SessionProtocol.HTTP, endpoint)
                                              .decorator(RetryingClient.newDecorator(retryRule, 2))
                                              .build();
            final CompletableFuture<AggregatedHttpResponse> response = client.get("/").aggregate();
            retryReceived.get(10, TimeUnit.SECONDS);
            await().untilAsserted(() -> {
                assertThat(stats.numActiveSelections(endpoint)).isOne();
                assertThat(stats.numTotalSelections(endpoint)).isEqualTo(2);
            });

            heldResponse.complete(HttpResponse.of("completed"));
            assertThat(response.join().contentUtf8()).isEqualTo("completed");
            await().untilAsserted(() -> {
                assertThat(stats.numActiveSelections(endpoint)).isZero();
                assertThat(stats.numTotalSelections(endpoint)).isEqualTo(2);
            });
        } finally {
            heldResponse.complete(HttpResponse.of("completed"));
            server.stop().join();
        }
    }
}
