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

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.common.base.MoreObjects;
import com.google.common.collect.MapMaker;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.endpoint.EndpointGroup;
import com.linecorp.armeria.common.annotation.Nullable;

public final class ActiveRequestTracker<T> {

    // Selectors retain their tracker. The map must not retain the group, even if a tracked endpoint
    // holds a reference to it.
    private static final ConcurrentMap<EndpointGroup, ActiveRequestTracker<Endpoint>> trackers =
            new MapMaker().weakKeys().weakValues().makeMap();

    private final Map<T, AtomicInteger> activeRequests = new ConcurrentHashMap<>();

    public static ActiveRequestTracker<Endpoint> getOrCreate(EndpointGroup group) {
        return trackers.computeIfAbsent(group, unused -> new ActiveRequestTracker<>());
    }

    @Nullable
    public static ActiveRequestTracker<Endpoint> find(EndpointGroup group) {
        return trackers.get(group);
    }

    public void updateCandidates(List<T> candidates) {
        activeRequests.keySet().retainAll(new HashSet<>(candidates));
        for (T candidate : candidates) {
            activeRequests.computeIfAbsent(candidate, unused -> new AtomicInteger());
        }
    }

    @Nullable
    public AtomicInteger counter(T candidate) {
        return activeRequests.get(candidate);
    }

    public int numActiveRequests(T endpoint) {
        final AtomicInteger count = activeRequests.get(endpoint);
        return count != null ? count.get() : 0;
    }

    @Override
    public String toString() {
        return MoreObjects.toStringHelper(this)
                .add("activeRequests", activeRequests)
                .toString();
    }
}
