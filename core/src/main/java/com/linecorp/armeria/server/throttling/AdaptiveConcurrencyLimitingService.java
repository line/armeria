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

import static java.util.Objects.requireNonNull;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import com.linecorp.armeria.common.ExchangeType;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.logging.RequestOnlyLog;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.metric.MeterIdPrefixFunction;
import com.linecorp.armeria.server.HttpService;
import com.linecorp.armeria.server.RoutingContext;
import com.linecorp.armeria.server.ServiceOptions;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.server.SimpleDecoratingHttpService;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;

/**
 * Decorates an {@link HttpService} to limit concurrent requests adaptively.
 *
 * <p>Requests that arrive when the current concurrency limit is exhausted are rejected immediately
 * with {@link HttpStatus#TOO_MANY_REQUESTS}. No waiting queue is used.
 *
 * <p>Successful completions contribute to the latency measurement window. HTTP 5XX responses,
 * exceptional completions, cancellations and aborts immediately halve the limit (bounded by the minimum)
 * and reset the partial latency window. Capacity rejections do not adjust the limit.
 */
@UnstableApi
public final class AdaptiveConcurrencyLimitingService extends SimpleDecoratingHttpService {

    private final AdaptiveConcurrencyController controller;
    @Nullable
    private final MeterIdPrefixFunction meterIdPrefixFunction;
    private final AtomicBoolean metricsRegistered = new AtomicBoolean();
    @Nullable
    private Counter rejectionCounter;
    private final AtomicLong pendingRejections = new AtomicLong();
    private final AtomicLong rejectionCount = new AtomicLong();

    AdaptiveConcurrencyLimitingService(HttpService delegate,
                                       AdaptiveConcurrencyController controller) {
        this(delegate, controller, null);
    }

    AdaptiveConcurrencyLimitingService(HttpService delegate,
                                       AdaptiveConcurrencyController controller,
                                       @Nullable MeterIdPrefixFunction meterIdPrefixFunction) {
        super(requireNonNull(delegate, "delegate"));
        this.controller = requireNonNull(controller, "controller");
        this.meterIdPrefixFunction = meterIdPrefixFunction;
    }

    /**
     * Returns a newly-created {@link AdaptiveConcurrencyLimitingServiceBuilder}.
     */
    public static AdaptiveConcurrencyLimitingServiceBuilder builder() {
        return new AdaptiveConcurrencyLimitingServiceBuilder();
    }

    /**
     * Creates a new decorator with the specified concurrency configuration.
     *
     * <p>Each invocation creates an independent {@link AdaptiveConcurrencyController}; decorated services
     * do not share an adaptive limit.
     */
    public static Function<? super HttpService, AdaptiveConcurrencyLimitingService>
    newDecorator(int minConcurrency, int maxConcurrency, int initialConcurrency,
                 Duration targetLatency, int adjustmentWindowSize) {
        return delegate -> new AdaptiveConcurrencyLimitingService(
                delegate,
                new AdaptiveConcurrencyController(minConcurrency, maxConcurrency,
                                                  initialConcurrency, targetLatency,
                                                  adjustmentWindowSize));
    }

    @Override
    public HttpResponse serve(ServiceRequestContext ctx, HttpRequest req) throws Exception {
        ensureMetricsRegistered(ctx);

        final AdaptiveConcurrencyPermit permit = controller.tryAcquire();
        if (permit == null) {
            recordRejection();
            final Counter rejectionCounter = this.rejectionCounter;
            if (rejectionCounter != null) {
                rejectionCounter.increment();
            }
            return HttpResponse.of(HttpStatus.TOO_MANY_REQUESTS);
        }

        final HttpResponse response;
        try {
            response = requireNonNull(unwrap().serve(ctx, req), "response");
        } catch (Exception | Error cause) {
            permit.close(true);
            throw cause;
        }

        final AtomicBoolean failed = new AtomicBoolean();
        final HttpResponse observedResponse;
        try {
            observedResponse = response.peekHeaders(headers -> {
                if (headers.status().isServerError()) {
                    failed.set(true);
                }
            });
            observedResponse.whenComplete().whenComplete((unused, cause) ->
                    permit.close(failed.get() || cause != null));
        } catch (Exception | Error cause) {
            permit.close(true);
            throw cause;
        }
        return observedResponse;
    }

    @Override
    public ExchangeType exchangeType(RoutingContext routingContext) {
        return ((HttpService) unwrap()).exchangeType(routingContext);
    }

    @Override
    public ServiceOptions options() {
        return ((HttpService) unwrap()).options();
    }

    int numActiveRequests() {
        return controller.numActiveRequests();
    }

    long numRejectedRequests() {
        return controller.numRejectedRequests();
    }

    int currentLimit() {
        return controller.currentLimit();
    }

    private void ensureMetricsRegistered(ServiceRequestContext ctx) {
        final MeterIdPrefixFunction meterIdPrefixFunction = this.meterIdPrefixFunction;
        if (meterIdPrefixFunction == null || !metricsRegistered.compareAndSet(false, true)) {
            return;
        }

        try {
            registerMetrics(ctx, ctx.log().ensureRequestComplete(), meterIdPrefixFunction);
        } catch (RuntimeException ignored) {
            ctx.log().whenRequestComplete().thenAccept(log -> registerMetrics(ctx, log, meterIdPrefixFunction));
        }
    }

    private void registerMetrics(ServiceRequestContext ctx, RequestOnlyLog log,
                                 MeterIdPrefixFunction meterIdPrefixFunction) {
        try {
            final MeterIdPrefix prefix = meterIdPrefixFunction.activeRequestPrefix(
                    ctx.meterRegistry(), log).append("concurrency");

            Gauge.builder(prefix.name("limit"), controller, AdaptiveConcurrencyController::currentLimit)
                 .tags(prefix.tags())
                 .register(ctx.meterRegistry());
            Gauge.builder(prefix.name("active.requests"), controller,
                          AdaptiveConcurrencyController::numActiveRequests)
                 .tags(prefix.tags())
                 .register(ctx.meterRegistry());
            setRejectionCounter(Counter.builder(prefix.name("rejections"))
                                       .tags(prefix.tags())
                                       .register(ctx.meterRegistry()));
        } catch (RuntimeException e) {
            metricsRegistered.set(false);
        }
    }

    private synchronized void recordRejection() {
        rejectionCount.incrementAndGet();
        if (rejectionCounter != null) {
            rejectionCounter.increment();
        }
    }

    private synchronized void setRejectionCounter(Counter rejectionCounter) {
        if (this.rejectionCounter != null) {
            return;
        }
        this.rejectionCounter = rejectionCounter;
        final long count = rejectionCount.get();
        if (count > 0) {
            rejectionCounter.increment(count);
        }
    }
}
