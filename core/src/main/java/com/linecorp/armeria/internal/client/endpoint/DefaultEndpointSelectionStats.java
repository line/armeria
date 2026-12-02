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

package com.linecorp.armeria.internal.client.endpoint;

import static java.util.Objects.requireNonNull;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import com.google.errorprone.annotations.concurrent.GuardedBy;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.endpoint.EndpointGroup;
import com.linecorp.armeria.common.util.ListenableAsyncCloseable;

final class DefaultEndpointSelectionStats extends AbstractEndpointSelectionStats {

    private final Map<Endpoint, RequestCounts> entries = new ConcurrentHashMap<>();
    private volatile boolean closed;

    DefaultEndpointSelectionStats(EndpointGroup group) {
        requireNonNull(group, "group");
        final Consumer<List<Endpoint>> listener = unused -> updateCandidates(group);
        group.addListener(listener);
        try {
            updateCandidates(group);
        } catch (Throwable cause) {
            group.removeListener(listener);
            throw cause;
        }
        if (group instanceof ListenableAsyncCloseable) {
            ((ListenableAsyncCloseable) group).whenClosed().whenComplete((unused, cause) -> {
                try {
                    group.removeListener(listener);
                } finally {
                    close();
                }
            });
        }
    }

    @Override
    public int numActiveSelections(Endpoint endpoint) {
        requireNonNull(endpoint, "endpoint");
        final RequestCounts counts = entries.get(endpoint);
        return counts != null ? counts.active() : 0;
    }

    @Override
    public long numTotalSelections(Endpoint endpoint) {
        requireNonNull(endpoint, "endpoint");
        final RequestCounts counts = entries.get(endpoint);
        return counts != null ? counts.total() : 0;
    }

    @Override
    @GuardedBy("this")
    Map<Endpoint, RequestCounts> endpointsForMeters() {
        if (closed) {
            throw new IllegalStateException("endpoint group is closed");
        }
        return entries;
    }

    @Override
    public boolean increase(Endpoint endpoint) {
        if (closed) {
            return false;
        }

        final RequestCounts counts = entries.get(endpoint);
        if (counts == null) {
            return false;
        }
        counts.increase();
        return true;
    }

    @Override
    public void decrease(Endpoint endpoint) {
        final RequestCounts counts = entries.get(endpoint);
        if (counts != null) {
            counts.decrease();
        }
    }

    private synchronized void updateCandidates(EndpointGroup group) {
        if (closed) {
            return;
        }

        final Map<Endpoint, RequestCounts> candidates = new HashMap<>();
        for (Endpoint endpoint : group.endpoints()) {
            candidates.put(endpoint, entries.computeIfAbsent(endpoint, unused -> new RequestCounts()));
        }
        registerMeters(candidates);
    }

    private synchronized void close() {
        closed = true;
        removeAllMeters();
        entries.clear();
    }
}
