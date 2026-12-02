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

import java.util.function.ToIntFunction;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.common.loadbalancer.LoadBalancer;

enum P2CLeastRequestStrategy implements EndpointSelectionStrategy {

    INSTANCE;

    @Override
    public EndpointSelector newSelector(EndpointGroup endpointGroup) {
        final EndpointSelectionStats stats = endpointGroup.selectionStats();
        final ToIntFunction<Endpoint> numActiveSelections =
                stats == EndpointSelectionStats.noop() ? unused -> 0 : stats::numActiveSelections;
        return new DefaultEndpointSelector<>(endpointGroup, (oldLoadBalancer, candidates) ->
                LoadBalancer.ofP2CLeastRequest(candidates, numActiveSelections));
    }
}
