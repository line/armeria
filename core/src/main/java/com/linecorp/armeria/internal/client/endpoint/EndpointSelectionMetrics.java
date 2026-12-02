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

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.Objects.requireNonNull;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.Sets;
import com.google.errorprone.annotations.concurrent.GuardedBy;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.common.metric.CloseableMeterBinder;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.internal.client.endpoint.AbstractEndpointSelectionStats.RequestCounts;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.noop.NoopMeter;

final class EndpointSelectionMetrics implements CloseableMeterBinder {

    private static final Logger logger = LoggerFactory.getLogger(EndpointSelectionMetrics.class);

    private final AbstractEndpointSelectionStats stats;
    private final MeterIdPrefix idPrefix;
    private final Function<Endpoint, List<Tag>> tagCustomizer;
    @GuardedBy("stats")
    private final Map<MeterRegistry, Binding> bindings = new IdentityHashMap<>();

    EndpointSelectionMetrics(AbstractEndpointSelectionStats stats, MeterIdPrefix idPrefix,
                             Function<Endpoint, List<Tag>> tagCustomizer) {
        this.stats = stats;
        this.idPrefix = requireNonNull(idPrefix, "idPrefix");
        this.tagCustomizer = requireNonNull(tagCustomizer, "tagCustomizer");
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        requireNonNull(registry, "registry");
        synchronized (stats) {
            final Map<Endpoint, RequestCounts> endpoints = stats.endpointsForMeters();
            final Binding existing = bindings.get(registry);
            if (existing != null) {
                existing.register(endpoints, false);
                return;
            }

            final Binding binding = new Binding(registry);
            try {
                binding.register(endpoints, true);
            } catch (Throwable cause) {
                binding.removeMeters();
                throw cause;
            }
            if (bindings.isEmpty()) {
                stats.addMeterBinder(this);
            }
            bindings.put(registry, binding);
        }
    }

    @Override
    public void close() {
        synchronized (stats) {
            stats.removeMeterBinder(this);
            removeMeters();
        }
    }

    void register(Map<Endpoint, RequestCounts> entries) {
        synchronized (stats) {
            for (Binding binding : bindings.values()) {
                binding.register(entries, false);
            }
        }
    }

    void removeMeters() {
        synchronized (stats) {
            for (Binding binding : bindings.values()) {
                binding.removeMeters();
            }
            bindings.clear();
        }
    }

    private final class Binding {
        private final MeterRegistry registry;
        private final Set<Endpoint> registeredEndpoints = new HashSet<>();
        private final Map<Tags, EndpointMeters> meters = new HashMap<>();

        Binding(MeterRegistry registry) {
            this.registry = registry;
        }

        void register(Map<Endpoint, RequestCounts> entries, boolean failOnError) {
            if (registeredEndpoints.containsAll(entries.keySet())) {
                return;
            }

            synchronized (registry) {
                final Set<Meter> existingMeters = Sets.newIdentityHashSet();
                existingMeters.addAll(registry.getMeters());
                for (Map.Entry<Endpoint, RequestCounts> entry : entries.entrySet()) {
                    final Endpoint endpoint = entry.getKey();
                    if (registeredEndpoints.contains(endpoint)) {
                        continue;
                    }
                    try {
                        register(endpoint, entry.getValue(), existingMeters);
                    } catch (RuntimeException cause) {
                        if (failOnError) {
                            throw cause;
                        }
                        logger.warn("Failed to register endpoint request metrics for {}", endpoint.authority(),
                                    cause);
                    }
                }
            }
        }

        private void register(Endpoint endpoint, RequestCounts counts, Set<Meter> existingMeters) {
            final List<Tag> endpointTags = requireNonNull(tagCustomizer.apply(endpoint),
                                                         "tagCustomizer returned null");
            final Tags tags = Tags.of(idPrefix.tags(endpointTags));
            final EndpointMeters endpointMeters = meters.get(tags);
            if (endpointMeters != null) {
                endpointMeters.counts.add(counts);
            } else {
                meters.put(tags, newMeters(tags, counts, existingMeters));
            }
            registeredEndpoints.add(endpoint);
        }

        private EndpointMeters newMeters(Tags tags, RequestCounts counts, Set<Meter> existingMeters) {
            final List<RequestCounts> selections = new CopyOnWriteArrayList<>();
            selections.add(counts);
            final Gauge active =
                    Gauge.builder(idPrefix.name("endpoint.active.selections"), selections,
                                  values -> values.stream().mapToDouble(RequestCounts::active).sum())
                         .tags(tags)
                         .register(registry);
            checkArgument(existingMeters.add(active), "Meter is already registered: %s", active.getId());
            try {
                final FunctionCounter total =
                        FunctionCounter.builder(idPrefix.name("endpoint.total.selections"), selections,
                                                values -> values.stream()
                                                                .mapToDouble(RequestCounts::total).sum())
                                       .tags(tags)
                                       .register(registry);
                checkArgument(existingMeters.add(total), "Meter is already registered: %s", total.getId());
                return new EndpointMeters(active, total, selections);
            } catch (Throwable cause) {
                removeMeter(active);
                throw cause;
            }
        }

        private void removeMeter(Meter meter) {
            if (!(meter instanceof NoopMeter)) {
                registry.remove(meter);
            }
        }

        void removeMeters() {
            for (EndpointMeters endpointMeters : meters.values()) {
                removeMeter(endpointMeters.active);
                removeMeter(endpointMeters.total);
            }
            meters.clear();
            registeredEndpoints.clear();
        }
    }

    private static final class EndpointMeters {
        private final Gauge active;
        private final FunctionCounter total;
        private final List<RequestCounts> counts;

        EndpointMeters(Gauge active, FunctionCounter total, List<RequestCounts> counts) {
            this.active = active;
            this.total = total;
            this.counts = counts;
        }
    }
}
