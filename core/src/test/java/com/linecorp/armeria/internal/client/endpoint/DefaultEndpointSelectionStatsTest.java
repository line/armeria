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

import java.util.AbstractList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.endpoint.DynamicEndpointGroup;
import com.linecorp.armeria.client.endpoint.EndpointGroup;
import com.linecorp.armeria.client.endpoint.EndpointSelectionStats;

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
    void tracksSelectionsForStaticEndpoints(boolean multipleEndpoints) {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        final Endpoint extraEndpoint = Endpoint.of("localhost", 8081);
        final Endpoint unknownEndpoint = Endpoint.of("localhost", 8082);
        final EndpointGroup group = multipleEndpoints ? EndpointGroup.of(endpoint, extraEndpoint) : endpoint;
        final StaticEndpointSelectionStats stats = (StaticEndpointSelectionStats) group.selectionStats();

        assertThat(stats.increase(unknownEndpoint)).isFalse();
        assertThat(stats.increase(extraEndpoint)).isEqualTo(multipleEndpoints);
        assertThat(stats.increase(endpoint)).isTrue();
        assertThat(stats.numActiveSelections(endpoint)).isOne();
        assertThat(stats.numTotalSelections(endpoint)).isOne();
        stats.decrease(endpoint);
        assertThat(stats.numActiveSelections(endpoint)).isZero();
        assertThat(stats.numTotalSelections(endpoint)).isOne();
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
    void clearsCountersAddedByAnUpdateThatRacesWithClose() throws Exception {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        try (TestEndpointGroup group = new TestEndpointGroup()) {
            group.set(endpoint);
            final DefaultEndpointSelectionStats stats = (DefaultEndpointSelectionStats) group.selectionStats();
            assertThat(stats.increase(endpoint)).isTrue();

            final CompletableFuture<Void> updateStarted = new CompletableFuture<>();
            final CompletableFuture<Void> resumeUpdate = new CompletableFuture<>();
            final List<Endpoint> candidates = new AbstractList<Endpoint>() {
                @Override
                public Endpoint get(int index) {
                    if (index == 0) {
                        updateStarted.complete(null);
                        resumeUpdate.join();
                    } else {
                        stats.decrease(endpoint);
                    }
                    return endpoint;
                }

                @Override
                public int size() {
                    return 2;
                }
            };

            final CompletableFuture<Void> update =
                    CompletableFuture.runAsync(() -> stats.updateCandidates(candidates));
            try {
                updateStarted.get(10, SECONDS);
                CompletableFuture.runAsync(group::close).get(10, SECONDS);
            } finally {
                resumeUpdate.complete(null);
            }
            update.get(10, SECONDS);

            assertThat(stats).extracting("entries").isEqualTo(Collections.emptyMap());
        }
    }

    private static final class TestEndpointGroup extends DynamicEndpointGroup {

        void set(Endpoint... endpoints) {
            setEndpoints(ImmutableList.copyOf(endpoints));
        }
    }
}
