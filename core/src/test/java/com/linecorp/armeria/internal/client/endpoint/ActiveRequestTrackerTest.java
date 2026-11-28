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
import static org.awaitility.Awaitility.await;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.client.ClientRequestContext;
import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.common.ClosedSessionException;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.internal.client.ClientRequestContextExtension;

class ActiveRequestTrackerTest {

    @Test
    void trackersAreScopedToGroupIdentity() {
        final Endpoint first = Endpoint.of("localhost", 8080);
        final Endpoint second = Endpoint.of("localhost", 8080);
        assertThat(first).isEqualTo(second).isNotSameAs(second);

        final ActiveRequestTracker<Endpoint> tracker = ActiveRequestTracker.getOrCreate(first);
        assertThat(ActiveRequestTracker.getOrCreate(first)).isSameAs(tracker);
        assertThat(ActiveRequestTracker.find(second)).isNull();
        assertThat(ActiveRequestTracker.getOrCreate(second)).isNotSameAs(tracker);
    }

    @Test
    void activeRequests() {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        final ClientRequestContext normal = newContext(endpoint);
        final ClientRequestContext interrupted = newContext(endpoint);
        final ActiveRequestTracker<Endpoint> tracker = ActiveRequestTracker.getOrCreate(normal.endpointGroup());
        tracker.updateCandidates(ImmutableList.of(endpoint));

        assertThat(tracker.numActiveRequests(endpoint)).isZero();
        track(normal);
        assertThat(tracker.numActiveRequests(endpoint)).isOne();
        track(interrupted);
        assertThat(tracker.numActiveRequests(endpoint)).isEqualTo(2);

        normal.logBuilder().endResponse();
        await().untilAsserted(() -> assertThat(tracker.numActiveRequests(endpoint)).isOne());
        interrupted.logBuilder().endResponse(ClosedSessionException.get());
        await().untilAsserted(() -> assertThat(tracker.numActiveRequests(endpoint)).isZero());
    }

    @Test
    void carriesOverCountersForRemainingCandidates() {
        final Endpoint endpoint = Endpoint.of("localhost", 8080);
        final ClientRequestContext ctx = newContext(endpoint);
        final ActiveRequestTracker<Endpoint> tracker = ActiveRequestTracker.getOrCreate(ctx.endpointGroup());
        tracker.updateCandidates(ImmutableList.of(endpoint));
        track(ctx);

        final Endpoint refreshed = endpoint.withWeight(2000);
        tracker.updateCandidates(ImmutableList.of(refreshed));
        final AtomicInteger previous = tracker.counter(refreshed);
        assertThat(tracker.numActiveRequests(refreshed)).isOne();

        tracker.updateCandidates(ImmutableList.of());
        tracker.updateCandidates(ImmutableList.of(refreshed));
        assertThat(tracker.numActiveRequests(refreshed)).isZero();

        ctx.logBuilder().endResponse();
        await().untilAsserted(() -> assertThat(previous.get()).isZero());
        assertThat(tracker.numActiveRequests(refreshed)).isZero();
    }

    @Test
    void derivedAttemptUsesItsOwnEndpointAndLog() {
        final Endpoint first = Endpoint.of("localhost", 8080);
        final Endpoint retry = Endpoint.of("localhost", 8081);
        final ClientRequestContext parent = newContext(first);
        final ActiveRequestTracker<Endpoint> tracker = ActiveRequestTracker.getOrCreate(parent.endpointGroup());
        tracker.updateCandidates(ImmutableList.of(first, retry));

        final ClientRequestContext attempt = parent.newDerivedContext(
                parent.options().requestIdGenerator().get(), parent.request(), null, retry);
        final ClientRequestContextExtension attemptExtension = attempt.as(ClientRequestContextExtension.class);
        assertThat(attemptExtension).isNotNull();
        attemptExtension.trackActiveRequest();

        assertThat(tracker.numActiveRequests(first)).isZero();
        assertThat(tracker.numActiveRequests(retry)).isOne();

        attempt.logBuilder().endResponse();
        await().untilAsserted(() -> assertThat(tracker.numActiveRequests(retry)).isZero());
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
}
