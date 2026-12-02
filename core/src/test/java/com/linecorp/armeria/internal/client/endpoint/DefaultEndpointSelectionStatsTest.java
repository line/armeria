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

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.endpoint.DynamicEndpointGroup;
import com.linecorp.armeria.client.endpoint.EndpointGroup;
import com.linecorp.armeria.client.endpoint.EndpointSelectionStats;
import com.linecorp.armeria.common.metric.CloseableMeterBinder;
import com.linecorp.armeria.common.metric.MeterIdPrefix;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class DefaultEndpointSelectionStatsTest {

    @Test
    void defaultStatsRejectOperations() {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        final EndpointSelectionStats noop = UndefinedEndpointGroup.of().selectionStats();
        assertThat(noop).isSameAs(EndpointSelectionStats.noop());
        assertThatThrownBy(() -> noop.numActiveSelections(endpoint))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> noop.numTotalSelections(endpoint))
                .isInstanceOf(UnsupportedOperationException.class);

        assertThatThrownBy(() -> noop.newMeterBinder(new MeterIdPrefix("endpoint.requests")))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void usesGroupIdentity() {
        final Endpoint first = Endpoint.of("localhost", 8080);
        final Endpoint second = Endpoint.of("localhost", 8080);
        assertThat(first).isEqualTo(second).isNotSameAs(second);
        final StaticEndpointSelectionStats stats = (StaticEndpointSelectionStats) first.selectionStats();
        assertThat(first.selectionStats()).isSameAs(stats);
        assertThat(second.selectionStats()).isNotSameAs(stats);

        assertThat(stats.increase(first)).isTrue();
        assertThat(stats.numActiveSelections(first)).isOne();
        assertThat(second.selectionStats().numActiveSelections(second)).isZero();
        stats.decrease(first);
        assertThat(stats.numActiveSelections(first)).isZero();
        assertThat(stats.numTotalSelections(first)).isOne();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void bindsMetersForStaticEndpoints(boolean multipleEndpoints) {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        final Endpoint extraEndpoint = Endpoint.of("localhost", 8081);
        final Endpoint unknownEndpoint = Endpoint.of("localhost", 8082);
        final EndpointGroup group = multipleEndpoints ? EndpointGroup.of(endpoint, extraEndpoint) : endpoint;
        final StaticEndpointSelectionStats stats = (StaticEndpointSelectionStats) group.selectionStats();
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final MeterIdPrefix prefix = new MeterIdPrefix("endpoint.requests");
        try (CloseableMeterBinder binder = stats.newMeterBinder(prefix)) {
            binder.bindTo(registry);
            assertThat(registry.getMeters()).hasSize(multipleEndpoints ? 4 : 2);
            assertThat(stats.increase(unknownEndpoint)).isFalse();
            assertThat(stats.increase(endpoint)).isTrue();
            assertThat(registry.get(prefix.name("endpoint.active.selections"))
                               .tag("authority", endpoint.authority()).gauge().value()).isOne();
            assertThat(registry.get(prefix.name("endpoint.total.selections"))
                               .tag("authority", endpoint.authority()).functionCounter().count()).isOne();
            stats.decrease(endpoint);
            assertThat(stats.numTotalSelections(endpoint)).isOne();
            assertThat(stats.numTotalSelections(extraEndpoint)).isZero();
        } finally {
            registry.close();
        }
    }

    @Test
    void retainsCountersAcrossCandidateUpdates() {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        try (TestEndpointGroup group = new TestEndpointGroup()) {
            group.set(endpoint);
            final DefaultEndpointSelectionStats stats = (DefaultEndpointSelectionStats) group.selectionStats();
            assertThat(group.selectionStats()).isSameAs(stats);
            assertThat(stats.increase(endpoint)).isTrue();

            group.set();
            assertThat(stats.numActiveSelections(endpoint)).isOne();

            final Endpoint refreshed = endpoint.withWeight(2000);
            group.set(refreshed);
            assertThat(stats.numActiveSelections(refreshed)).isOne();

            stats.decrease(endpoint);
            assertThat(stats.numActiveSelections(refreshed)).isZero();
            assertThat(stats.numTotalSelections(refreshed)).isOne();

            group.set();
            assertThat(stats.numTotalSelections(endpoint)).isOne();
        }
    }

    @Test
    void bindsMetersForExistingAndNewEndpoints() {
        final Endpoint first = Endpoint.of("localhost", 8080);
        final Endpoint second = Endpoint.of("localhost", 8081);
        final MeterIdPrefix prefix = new MeterIdPrefix("endpoint.requests", "name", "test");
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final SimpleMeterRegistry secondRegistry = new SimpleMeterRegistry();
        try (TestEndpointGroup group = new TestEndpointGroup()) {
            group.set(first);
            final DefaultEndpointSelectionStats stats = (DefaultEndpointSelectionStats) group.selectionStats();
            assertThat(stats.increase(first)).isTrue();
            stats.decrease(first);
            try (CloseableMeterBinder binder = stats.newMeterBinder(prefix)) {
                binder.bindTo(registry);
                binder.bindTo(registry);
                binder.bindTo(secondRegistry);
                assertThat(registry.getMeters()).hasSize(2);
                assertThat(registry.get(prefix.name("endpoint.total.selections"))
                                   .tag("authority", first.authority()).functionCounter().count())
                        .isEqualTo(1);
                group.set(first, second);
                assertThat(registry.get(prefix.name("endpoint.active.selections"))
                                   .tag("authority", second.authority()).gauge().value()).isZero();
                assertThat(stats.increase(second)).isTrue();
                assertThat(registry.get(prefix.name("endpoint.active.selections"))
                                   .tag("authority", second.authority()).gauge().value()).isEqualTo(1);

                stats.decrease(second);
                assertThat(registry.get(prefix.name("endpoint.active.selections"))
                                   .tag("authority", second.authority()).gauge().value()).isZero();
                group.set(second);
                assertThat(registry.getMeters()).hasSize(4);
                assertThat(secondRegistry.getMeters()).hasSize(4);
                group.close();
                assertThat(registry.getMeters()).isEmpty();
                assertThat(secondRegistry.getMeters()).isEmpty();
            }
            assertThat(registry.getMeters()).isEmpty();
            assertThat(secondRegistry.getMeters()).isEmpty();
        } finally {
            registry.close();
            secondRegistry.close();
        }
    }

    @Test
    void aggregatesSelectionsByCustomizedTags() {
        final Endpoint first = Endpoint.of("localhost", 8080);
        final Endpoint second = Endpoint.of("localhost", 8081);
        final MeterIdPrefix prefix = new MeterIdPrefix("endpoint.requests", "group", "test");
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (TestEndpointGroup group = new TestEndpointGroup()) {
            group.set(first);
            final DefaultEndpointSelectionStats stats = (DefaultEndpointSelectionStats) group.selectionStats();
            try (CloseableMeterBinder binder = stats.newMeterBinder(
                    prefix, endpoint -> ImmutableList.of(Tag.of("host", endpoint.host())))) {
                binder.bindTo(registry);
                group.set(first, second);

                assertThat(stats.increase(first)).isTrue();
                assertThat(stats.increase(second)).isTrue();
                assertThat(registry.getMeters()).hasSize(2);
                final Gauge active = registry.get(prefix.name("endpoint.active.selections"))
                                             .tags("group", "test", "host", "localhost").gauge();
                assertThat(active.value()).isEqualTo(2);
                assertThat(active.getId().getTag("authority")).isNull();
                stats.decrease(first);
                assertThat(active.value()).isOne();
                assertThat(registry.get(prefix.name("endpoint.total.selections"))
                                   .tags("group", "test", "host", "localhost").functionCounter().count())
                        .isEqualTo(2);
                stats.decrease(second);
            }
            assertThat(registry.getMeters()).isEmpty();
        } finally {
            registry.close();
        }
    }

    @Test
    void updatesKnownCountersWithoutTakingTheGroupLock() throws Exception {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        final Endpoint unknown = Endpoint.of("localhost", 8081);
        try (TestEndpointGroup group = new TestEndpointGroup()) {
            group.set(endpoint);
            final DefaultEndpointSelectionStats stats = (DefaultEndpointSelectionStats) group.selectionStats();
            synchronized (stats) {
                CompletableFuture.runAsync(() -> {
                    assertThat(stats.increase(unknown)).isFalse();
                    assertThat(stats.increase(endpoint)).isTrue();
                    stats.decrease(endpoint);
                }).get(10, SECONDS);
            }
            assertThat(stats.numActiveSelections(endpoint)).isZero();
            assertThat(stats.numTotalSelections(endpoint)).isOne();
            assertThat(stats.numTotalSelections(unknown)).isZero();
        }
    }

    @Test
    void preservesExistingMetersWhenBindingFails() {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        final MeterIdPrefix prefix = new MeterIdPrefix("endpoint.requests", "name", "test");
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (TestEndpointGroup group = new TestEndpointGroup()) {
            group.set(endpoint);
            final Gauge gauge = Gauge.builder(prefix.name("endpoint.active.selections"), () -> 42)
                                     .tags(prefix.tags("authority", endpoint.authority(), "ip", ""))
                                     .register(registry);
            try (CloseableMeterBinder binder = group.selectionStats().newMeterBinder(prefix)) {
                assertThatThrownBy(() -> binder.bindTo(registry)).isInstanceOf(IllegalArgumentException.class);
            }
            assertThat(registry.getMeters()).containsExactly(gauge);
        } finally {
            registry.close();
        }
    }

    private static final class TestEndpointGroup extends DynamicEndpointGroup {

        void set(Endpoint... endpoints) {
            setEndpoints(ImmutableList.copyOf(endpoints));
        }
    }
}
