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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpObject;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.common.metric.MeterIdPrefixFunction;
import com.linecorp.armeria.server.HttpService;
import com.linecorp.armeria.server.ServiceRequestContext;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class AdaptiveConcurrencyLimitingServiceTest {

    private static final Duration TARGET_LATENCY = Duration.ofMillis(100);

    @Test
    void shouldRejectWhenLimitReached() throws Exception {
        final HttpResponseWriter writer = HttpResponse.streaming();
        writer.write(ResponseHeaders.of(HttpStatus.OK));

        final HttpService delegate = (ctx, req) -> {
            if (ctx.path().equals("/stream")) {
                return writer;
            }
            return HttpResponse.of(HttpStatus.OK);
        };
        final HttpService service = delegate.decorate(
                AdaptiveConcurrencyLimitingService.newDecorator(1, 1, 1, TARGET_LATENCY, 10));

        final HttpResponse first = service.serve(context("/stream"), HttpRequest.of(HttpMethod.GET, "/stream"));
        assertThat(first).isNotNull();

        final HttpResponse rejected = service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThat(rejected.aggregate().join().status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        writer.close();
        first.aggregate().join();
        await().untilAsserted(() -> assertThat(((AdaptiveConcurrencyLimitingService) service)
                                                       .numActiveRequests()).isZero());

        final HttpResponse accepted = service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThat(accepted.aggregate().join().status()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void shouldReleasePermitAfterResponseCompletion() throws Exception {
        final HttpResponseWriter writer = HttpResponse.streaming();
        writer.write(ResponseHeaders.of(HttpStatus.OK));

        final AtomicInteger calls = new AtomicInteger();
        final HttpService delegate = (ctx, req) -> {
            if (calls.getAndIncrement() == 0) {
                return writer;
            }
            return HttpResponse.of(HttpStatus.OK);
        };
        final HttpService service = delegate.decorate(
                AdaptiveConcurrencyLimitingService.newDecorator(1, 1, 1, TARGET_LATENCY, 10));

        final HttpResponse first = service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThat(service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"))
                             .aggregate().join().status())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        writer.close();
        first.aggregate().join();
        await().untilAsserted(() -> assertThat(((AdaptiveConcurrencyLimitingService) service)
                                                       .numActiveRequests()).isZero());

        final HttpResponse accepted = service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThat(accepted.aggregate().join().status()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void shouldReleasePermitAfterDelegateThrows() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final HttpService delegate = (ctx, req) -> {
            if (calls.getAndIncrement() == 0) {
                throw new IllegalStateException("test exception");
            }
            return HttpResponse.of(HttpStatus.OK);
        };
        final HttpService service = delegate.decorate(
                AdaptiveConcurrencyLimitingService.newDecorator(1, 1, 1, TARGET_LATENCY, 10));

        assertThatThrownBy(() -> service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("test exception");

        final HttpResponse accepted = service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThat(accepted.aggregate().join().status()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void shouldReleasePermitAfterFailedResponse() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final HttpService delegate = (ctx, req) -> {
            if (calls.getAndIncrement() == 0) {
                return HttpResponse.ofFailure(new IllegalStateException("test failure"));
            }
            return HttpResponse.of(HttpStatus.OK);
        };
        final HttpService service = delegate.decorate(
                AdaptiveConcurrencyLimitingService.newDecorator(1, 1, 1, TARGET_LATENCY, 10));

        final HttpResponse failed = service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThatThrownBy(() -> failed.aggregate().join())
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("test failure");
        await().untilAsserted(() -> assertThat(((AdaptiveConcurrencyLimitingService) service)
                                                       .numActiveRequests()).isZero());

        final HttpResponse accepted = service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThat(accepted.aggregate().join().status()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void shouldReleasePermitAfterResponseCancellation() throws Exception {
        final HttpResponseWriter writer = HttpResponse.streaming();
        writer.write(ResponseHeaders.of(HttpStatus.OK));

        final HttpService delegate = (ctx, req) -> {
            if (ctx.path().equals("/stream")) {
                return writer;
            }
            return HttpResponse.of(HttpStatus.OK);
        };
        final HttpService service = delegate.decorate(
                AdaptiveConcurrencyLimitingService.newDecorator(1, 1, 1, TARGET_LATENCY, 10));

        final HttpResponse first = service.serve(context("/stream"),
                                                   HttpRequest.of(HttpMethod.GET, "/stream"));
        final CompletableFuture<Void> cancellationCompleted = new CompletableFuture<>();
        first.subscribe(new Subscriber<HttpObject>() {
            private Subscription subscription;

            @Override
            public void onSubscribe(Subscription subscription) {
                this.subscription = subscription;
                subscription.request(1);
            }

            @Override
            public void onNext(HttpObject item) {
                subscription.cancel();
                cancellationCompleted.complete(null);
            }

            @Override
            public void onError(Throwable cause) {
                cancellationCompleted.complete(null);
            }

            @Override
            public void onComplete() {
                cancellationCompleted.completeExceptionally(new IllegalStateException("unexpected completion"));
            }
        });

        cancellationCompleted.join();
        assertThatThrownBy(() -> first.whenComplete().join())
                .isInstanceOf(java.util.concurrent.CompletionException.class);
        await().untilAsserted(() -> assertThat(((AdaptiveConcurrencyLimitingService) service)
                                                       .numActiveRequests()).isZero());

        final HttpResponse accepted = service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThat(accepted.aggregate().join().status()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void shouldReleasePermitAfterResponseAbort() throws Exception {
        final HttpResponseWriter writer = HttpResponse.streaming();
        writer.write(ResponseHeaders.of(HttpStatus.OK));

        final HttpService delegate = (ctx, req) -> {
            if (ctx.path().equals("/stream")) {
                return writer;
            }
            return HttpResponse.of(HttpStatus.OK);
        };
        final HttpService service = delegate.decorate(
                AdaptiveConcurrencyLimitingService.newDecorator(1, 1, 1, TARGET_LATENCY, 10));

        final HttpResponse first = service.serve(context("/stream"),
                                                   HttpRequest.of(HttpMethod.GET, "/stream"));
        writer.abort(new IllegalStateException("test abort"));

        assertThatThrownBy(() -> first.whenComplete().join())
                .isInstanceOf(java.util.concurrent.CompletionException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class);
        await().untilAsserted(() -> assertThat(((AdaptiveConcurrencyLimitingService) service)
                                                       .numActiveRequests()).isZero());

        final HttpResponse accepted = service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThat(accepted.aggregate().join().status()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void shouldMaintainIndependentLimits() throws Exception {
        final HttpResponseWriter writer1 = HttpResponse.streaming();
        writer1.write(ResponseHeaders.of(HttpStatus.OK));

        final HttpService delegate1 = (ctx, req) -> writer1;
        final HttpService delegate2 = (ctx, req) -> HttpResponse.of(HttpStatus.OK);
        final HttpService service1 = delegate1.decorate(
                AdaptiveConcurrencyLimitingService.newDecorator(1, 1, 1, TARGET_LATENCY, 10));
        final HttpService service2 = delegate2.decorate(
                AdaptiveConcurrencyLimitingService.newDecorator(1, 1, 1, TARGET_LATENCY, 10));

        final HttpResponse first = service1.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThat(service1.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"))
                             .aggregate().join().status())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        final HttpResponse second = service2.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThat(second.aggregate().join().status()).isEqualTo(HttpStatus.OK);

        writer1.close();
        first.aggregate().join();
        await().untilAsserted(() -> assertThat(((AdaptiveConcurrencyLimitingService) service1)
                                                       .numActiveRequests()).isZero());
    }

    @Test
    void shouldExposeConcurrencyMetrics() throws Exception {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final HttpResponseWriter writer = HttpResponse.streaming();
        writer.write(ResponseHeaders.of(HttpStatus.OK));

        final HttpService delegate = (ctx, req) -> writer;
        final HttpService service = delegate.decorate(
                AdaptiveConcurrencyLimitingService.builder()
                                                  .minConcurrency(1)
                                                  .maxConcurrency(1)
                                                  .initialConcurrency(1)
                                                  .targetLatency(TARGET_LATENCY)
                                                  .adjustmentWindowSize(10)
                                                  .meterIdPrefixFunction(
                                                          MeterIdPrefixFunction.ofDefault("test.adaptive"))
                                                  .newDecorator());

        final ServiceRequestContext ctx1 = ServiceRequestContext.builder(
                HttpRequest.of(HttpMethod.GET, "/stream")).meterRegistry(registry).build();
        ctx1.logBuilder().endRequest();
        final HttpResponse first = service.serve(ctx1, HttpRequest.of(HttpMethod.GET, "/stream"));

        await().untilAsserted(() -> {
            assertThat(registry.find("test.adaptive.concurrency.limit").gauge()).isNotNull();
            assertThat(registry.find("test.adaptive.concurrency.active.requests").gauge()).isNotNull();
        });
        assertThat(registry.find("test.adaptive.concurrency.limit").gauge().value()).isEqualTo(1.0);
        assertThat(registry.find("test.adaptive.concurrency.active.requests").gauge().value())
                .isEqualTo(1.0);

        final ServiceRequestContext ctx2 = ServiceRequestContext.builder(
                HttpRequest.of(HttpMethod.GET, "/stream")).meterRegistry(registry).build();
        ctx2.logBuilder().endRequest();
        final HttpResponse rejected = service.serve(ctx2, HttpRequest.of(HttpMethod.GET, "/stream"));
        assertThat(rejected.aggregate().join().status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        await().untilAsserted(() -> assertThat(registry.find("test.adaptive.concurrency.rejections")
                                                       .counter().count()).isGreaterThanOrEqualTo(1.0));

        writer.close();
        first.aggregate().join();
        await().untilAsserted(() -> assertThat(registry.find("test.adaptive.concurrency.active.requests")
                                                       .gauge().value()).isZero());
    }

    @Test
    void shouldDecreaseLimitAfterServerErrorResponse() throws Exception {
        final HttpService delegate = (ctx, req) -> HttpResponse.of(HttpStatus.INTERNAL_SERVER_ERROR);
        final AdaptiveConcurrencyLimitingService service = delegate.decorate(
                AdaptiveConcurrencyLimitingService.newDecorator(1, 10, 4, TARGET_LATENCY, 10));

        final HttpResponse response = service.serve(context("/"), HttpRequest.of(HttpMethod.GET, "/"));
        assertThat(response.aggregate().join().status()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        await().untilAsserted(() -> assertThat(service.currentLimit()).isEqualTo(2));
    }

    @Test
    void shouldCountFirstRejectionBeforeAsyncMetricRegistration() throws Exception {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final HttpResponseWriter writer = HttpResponse.streaming();
        writer.write(ResponseHeaders.of(HttpStatus.OK));

        final HttpService delegate = (ctx, req) -> writer;
        final HttpService service = delegate.decorate(
                AdaptiveConcurrencyLimitingService.builder()
                                                  .minConcurrency(1)
                                                  .maxConcurrency(1)
                                                  .initialConcurrency(1)
                                                  .targetLatency(TARGET_LATENCY)
                                                  .adjustmentWindowSize(10)
                                                  .meterIdPrefixFunction(MeterIdPrefixFunction.ofDefault(
                                                          "test.first-rejection"))
                                                  .newDecorator());

        final ServiceRequestContext ctx1 = ServiceRequestContext.builder(
                HttpRequest.of(HttpMethod.GET, "/stream")).meterRegistry(registry).build();
        ctx1.logBuilder().endRequest();
        final HttpResponse first = service.serve(ctx1, HttpRequest.of(HttpMethod.GET, "/stream"));

        final ServiceRequestContext ctx2 = ServiceRequestContext.builder(
                HttpRequest.of(HttpMethod.GET, "/stream")).meterRegistry(registry).build();
        ctx2.logBuilder().endRequest();
        final HttpResponse rejected = service.serve(ctx2, HttpRequest.of(HttpMethod.GET, "/stream"));
        assertThat(rejected.aggregate().join().status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(((AdaptiveConcurrencyLimitingService) service).numRejectedRequests()).isEqualTo(1);

        await().untilAsserted(() -> {
            assertThat(registry.find("test.first-rejection.concurrency.rejections")
                               .counter()).isNotNull();
            assertThat(registry.find("test.first-rejection.concurrency.rejections")
                               .counter().count()).isGreaterThanOrEqualTo(1.0);
        });

        writer.close();
        first.aggregate().join();
    }

    private static ServiceRequestContext context(String path) {
        return ServiceRequestContext.of(HttpRequest.of(HttpMethod.GET, path));
    }
}
