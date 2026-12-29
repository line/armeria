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

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.endpoint.EndpointGroup;
import com.linecorp.armeria.client.endpoint.EndpointSelectionStats;
import com.linecorp.armeria.common.annotation.Nullable;

public abstract class AbstractEndpointSelectionStats implements EndpointSelectionStats {

    public static AbstractEndpointSelectionStats of(EndpointGroup group) {
        if (group instanceof Endpoint || group instanceof StaticEndpointGroup) {
            return new StaticEndpointSelectionStats(group.endpoints());
        }
        return new DefaultEndpointSelectionStats(group);
    }

    AbstractEndpointSelectionStats() {}

    public abstract void updateCandidates();

    @Override
    public final int numActiveSelections(Endpoint endpoint) {
        final RequestCounts counts = counts(requireNonNull(endpoint, "endpoint"));
        return counts != null ? counts.active() : 0;
    }

    @Override
    public final long numTotalSelections(Endpoint endpoint) {
        final RequestCounts counts = counts(requireNonNull(endpoint, "endpoint"));
        return counts != null ? counts.total() : 0;
    }

    @Nullable
    public final Runnable startSelection(Endpoint endpoint) {
        final RequestCounts counts = counts(endpoint);
        if (counts == null) {
            return null;
        }
        counts.increase();
        return counts::decrease;
    }

    @Nullable
    abstract RequestCounts counts(Endpoint endpoint);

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
