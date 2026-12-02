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

import com.google.errorprone.annotations.concurrent.GuardedBy;

import com.linecorp.armeria.client.Endpoint;

final class StaticEndpointSelectionStats extends AbstractEndpointSelectionStats {

    private final Map<Endpoint, RequestCounts> entries = new HashMap<>();

    StaticEndpointSelectionStats(List<Endpoint> endpoints) {
        for (Endpoint endpoint : endpoints) {
            entries.computeIfAbsent(endpoint, unused -> new RequestCounts());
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
    public boolean increase(Endpoint endpoint) {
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
        assert counts != null;
        counts.decrease();
    }

    @Override
    @GuardedBy("this")
    Map<Endpoint, RequestCounts> endpointsForMeters() {
        return entries;
    }
}
