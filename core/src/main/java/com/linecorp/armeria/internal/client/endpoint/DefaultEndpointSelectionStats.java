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
import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledFuture;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.MoreObjects;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.MapMaker;
import com.google.common.collect.Sets;
import com.google.errorprone.annotations.concurrent.GuardedBy;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.endpoint.EndpointGroup;
import com.linecorp.armeria.client.endpoint.EndpointSelectionStats;
import com.linecorp.armeria.common.CommonPools;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.logging.RequestLogAccess;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.util.ListenableAsyncCloseable;
import com.linecorp.armeria.common.util.SafeCloseable;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.noop.NoopMeter;

public final class DefaultEndpointSelectionStats implements EndpointSelectionStats {

    private static final Logger logger = LoggerFactory.getLogger(DefaultEndpointSelectionStats.class);

    @VisibleForTesting
    static final long RETENTION_NANOS = HOURS.toNanos(1);

    // Entries store endpoint addresses so the value cannot retain the weak group key.
    private static final ConcurrentMap<EndpointGroup, DefaultEndpointSelectionStats> groupStats =
            new MapMaker().weakKeys().makeMap();

    public static DefaultEndpointSelectionStats of(EndpointGroup group) {
        final DefaultEndpointSelectionStats stats =
                groupStats.computeIfAbsent(group, unused -> new DefaultEndpointSelectionStats());
        if (!stats.initialized) {
            stats.initialize(group);
        }
        return stats;
    }

    private volatile boolean initialized;
    private final Map<EndpointKey, Entry> entries = new ConcurrentHashMap<>();
    @GuardedBy("this")
    private Set<EndpointKey> candidates = ImmutableSet.of();
    @GuardedBy("this")
    private final List<Binding> bindings = new ArrayList<>();
    @GuardedBy("this")
    @Nullable
    private ScheduledFuture<?> cleanupFuture;
    @GuardedBy("this")
    private boolean closed;

    private DefaultEndpointSelectionStats() {}

