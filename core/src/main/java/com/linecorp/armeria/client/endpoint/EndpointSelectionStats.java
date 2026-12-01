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
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.util.SafeCloseable;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Live statistics for the request attempts made through an {@link EndpointGroup}.
 */
@UnstableApi
public interface EndpointSelectionStats {

    /**
     * Returns the number of in-flight request attempts for the specified {@link Endpoint}.
     * An attempt stays active until its request log completes.
     */
    int numActiveRequests(Endpoint endpoint);

    /**
     * Returns the number of request attempts that have completed for the specified {@link Endpoint},
     * including attempts that failed or were cancelled. An endpoint's count is retained for one hour
     * after removal from the group, or until its last attempt completes if that happens later.
     * Closing a dynamic group discards its statistics.
     */
    long numCompletedRequests(Endpoint endpoint);

    /**
     * Registers an {@code active.requests} gauge and a {@code completed.requests} counter per endpoint.
     * Each meter has {@code authority} and {@code ip} tags. The supplied {@link MeterIdPrefix} must
     * identify this group uniquely within the registry.
     * The returned handle removes the meters when closed. Binding again with the same registry and
     * prefix returns the existing handle.
     */
    SafeCloseable bindTo(MeterRegistry registry, MeterIdPrefix idPrefix);
}
