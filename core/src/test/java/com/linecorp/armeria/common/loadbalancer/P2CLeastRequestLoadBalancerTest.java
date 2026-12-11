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

package com.linecorp.armeria.common.loadbalancer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.internal.client.endpoint.AbstractEndpointSelectionStats;

class P2CLeastRequestLoadBalancerTest {

    private static final Object context = new Object();

    @Test
    void pick() {
        final Endpoint first = Endpoint.parse("localhost:1234");
        final Endpoint second = Endpoint.parse("localhost:2345");
        final AtomicInteger firstActiveRequests = new AtomicInteger();
        final LoadBalancer<Endpoint, Object> loadBalancer = LoadBalancer.ofP2CLeastRequest(
                ImmutableList.of(first, second),
                endpoint -> endpoint.equals(first) ? firstActiveRequests.get() : 1);

        // With two candidates, each pick compares both endpoints.
        assertThat(loadBalancer.pick(context)).isEqualTo(first);
        firstActiveRequests.set(2);
        assertThat(loadBalancer.pick(context)).isEqualTo(second);
    }

    @Test
    void picksIdleCandidateAfterUpdate() {
        final Endpoint busy = Endpoint.of("localhost", 1234);
        final Endpoint idle = Endpoint.of("localhost", 2345);
        final AbstractEndpointSelectionStats stats = (AbstractEndpointSelectionStats) busy.selectionStats();
        final LoadBalancer<Endpoint, Object> before =
                LoadBalancer.ofP2CLeastRequest(ImmutableList.of(busy), stats::numActiveSelections);
        assertThat(before.pick(context)).isEqualTo(busy);
        final Runnable completeSelection = stats.startSelection(busy);
        assertThat(completeSelection).isNotNull();

        final ImmutableList<Endpoint> updated = ImmutableList.of(busy.withWeight(2000), idle);
        final LoadBalancer<Endpoint, Object> after =
                LoadBalancer.ofP2CLeastRequest(updated, stats::numActiveSelections);
        assertThat(after.pick(context)).isEqualTo(idle);
        completeSelection.run();
    }

    @Test
    @Timeout(value = 5, threadMode = ThreadMode.SEPARATE_THREAD)
    void pickSingle() {
        final Endpoint endpoint = Endpoint.parse("localhost:1234");
        final LoadBalancer<Endpoint, Object> loadBalancer =
                LoadBalancer.ofP2CLeastRequest(ImmutableList.of(endpoint), unused -> 0);
        assertThat(loadBalancer.pick(context)).isEqualTo(endpoint);
    }

    @Test
    void pickEmpty() {
        final LoadBalancer<Endpoint, Object> loadBalancer =
                LoadBalancer.ofP2CLeastRequest(ImmutableList.of(), unused -> 0);
        assertThat(loadBalancer.pick(context)).isNull();
    }
}
