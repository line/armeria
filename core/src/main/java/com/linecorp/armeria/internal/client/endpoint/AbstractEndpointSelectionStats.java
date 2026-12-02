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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import com.google.errorprone.annotations.concurrent.GuardedBy;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.endpoint.EndpointGroup;
import com.linecorp.armeria.client.endpoint.EndpointSelectionStats;
import com.linecorp.armeria.common.metric.CloseableMeterBinder;
import com.linecorp.armeria.common.metric.MeterIdPrefix;

import io.micrometer.core.instrument.Tag;

public abstract class AbstractEndpointSelectionStats implements EndpointSelectionStats {

    public static EndpointSelectionStats of(EndpointGroup group) {
        if (group instanceof Endpoint || group instanceof StaticEndpointGroup) {
            return new StaticEndpointSelectionStats(group.endpoints());
        }
        return new DefaultEndpointSelectionStats(group);
    }

    @GuardedBy("this")
    private final List<EndpointSelectionMetrics> meterBinders = new ArrayList<>();

    AbstractEndpointSelectionStats() {}

    public abstract boolean increase(Endpoint endpoint);

    public abstract void decrease(Endpoint endpoint);

    @Override
    public final CloseableMeterBinder newMeterBinder(MeterIdPrefix idPrefix,
                                                    Function<Endpoint, List<Tag>> tagCustomizer) {
        return new EndpointSelectionMetrics(this, idPrefix, tagCustomizer);
    }

    @GuardedBy("this")
    final void addMeterBinder(EndpointSelectionMetrics binder) {
        meterBinders.add(binder);
    }

    @GuardedBy("this")
    final void removeMeterBinder(EndpointSelectionMetrics binder) {
        meterBinders.remove(binder);
    }

    @GuardedBy("this")
    abstract Map<Endpoint, RequestCounts> endpointsForMeters();

    @GuardedBy("this")
    final void registerMeters(Map<Endpoint, RequestCounts> entries) {
        for (EndpointSelectionMetrics binder : meterBinders) {
            binder.register(entries);
        }
    }

    @GuardedBy("this")
    final void removeAllMeters() {
        for (EndpointSelectionMetrics binder : meterBinders) {
            binder.removeMeters();
        }
        meterBinders.clear();
    }

    static final class RequestCounts {
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicLong total = new AtomicLong();

        int active() {
            return active.get();
        }

        long total() {
            return total.get();
        }

        void increase() {
            total.incrementAndGet();
            active.incrementAndGet();
        }

        void decrease() {
            final int remaining = active.decrementAndGet();
            assert remaining >= 0;
        }
    }
}
