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
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.endpoint.DynamicEndpointGroup;
import com.linecorp.armeria.client.endpoint.EndpointGroup;
import com.linecorp.armeria.client.endpoint.EndpointSelectionStats;
import com.linecorp.armeria.common.util.ListenableAsyncCloseable;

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

        final Runnable completeSelection = stats.startSelection(first);
        assertThat(completeSelection).isNotNull();
        assertThat(stats.numActiveSelections(first)).isOne();
        assertThat(second.selectionStats().numActiveSelections(second)).isZero();
        completeSelection.run();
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

        assertThat(stats.startSelection(unknownEndpoint)).isNull();
        final Runnable completeExtraSelection = stats.startSelection(extraEndpoint);
        assertThat(completeExtraSelection != null).isEqualTo(multipleEndpoints);
        if (completeExtraSelection != null) {
            completeExtraSelection.run();
        }
        final Runnable completeSelection = stats.startSelection(endpoint);
        assertThat(completeSelection).isNotNull();
        assertThat(stats.numActiveSelections(endpoint)).isOne();
        assertThat(stats.numTotalSelections(endpoint)).isOne();
        completeSelection.run();
        assertThat(stats.numActiveSelections(endpoint)).isZero();
        assertThat(stats.numTotalSelections(endpoint)).isOne();
    }

    @Test
    void retainsCountersForEndpointsThatStayInTheGroup() {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        try (TestEndpointGroup group = new TestEndpointGroup()) {
            group.set(endpoint);
            final DefaultEndpointSelectionStats stats = (DefaultEndpointSelectionStats) group.selectionStats();
            assertThat(group.selectionStats()).isSameAs(stats);
            final Runnable completeSelection = stats.startSelection(endpoint);
            assertThat(completeSelection).isNotNull();

            final Endpoint refreshed = endpoint.withWeight(2000);
            group.set(refreshed);
            assertThat(stats.numActiveSelections(refreshed)).isOne();

            completeSelection.run();
            assertThat(stats.numActiveSelections(refreshed)).isZero();
            assertThat(stats.numTotalSelections(refreshed)).isOne();
        }
    }

    @Test
    void evictsCountersWhenEndpointIsRemoved() {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        try (TestEndpointGroup group = new TestEndpointGroup()) {
            group.set(endpoint);
            final AbstractEndpointSelectionStats stats =
                    (AbstractEndpointSelectionStats) group.selectionStats();
            final Runnable completeOldSelection = stats.startSelection(endpoint);
            assertThat(completeOldSelection).isNotNull();

            group.set();
            assertThat(stats.numActiveSelections(endpoint)).isZero();
            assertThat(stats.numTotalSelections(endpoint)).isZero();
            assertThat(stats.startSelection(endpoint)).isNull();

            group.set(endpoint.withWeight(2000));
            assertThat(stats.numActiveSelections(endpoint)).isZero();
            assertThat(stats.numTotalSelections(endpoint)).isZero();

            final Runnable completeNewSelection = stats.startSelection(endpoint);
            assertThat(completeNewSelection).isNotNull();
            completeOldSelection.run();
            assertThat(stats.numActiveSelections(endpoint)).isOne();
            assertThat(stats.numTotalSelections(endpoint)).isOne();

            completeNewSelection.run();
            assertThat(stats.numActiveSelections(endpoint)).isZero();
        }
    }

    @Test
    void blockedCandidateUpdateDoesNotBlockSelectionsOrReopenClosedStats() throws Exception {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        final Endpoint added = Endpoint.of("localhost", 8081);
        final EndpointGroup group = mock(EndpointGroup.class,
                                         withSettings().extraInterfaces(ListenableAsyncCloseable.class));
        final CompletableFuture<Void> closed = new CompletableFuture<>();
        doReturn(closed).when((ListenableAsyncCloseable) group).whenClosed();
        final CompletableFuture<Void> updateStarted = new CompletableFuture<>();
        final CompletableFuture<Void> resumeUpdate = new CompletableFuture<>();
        when(group.endpoints()).thenReturn(ImmutableList.of(endpoint)).thenAnswer(unused -> {
            updateStarted.complete(null);
            resumeUpdate.join();
            return ImmutableList.of(added);
        });
        final DefaultEndpointSelectionStats stats = new DefaultEndpointSelectionStats(group);
        stats.updateCandidates();

        final CompletableFuture<Void> update = CompletableFuture.runAsync(stats::updateCandidates);
        try {
            updateStarted.get(10, SECONDS);
            CompletableFuture.runAsync(() -> {
                assertThat(stats.startSelection(added)).isNull();
                final Runnable completeSelection = stats.startSelection(endpoint);
                assertThat(completeSelection).isNotNull();
                completeSelection.run();
                assertThat(stats.numTotalSelections(endpoint)).isOne();
            }).get(10, SECONDS);
            CompletableFuture.runAsync(() -> closed.complete(null)).get(10, SECONDS);
        } finally {
            resumeUpdate.complete(null);
        }
        update.get(10, SECONDS);

        assertThat(stats.startSelection(added)).isNull();
        assertThat(stats.numTotalSelections(endpoint)).isZero();
    }

    @Test
    void preservesNewCountersWhenAnOlderCandidateUpdateFinishesLast() throws Exception {
        final Endpoint first = Endpoint.of("localhost", 8080);
        final Endpoint added = Endpoint.of("localhost", 8081);
        final EndpointGroup group = mock(EndpointGroup.class);
        final CompletableFuture<Void> oldUpdateStarted = new CompletableFuture<>();
        final CompletableFuture<Void> resumeOldUpdate = new CompletableFuture<>();
        when(group.endpoints()).thenAnswer(unused -> {
            oldUpdateStarted.complete(null);
            resumeOldUpdate.join();
            return ImmutableList.of(first);
        }).thenReturn(ImmutableList.of(first, added));
        final DefaultEndpointSelectionStats stats = new DefaultEndpointSelectionStats(group);

        final CompletableFuture<Void> oldUpdate = CompletableFuture.runAsync(stats::updateCandidates);
        final Runnable completeSelection;
        try {
            oldUpdateStarted.get(10, SECONDS);
            stats.updateCandidates();
            completeSelection = stats.startSelection(added);
            assertThat(completeSelection).isNotNull();
        } finally {
            resumeOldUpdate.complete(null);
        }
        oldUpdate.get(10, SECONDS);

        assertThat(stats.numActiveSelections(added)).isOne();
        completeSelection.run();
        assertThat(stats.numActiveSelections(added)).isZero();
    }

    private static final class TestEndpointGroup extends DynamicEndpointGroup {

        void set(Endpoint... endpoints) {
            setEndpoints(ImmutableList.copyOf(endpoints));
        }
    }
}
