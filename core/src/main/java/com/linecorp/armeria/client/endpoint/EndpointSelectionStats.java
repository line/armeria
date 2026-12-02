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

package com.linecorp.armeria.client.endpoint;

import java.util.List;
import java.util.function.Function;

import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.metric.CloseableMeterBinder;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.internal.client.endpoint.AbstractEndpointSelectionStats;

import io.micrometer.core.instrument.Tag;

/**
 * Live statistics for the request attempts made through an {@link EndpointGroup}.
 */
@UnstableApi
public interface EndpointSelectionStats {

    /**
     * Creates statistics for an {@link EndpointGroup} whose endpoint methods are ready to use.
     * Store the returned instance and return it from {@link EndpointGroup#selectionStats()}.
     */
    static EndpointSelectionStats of(EndpointGroup group) {
        return AbstractEndpointSelectionStats.of(group);
    }

    /**
     * Returns disabled statistics whose query and binding methods throw
     * {@link UnsupportedOperationException}.
     */
    static EndpointSelectionStats noop() {
        return NoopEndpointSelectionStats.INSTANCE;
    }

    /**
     * Returns the number of active selections for the specified {@link Endpoint}.
     * A selection is active from the start of its request attempt until its request log completes.
     */
    int numActiveSelections(Endpoint endpoint);

    /**
     * Returns the total number of request attempts started for the specified {@link Endpoint}.
     * Counts are kept for the lifetime of the group.
     */
    long numTotalSelections(Endpoint endpoint);

    /**
     * Returns a new {@link CloseableMeterBinder} that registers an {@code endpoint.active.selections}
     * gauge and a {@code endpoint.total.selections} counter for each endpoint.
     * Each meter has {@code authority} and {@code ip} tags. The supplied {@link MeterIdPrefix} must
     * identify this group uniquely within each registry. Closing the binder removes its meters.
     */
    default CloseableMeterBinder newMeterBinder(MeterIdPrefix idPrefix) {
        return newMeterBinder(idPrefix, endpoint -> {
            final String ipAddr = endpoint.ipAddr();
            return ImmutableList.of(Tag.of("authority", endpoint.authority()),
                                    Tag.of("ip", ipAddr != null ? ipAddr : ""));
        });
    }

    /**
     * Returns a new {@link CloseableMeterBinder} with tags provided by the specified function.
     * The function is called when an endpoint is first registered. Its tags are combined with the
     * {@link MeterIdPrefix} tags. Endpoints with the same tags contribute to the same gauge and counter.
     */
    CloseableMeterBinder newMeterBinder(MeterIdPrefix idPrefix, Function<Endpoint, List<Tag>> tagCustomizer);
}
