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

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.internal.client.endpoint.AbstractEndpointSelectionStats;

/**
 * Live statistics for the request attempts made through an {@link EndpointGroup}.
 */
@UnstableApi
public interface EndpointSelectionStats {

    /**
     * Creates statistics for an {@link EndpointGroup} whose endpoint methods are ready to use.
     * Custom groups must notify listeners of their initial endpoints and subsequent changes.
     * Store the returned instance and return it from {@link EndpointGroup#selectionStats()}.
     */
    static EndpointSelectionStats of(EndpointGroup group) {
        return AbstractEndpointSelectionStats.of(group);
    }

    /**
     * Returns disabled statistics whose query methods throw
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
     * Counts reset if the endpoint is removed from the group.
     */
    long numTotalSelections(Endpoint endpoint);
}
