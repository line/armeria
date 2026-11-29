/*
 * Copyright 2026 LINE Corporation
 *
 * LINE Corporation licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.linecorp.armeria.server.throttling;

import static com.google.common.base.Preconditions.checkState;
import static java.util.Objects.requireNonNull;

import java.time.Duration;
import java.util.function.Function;

import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.metric.MeterIdPrefixFunction;
import com.linecorp.armeria.server.HttpService;

/**
 * Builds a new {@link AdaptiveConcurrencyLimitingService}.
 */
@UnstableApi
public final class AdaptiveConcurrencyLimitingServiceBuilder {

    private int minConcurrency;
    private int maxConcurrency;
    private int initialConcurrency;
    @Nullable
    private Duration targetLatency;
    private int adjustmentWindowSize;
    @Nullable
    private MeterIdPrefixFunction meterIdPrefixFunction;

    AdaptiveConcurrencyLimitingServiceBuilder() {}

    /**
     * Sets the minimum concurrency limit.
     */
    public AdaptiveConcurrencyLimitingServiceBuilder minConcurrency(int minConcurrency) {
        this.minConcurrency = minConcurrency;
        return this;
    }

    /**
     * Sets the maximum concurrency limit.
     */
    public AdaptiveConcurrencyLimitingServiceBuilder maxConcurrency(int maxConcurrency) {
        this.maxConcurrency = maxConcurrency;
        return this;
    }

    /**
     * Sets the initial concurrency limit.
     */
    public AdaptiveConcurrencyLimitingServiceBuilder initialConcurrency(int initialConcurrency) {
        this.initialConcurrency = initialConcurrency;
        return this;
    }

    /**
     * Sets the target response latency.
     */
    public AdaptiveConcurrencyLimitingServiceBuilder targetLatency(Duration targetLatency) {
        this.targetLatency = requireNonNull(targetLatency, "targetLatency");
        return this;
    }

    /**
     * Sets the number of completed requests used for each adjustment.
     */
    public AdaptiveConcurrencyLimitingServiceBuilder adjustmentWindowSize(int adjustmentWindowSize) {
        this.adjustmentWindowSize = adjustmentWindowSize;
        return this;
    }

    /**
     * Sets the function which generates the metric name prefix and tags.
     */
    public AdaptiveConcurrencyLimitingServiceBuilder meterIdPrefixFunction(
            MeterIdPrefixFunction meterIdPrefixFunction) {
        this.meterIdPrefixFunction = requireNonNull(meterIdPrefixFunction, "meterIdPrefixFunction");
        return this;
    }

    /**
     * Builds a new adaptive concurrency-limiting service.
     */
    public AdaptiveConcurrencyLimitingService build(HttpService delegate) {
        checkState(minConcurrency > 0, "minConcurrency must be configured");
        checkState(maxConcurrency > 0, "maxConcurrency must be configured");
        checkState(initialConcurrency > 0, "initialConcurrency must be configured");
        checkState(adjustmentWindowSize > 0, "adjustmentWindowSize must be configured");
        checkState(targetLatency != null, "targetLatency must be configured");

        final Duration targetLatency = this.targetLatency;
        return new AdaptiveConcurrencyLimitingService(
                requireNonNull(delegate, "delegate"),
                new AdaptiveConcurrencyController(
                        minConcurrency, maxConcurrency, initialConcurrency,
                        targetLatency, adjustmentWindowSize),
                meterIdPrefixFunction);
    }

    /**
     * Returns a newly-created decorator based on the properties of this builder.
     */
    public Function<? super HttpService, AdaptiveConcurrencyLimitingService> newDecorator() {
        return this::build;
    }
}
