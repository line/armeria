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

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.endpoint.EndpointGroup;
import com.linecorp.armeria.common.util.ListenableAsyncCloseable;

final class DefaultEndpointSelectionStats extends AbstractEndpointSelectionStats {

    private final Map<Endpoint, RequestCounts> entries = new ConcurrentHashMap<>();
    private volatile boolean closed;

    DefaultEndpointSelectionStats(EndpointGroup group) {
        final Consumer<List<Endpoint>> listener = this::updateCandidates;
        try {
            group.addListener(listener, true);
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
        return counts != null && !closed ? counts.active() : 0;
    }

    @Override
    public long numTotalSelections(Endpoint endpoint) {
        requireNonNull(endpoint, "endpoint");
        final RequestCounts counts = entries.get(endpoint);
        return counts != null && !closed ? counts.total() : 0;
    }

    @Override
    public boolean increase(Endpoint endpoint) {
        final RequestCounts counts = entries.get(endpoint);
        if (counts == null || closed) {
            return false;
        }
        counts.increase();
        return true;
    }

    @Override
    public void decrease(Endpoint endpoint) {
        final RequestCounts counts = entries.get(endpoint);
        if (counts != null && !closed) {
            counts.decrease();
        }
    }

    @Override
    public void updateCandidates(List<Endpoint> endpoints) {
        if (closed) {
            return;
        }

        try {
            for (Endpoint endpoint : endpoints) {
                entries.computeIfAbsent(endpoint, unused -> new RequestCounts());
            }
        } finally {
            // Close may have cleared the entries while this update was still adding endpoints.
            if (closed) {
                entries.clear();
            }
        }
    }

    private void close() {
        closed = true;
        entries.clear();
    }
}