    private synchronized void initialize(EndpointGroup group) {
        if (initialized) {
            return;
        }
        if (EndpointGroup.isUndefined(group)) {
            initialized = true;
            return;
        }
        final Consumer<List<Endpoint>> listener = unused -> updateCandidates(group);
        group.addListener(listener);
        try {
            updateCandidates(group);
        } catch (RuntimeException | Error cause) {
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
        initialized = true;
    }

    @Override
    public int numActiveRequests(Endpoint endpoint) {
        final Entry entry = entries.get(new EndpointKey(requireNonNull(endpoint, "endpoint")));
        return entry != null ? entry.active : 0;
    }

    @Override
    public long numCompletedRequests(Endpoint endpoint) {
        final Entry entry = entries.get(new EndpointKey(requireNonNull(endpoint, "endpoint")));
        return entry != null ? entry.completed : 0;
    }

    @Override
    public synchronized SafeCloseable bindTo(MeterRegistry registry, MeterIdPrefix idPrefix) {
        requireNonNull(registry, "registry");
        requireNonNull(idPrefix, "idPrefix");
        if (closed) {
            throw new IllegalStateException("endpoint group is closed");
        }

        for (Binding binding : bindings) {
            if (binding.registry == registry && binding.idPrefix.equals(idPrefix)) {
                binding.register(entries, false);
                return binding;
            }
        }

        for (EndpointKey key : candidates) {
            entries.computeIfAbsent(key, unused -> new Entry());
        }

        final Binding binding = new Binding(registry, idPrefix);
        try {
            binding.register(entries, true);
        } catch (RuntimeException | Error cause) {
            binding.removeMeters();
            throw cause;
        }
        bindings.add(binding);
        return binding;
    }

    public void recordRequest(Endpoint endpoint, RequestLogAccess log) {
        final EndpointKey key = new EndpointKey(endpoint);
        final Entry entry;
        synchronized (this) {
            if (closed) {
                return;
            }

            final long now = System.nanoTime();
            Entry previous = entries.get(key);
            if (previous != null && previous.isRemovable(now)) {
                removeEntry(key);
                previous = null;
            }
            if (previous == null) {
                entry = new Entry();
                if (!candidates.contains(key)) {
                    entry.retire(now);
                    scheduleCleanup(RETENTION_NANOS);
                }
                entries.put(key, entry);
                for (Binding binding : bindings) {
                    binding.register(ImmutableMap.of(key, entry), false);
                }
            } else {
                entry = previous;
            }
            entry.active++;
        }
        log.whenComplete().thenRun(() -> completeRequest(key, entry));
    }

    private synchronized void completeRequest(EndpointKey key, Entry entry) {
        entry.completed++;
        entry.active--;
        if (!closed && entry.isRemovable(System.nanoTime())) {
            removeEntry(key);
        }
    }

    private synchronized void updateCandidates(EndpointGroup group) {
        if (closed) {
            return;
        }

        final Set<EndpointKey> candidates = new HashSet<>();
        for (Endpoint endpoint : group.endpoints()) {
            candidates.add(new EndpointKey(endpoint));
        }
        this.candidates = candidates;

        final long now = System.nanoTime();
        for (Iterator<Map.Entry<EndpointKey, Entry>> it = entries.entrySet().iterator(); it.hasNext();) {
            final Map.Entry<EndpointKey, Entry> mapEntry = it.next();
            final EndpointKey key = mapEntry.getKey();
            final Entry entry = mapEntry.getValue();
            if (entry.isRemovable(now)) {
                it.remove();
                removeMeters(key);
            } else if (candidates.contains(key)) {
                entry.retired = false;
            } else if (!entry.retired) {
                entry.retire(now);
                scheduleCleanup(RETENTION_NANOS);
            }
        }

        if (!bindings.isEmpty()) {
            for (EndpointKey key : candidates) {
                entries.computeIfAbsent(key, unused -> new Entry());
            }
            for (Binding binding : bindings) {
                binding.register(entries, false);
            }
        }
    }

    @GuardedBy("this")
    private void scheduleCleanup(long delayNanos) {
        if (cleanupFuture == null) {
            cleanupFuture = CommonPools.blockingTaskExecutor().schedule(
                    this::cleanUp, delayNanos, NANOSECONDS);
        }
    }

    private synchronized void cleanUp() {
        cleanupFuture = null;
        if (!closed) {
            final long nextDelay = removeExpiredEntries(System.nanoTime());
            if (nextDelay != Long.MAX_VALUE) {
                scheduleCleanup(nextDelay);
            }
        }
    }

    @VisibleForTesting
    synchronized long removeExpiredEntries(long now) {
        long nextDelay = Long.MAX_VALUE;
        for (Iterator<Map.Entry<EndpointKey, Entry>> it = entries.entrySet().iterator(); it.hasNext();) {
            final Map.Entry<EndpointKey, Entry> mapEntry = it.next();
            final Entry entry = mapEntry.getValue();
            if (!entry.retired) {
                continue;
            }

            final long delay = RETENTION_NANOS - (now - entry.retiredAt);
            if (delay > 0) {
                nextDelay = Math.min(nextDelay, delay);
            } else if (entry.active == 0) {
                it.remove();
                removeMeters(mapEntry.getKey());
            }
        }
        return nextDelay;
    }

    @GuardedBy("this")
    private void removeEntry(EndpointKey key) {
        entries.remove(key);
        removeMeters(key);
    }

    @GuardedBy("this")
    private void removeMeters(EndpointKey key) {
        for (Binding binding : bindings) {
            binding.remove(key);
        }
    }

    private synchronized void close() {
        closed = true;
        final ScheduledFuture<?> cleanupFuture = this.cleanupFuture;
        if (cleanupFuture != null) {
            cleanupFuture.cancel(false);
            this.cleanupFuture = null;
        }
        for (Binding binding : bindings) {
            binding.removeMeters();
        }
        bindings.clear();
        entries.clear();
        candidates = ImmutableSet.of();
    }

    private static final class Entry {
        private volatile int active;
        private volatile long completed;
        private boolean retired;
        private long retiredAt;

        void retire(long now) {
            retired = true;
            retiredAt = now;
        }

        boolean isRemovable(long now) {
            return retired && active == 0 && now - retiredAt >= RETENTION_NANOS;
        }
    }

    private static final class EndpointKey {
        private final String authority;
        private final String ip;

        EndpointKey(Endpoint endpoint) {
            authority = endpoint.authority();
            ip = MoreObjects.firstNonNull(endpoint.ipAddr(), "");
        }

        @Override
        public int hashCode() {
            return 31 * authority.hashCode() + ip.hashCode();
        }

        @Override
        public boolean equals(@Nullable Object obj) {
            if (!(obj instanceof EndpointKey)) {
                return false;
            }
            final EndpointKey that = (EndpointKey) obj;
            return authority.equals(that.authority) && ip.equals(that.ip);
        }
    }

    private final class Binding implements SafeCloseable {
        private final MeterRegistry registry;
        private final MeterIdPrefix idPrefix;
        private final Map<EndpointKey, List<Meter>> meters = new HashMap<>();

        Binding(MeterRegistry registry, MeterIdPrefix idPrefix) {
            this.registry = registry;
            this.idPrefix = idPrefix;
        }

        void register(Map<EndpointKey, Entry> newEntries, boolean failOnError) {
            if (newEntries.keySet().stream().allMatch(meters::containsKey)) {
                return;
            }

            synchronized (registry) {
                final Set<Meter> existingMeters = Sets.newIdentityHashSet();
                existingMeters.addAll(registry.getMeters());
                for (Map.Entry<EndpointKey, Entry> entry : newEntries.entrySet()) {
                    final EndpointKey key = entry.getKey();
                    if (meters.containsKey(key)) {
                        continue;
                    }
                    try {
                        register(key, entry.getValue(), existingMeters);
                    } catch (RuntimeException cause) {
                        if (failOnError) {
                            throw cause;
                        }
                        logger.warn("Failed to register endpoint request metrics for {}", key.authority, cause);
                    }
                }
            }
        }

        private void register(EndpointKey key, Entry entry, Set<Meter> existingMeters) {
            final List<Tag> tags = idPrefix.tags("authority", key.authority, "ip", key.ip);
            final Gauge active = Gauge.builder(idPrefix.name("active.requests"), entry, value -> value.active)
                                      .tags(tags)
                                      .register(registry);
            checkArgument(existingMeters.add(active), "Meter is already registered: %s", active.getId());
            try {
                final FunctionCounter completed =
                        FunctionCounter.builder(idPrefix.name("completed.requests"),
                                                entry, value -> value.completed)
                                       .tags(tags)
                                       .register(registry);
                checkArgument(existingMeters.add(completed), "Meter is already registered: %s",
                              completed.getId());
                meters.put(key, ImmutableList.of(active, completed));
            } catch (RuntimeException | Error cause) {
                removeMeter(active);
                throw cause;
            }
        }

        private void removeMeter(Meter meter) {
            if (!(meter instanceof NoopMeter)) {
                registry.remove(meter);
            }
        }

        void remove(EndpointKey key) {
            final List<Meter> removed = meters.remove(key);
            if (removed != null) {
                removed.forEach(this::removeMeter);
            }
        }

        void removeMeters() {
            meters.values().forEach(list -> list.forEach(this::removeMeter));
            meters.clear();
        }

        @Override
        public void close() {
            synchronized (DefaultEndpointSelectionStats.this) {
                if (bindings.remove(this)) {
                    removeMeters();
                }
            }
        }
    }
}
