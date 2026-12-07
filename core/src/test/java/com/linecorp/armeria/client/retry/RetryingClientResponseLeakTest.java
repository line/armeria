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

package com.linecorp.armeria.client.retry;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.linecorp.armeria.client.ClientFactory;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.common.stream.AbortedStreamException;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

class RetryingClientResponseLeakTest {

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void releasesCompletedResponseWhileContentRuleIsPending(boolean cancel) throws Exception {
        final ByteBuf content = ByteBufAllocator.DEFAULT.buffer().writeInt(42);
        final CompletableFuture<HttpResponse> upstream = new CompletableFuture<>();
        final CompletableFuture<AggregatedHttpResponse> inspected = new CompletableFuture<>();
        final CompletableFuture<RetryDecision> decision = new CompletableFuture<>();
        final RetryRuleWithContent<HttpResponse> rule = (ctx, response, cause) -> {
            requireNonNull(response, "response").aggregate().whenComplete((aggregated, error) -> {
                if (error != null) {
                    inspected.completeExceptionally(error);
                } else {
                    inspected.complete(aggregated);
                }
            });
            return decision;
        };
        try (ClientFactory factory = ClientFactory.builder().build()) {
            final WebClient client = WebClient.builder("http://example.com")
                    .factory(factory)
                    .decorator((delegate, ctx, req) -> {
                        final HttpResponse response = HttpResponse.of(ResponseHeaders.of(HttpStatus.OK),
                                                                      HttpData.wrap(content));
                        upstream.complete(response);
                        return response;
                    })
                    .decorator(RetryingClient.newDecorator(rule)).build();
            final HttpResponse response = client.get("/");
            final CompletableFuture<AggregatedHttpResponse> result = response.aggregate();
            try {
                assertThat(inspected.get(5, TimeUnit.SECONDS).content().length()).isEqualTo(4);
                upstream.get(5, TimeUnit.SECONDS).whenComplete().get(5, TimeUnit.SECONDS);
                assertThat(content.refCnt()).isPositive();
                if (cancel) {
                    response.abort();
                    assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
                            .hasCauseInstanceOf(AbortedStreamException.class);
                } else {
                    decision.complete(RetryDecision.noRetry());
                    assertThat(result.get(5, TimeUnit.SECONDS).content().length()).isEqualTo(4);
                }
                await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> assertThat(content.refCnt()).isZero());
            } finally {
                decision.complete(RetryDecision.noRetry());
                response.abort();
            }
        }
    }
}
