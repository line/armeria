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
import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.SessionProtocol;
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
                final CompletableFuture<AggregatedHttpResponse> pendingResponse =
                        client.get("/hold").aggregate();
                requestReceived.get(10, TimeUnit.SECONDS);

                group.setEndpoints(ImmutableList.of(firstEndpoint, secondEndpoint));
                assertThat(client.get("/").aggregate().join().contentUtf8()).isEqualTo("second");

                heldResponse.toCompletableFuture().complete(HttpResponse.of("completed"));
                assertThat(pendingResponse.join().contentUtf8()).isEqualTo("completed");
            }
        } finally {
            heldResponse.toCompletableFuture().complete(HttpResponse.of("completed"));
            first.stop().join();
            second.stop().join();
        }
    }
}
