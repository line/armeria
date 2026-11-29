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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static java.util.Objects.requireNonNull;

import java.time.Duration;

import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.util.Ticker;

/**
 * Controls server-side concurrency using an AIMD algorithm.
 *
 * <p>Response latency is currently used as the overload signal. Healthy response latency increases the
 * concurrency limit by one after each measurement window, while latency above the target halves it.
 * Rejected requests do not adjust the limit. Requests that arrive when capacity is exhausted are rejected
 * immediately; this controller has no waiting queue.
 *
 * <p>A measurement window can include completed requests that started under different concurrency limits;
 * successful completed-response latency is the only latency signal. Failures immediately halve the limit,
 * reset the partial latency window and do not contribute latency samples.
 */
final class AdaptiveConcurrencyController {

    private final int minConcurrency;
    private final int maxConcurrency;
    private final long targetLatencyNanos;
    private final int adjustmentWindowSize;
    private final Ticker ticker;

    private int currentLimit;
    private int numActiveRequests;
    private long numRejectedRequests;
    private int numLatencySamples;
    private long averageLatencyNanos;

    AdaptiveConcurrencyController(int minConcurrency, int maxConcurrency, int initialConcurrency,
                                  Duration targetLatency, int adjustmentWindowSize) {
        this(minConcurrency, maxConcurrency, initialConcurrency, targetLatency, adjustmentWindowSize,
             Ticker.systemTicker());
    }

    AdaptiveConcurrencyController(int minConcurrency, int maxConcurrency, int initialConcurrency,
                                  Duration targetLatency, int adjustmentWindowSize, Ticker ticker) {
        checkArgument(minConcurrency > 0,
                      "minConcurrency: %s (expected: > 0)", minConcurrency);
        checkArgument(maxConcurrency >= minConcurrency,
                      "maxConcurrency: %s (expected: >= minConcurrency)", maxConcurrency);
        checkArgument(initialConcurrency >= minConcurrency && initialConcurrency <= maxConcurrency,
                      "initialConcurrency: %s (expected: between %s and %s)",
                      initialConcurrency, minConcurrency, maxConcurrency);
        requireNonNull(targetLatency, "targetLatency");
        checkArgument(!targetLatency.isNegative() && !targetLatency.isZero(),
                      "targetLatency: %s (expected: > 0)", targetLatency);
        checkArgument(adjustmentWindowSize > 0,
                      "adjustmentWindowSize: %s (expected: > 0)", adjustmentWindowSize);

        this.minConcurrency = minConcurrency;
        this.maxConcurrency = maxConcurrency;
        currentLimit = initialConcurrency;
        final long targetLatencyNanos;
        try {
            targetLatencyNanos = targetLatency.toNanos();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("targetLatency is too large", e);
        }
        this.targetLatencyNanos = targetLatencyNanos;
        this.adjustmentWindowSize = adjustmentWindowSize;
        this.ticker = requireNonNull(ticker, "ticker");
    }

    /**
     * Atomically reserves a slot if the current limit has remaining capacity.
     *
     * @return an idempotent closeable permit, or {@code null} if the request should be rejected
     */
    @Nullable
    synchronized AdaptiveConcurrencyPermit tryAcquire() {
        if (numActiveRequests >= currentLimit) {
            numRejectedRequests++;
            return null;
        }

        final long acquiredNanos = ticker.read();
        numActiveRequests++;
        return new Permit(acquiredNanos);
    }

    synchronized int currentLimit() {
        return currentLimit;
    }

    synchronized int numActiveRequests() {
        return numActiveRequests;
    }

    synchronized long numRejectedRequests() {
        return numRejectedRequests;
    }

    private synchronized void release(long latencyNanos, boolean failed) {
        checkArgument(latencyNanos >= 0,
                      "latencyNanos: %s (expected: >= 0)", latencyNanos);
        checkState(numActiveRequests > 0, "No active requests to release");
        numActiveRequests--;

        if (failed) {
            currentLimit = Math.max(minConcurrency, currentLimit / 2);
            numLatencySamples = 0;
            averageLatencyNanos = 0;
            return;
        }

        numLatencySamples++;
        if (numLatencySamples == 1) {
            averageLatencyNanos = latencyNanos;
        } else {
            averageLatencyNanos = (long) (
                    averageLatencyNanos +
                    ((double) latencyNanos - averageLatencyNanos) / numLatencySamples);
        }

        if (numLatencySamples == adjustmentWindowSize) {
            adjustLimit(averageLatencyNanos);
            numLatencySamples = 0;
            averageLatencyNanos = 0;
        }
    }

    private void adjustLimit(long averageLatencyNanos) {
        if (averageLatencyNanos > targetLatencyNanos) {
            currentLimit = Math.max(minConcurrency, currentLimit / 2);
        } else if (currentLimit < maxConcurrency) {
            currentLimit++;
        }
    }

    private final class Permit implements AdaptiveConcurrencyPermit {
        private final long acquiredNanos;
        private boolean closed;

        Permit(long acquiredNanos) {
            this.acquiredNanos = acquiredNanos;
        }

        @Override
        public void close() {
            close(false);
        }

        @Override
        public synchronized void close(boolean failed) {
            if (closed) {
                return;
            }
            final long elapsedNanos = ticker.read() - acquiredNanos;
            release(elapsedNanos, failed);
            closed = true;
        }
    }
}
