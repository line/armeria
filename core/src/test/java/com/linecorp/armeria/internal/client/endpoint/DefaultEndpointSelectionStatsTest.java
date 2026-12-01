/*
 * Copyright 2026 LY Corporation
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

package com.linecorp.armeria.internal.client.endpoint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.client.ClientRequestContext;
import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.endpoint.DynamicEndpointGroup;
import com.linecorp.armeria.client.endpoint.EndpointSelectionStats;
import com.linecorp.armeria.common.ClosedSessionException;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.util.SafeCloseable;
import com.linecorp.armeria.internal.client.ClientRequestContextExtension;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class DefaultEndpointSelectionStatsTest {

    @Test
    void usesGroupIdentity() {
        final Endpoint first = Endpoint.of("localhost", 8080);
        final Endpoint second = Endpoint.of("localhost", 8080);
        assertThat(first).isEqualTo(second).isNotSameAs(second);
        final EndpointSelectionStats stats = first.selectionStats();
        assertThat(first.selectionStats()).isSameAs(stats);
        assertThat(second.selectionStats()).isNotSameAs(stats);

        final ClientRequestContext ctx = newContext(first);
        track(ctx);
        assertThat(stats.numActiveRequests(first)).isOne();
        assertThat(second.selectionStats().numActiveRequests(second)).isZero();
        ctx.logBuilder().endRequest();
        ctx.logBuilder().endResponse();
        await().untilAsserted(() -> {
            assertThat(stats.numActiveRequests(first)).isZero();
            assertThat(stats.numCompletedRequests(first)).isOne();
        });
    }

    @Test
    void retainsCountersAcrossRemovalAndReappearance() {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        try (TestEndpointGroup group = new TestEndpointGroup()) {
            group.set(endpoint);
            final DefaultEndpointSelectionStats stats = DefaultEndpointSelectionStats.of(group);
            final ClientRequestContext ctx = newContext(endpoint);
            stats.recordRequest(endpoint, ctx.log());

            group.set();
            stats.removeExpiredEntries(System.nanoTime() + DefaultEndpointSelectionStats.RETENTION_NANOS);
            assertThat(stats.numActiveRequests(endpoint)).isOne();

            final Endpoint refreshed = endpoint.withWeight(2000);
            group.set(refreshed);
            assertThat(stats.numActiveRequests(refreshed)).isOne();

            ctx.logBuilder().endRequest();
            ctx.logBuilder().endResponse(ClosedSessionException.get());
            await().untilAsserted(() -> {
                assertThat(stats.numActiveRequests(refreshed)).isZero();
                assertThat(stats.numCompletedRequests(refreshed)).isOne();
            });

            group.set();
            assertThat(stats.numCompletedRequests(endpoint)).isOne();
            stats.removeExpiredEntries(System.nanoTime() + DefaultEndpointSelectionStats.RETENTION_NANOS);
            assertThat(stats.numCompletedRequests(endpoint)).isZero();
        }
    }

    @Test
    void bindsMetersForExistingAndNewEndpointsAndRemovesExpiredMeters() {
        final Endpoint first = Endpoint.of("localhost", 8080);
        final Endpoint second = Endpoint.of("localhost", 8081);
        final MeterIdPrefix prefix = new MeterIdPrefix("endpoint.requests", "name", "test");
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (TestEndpointGroup group = new TestEndpointGroup()) {
            group.set(first);
            final DefaultEndpointSelectionStats stats = DefaultEndpointSelectionStats.of(group);
            final ClientRequestContext completed = newContext(first);
            stats.recordRequest(first, completed.log());
            completed.logBuilder().endRequest();
            completed.logBuilder().endResponse();
            await().untilAsserted(() -> assertThat(stats.numCompletedRequests(first)).isOne());
            try (SafeCloseable binding = stats.bindTo(registry, prefix)) {
                assertThat(stats.bindTo(registry, prefix)).isSameAs(binding);
                assertThat(registry.get(prefix.name("completed.requests"))
                                   .tag("authority", first.authority()).functionCounter().count())
                        .isEqualTo(1);
                group.set(first, second);
                assertThat(registry.get(prefix.name("active.requests"))
                                   .tag("authority", second.authority()).gauge().value()).isZero();
                final ClientRequestContext pending = newContext(second);
                stats.recordRequest(second, pending.log());
                assertThat(registry.get(prefix.name("active.requests"))
                                   .tag("authority", second.authority()).gauge().value()).isEqualTo(1);

                pending.logBuilder().endRequest();
                pending.logBuilder().endResponse();
                await().untilAsserted(() -> assertThat(registry.get(prefix.name("active.requests"))
                                                               .tag("authority", second.authority())
                                                               .gauge().value()).isZero());
                group.set(second);
                stats.removeExpiredEntries(System.nanoTime() + DefaultEndpointSelectionStats.RETENTION_NANOS);
                assertThat(registry.find(prefix.name("completed.requests"))
                                   .tag("authority", first.authority()).meter()).isNull();
                assertThat(registry.getMeters()).hasSize(2);
            }
            assertThat(registry.getMeters()).isEmpty();
        } finally {
            registry.close();
        }
    }

    @Test
    void preservesExistingMetersWhenBindingFails() {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        final MeterIdPrefix prefix = new MeterIdPrefix("endpoint.requests", "name", "test");
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (TestEndpointGroup group = new TestEndpointGroup()) {
            group.set(endpoint);
            final Gauge gauge = Gauge.builder(prefix.name("active.requests"), () -> 42)
                                     .tags(prefix.tags("authority", endpoint.authority(), "ip", ""))
                                     .register(registry);
            assertThatThrownBy(() -> group.selectionStats().bindTo(registry, prefix))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(registry.getMeters()).containsExactly(gauge);
        } finally {
            registry.close();
        }
    }

    @Test
    void derivedAttemptUsesItsOwnEndpointAndLog() {
        final Endpoint first = Endpoint.of("localhost", 8080);
        final Endpoint retry = Endpoint.of("localhost", 8081);
        final ClientRequestContext parent = newContext(first);
        final EndpointSelectionStats stats = parent.endpointGroup().selectionStats();
        final ClientRequestContext attempt = parent.newDerivedContext(
                parent.options().requestIdGenerator().get(), parent.request(), null, retry);
        track(attempt);
        assertThat(stats.numActiveRequests(first)).isZero();
        assertThat(stats.numActiveRequests(retry)).isOne();

        attempt.logBuilder().endResponse();
        assertThat(stats.numActiveRequests(retry)).isOne();
        attempt.logBuilder().endRequest();
        await().untilAsserted(() -> {
            assertThat(stats.numActiveRequests(retry)).isZero();
            assertThat(stats.numCompletedRequests(retry)).isOne();
        });
        assertThat(parent.log().isComplete()).isFalse();
    }

    private static ClientRequestContext newContext(Endpoint endpoint) {
        return ClientRequestContext.builder(HttpRequest.of(HttpMethod.GET, "/"))
                                   .endpointGroup(endpoint)
                                   .build();
    }

    private static void track(ClientRequestContext ctx) {
        final ClientRequestContextExtension extension = ctx.as(ClientRequestContextExtension.class);
        assertThat(extension).isNotNull();
        extension.trackActiveRequest();
    }

    private static final class TestEndpointGroup extends DynamicEndpointGroup {

        void set(Endpoint... endpoints) {
            setEndpoints(ImmutableList.copyOf(endpoints));
        }
    }
}
