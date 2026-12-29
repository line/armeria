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

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import com.google.common.collect.ImmutableSet;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.endpoint.EndpointGroup;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.util.ListenableAsyncCloseable;

final class DefaultEndpointSelectionStats extends AbstractEndpointSelectionStats {

    private final EndpointGroup group;
    private final AtomicReference<Map<Endpoint, RequestCounts>> entries =
            new AtomicReference<>(Collections.emptyMap());

    DefaultEndpointSelectionStats(EndpointGroup group) {
        this.group = group;
        final Consumer<List<Endpoint>> listener = unused -> updateCandidates();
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

    @Nullable
    @Override
    RequestCounts counts(Endpoint endpoint) {
        final Map<Endpoint, RequestCounts> current = entries.get();
        return current != null ? current.get(endpoint) : null;
    }

    @Override
    public void updateCandidates() {
        for (;;) {
            final Map<Endpoint, RequestCounts> current = entries.get();
            if (current == null) {
                return;
            }
            final List<Endpoint> endpoints = group.endpoints();
            final Map<Endpoint, RequestCounts> updated = new HashMap<>(current);
            // Use a set to avoid scanning the endpoint list once per tracked endpoint.
            updated.keySet().retainAll(ImmutableSet.copyOf(endpoints));
            for (Endpoint endpoint : endpoints) {
                updated.computeIfAbsent(endpoint, unused -> new RequestCounts());
            }
            if (entries.compareAndSet(current, updated)) {
                return;
            }
        }
    }

    private void close() {
        entries.set(null);
    }
}
