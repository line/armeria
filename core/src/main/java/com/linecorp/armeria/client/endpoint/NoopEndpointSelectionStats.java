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

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.common.metric.CloseableMeterBinder;
import com.linecorp.armeria.common.metric.MeterIdPrefix;

import io.micrometer.core.instrument.Tag;

enum NoopEndpointSelectionStats implements EndpointSelectionStats {

    INSTANCE;

    @Override
    public int numActiveSelections(Endpoint endpoint) {
        throw new UnsupportedOperationException("Endpoint selection stats are disabled");
    }

    @Override
    public long numTotalSelections(Endpoint endpoint) {
        throw new UnsupportedOperationException("Endpoint selection stats are disabled");
    }

    @Override
    public CloseableMeterBinder newMeterBinder(MeterIdPrefix idPrefix,
                                              Function<Endpoint, List<Tag>> tagCustomizer) {
        throw new UnsupportedOperationException("Endpoint selection stats are disabled");
    }
}
