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

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.common.collect.ImmutableMap;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.common.annotation.Nullable;

final class StaticEndpointSelectionStats extends AbstractEndpointSelectionStats {

    private final Map<Endpoint, RequestCounts> entries;

    StaticEndpointSelectionStats(List<Endpoint> endpoints) {
        final Map<Endpoint, RequestCounts> entries = new HashMap<>();
        for (Endpoint endpoint : endpoints) {
            entries.computeIfAbsent(endpoint, unused -> new RequestCounts());
        }
        this.entries = ImmutableMap.copyOf(entries);
    }

    @Override
    public void updateCandidates() {}

    @Nullable
    @Override
    RequestCounts counts(Endpoint endpoint) {
        return entries.get(endpoint);
    }
}
