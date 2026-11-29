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

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import com.linecorp.armeria.common.util.SafeCloseable;
import com.linecorp.armeria.common.util.Ticker;

class AdaptiveConcurrencyControllerTest {

    @Test
    void validatesConfiguration() {
        assertThatThrownBy(() -> new AdaptiveConcurrencyController(0, 10, 5,
                                                                    Duration.ofMillis(100), 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveConcurrencyController(5, 3, 4,
                                                                    Duration.ofMillis(100), 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveConcurrencyController(1, 10, 11,
                                                                    Duration.ofMillis(100), 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveConcurrencyController(1, 10, 5,
                                                                    Duration.ZERO, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveConcurrencyController(1, 10, 5,
                                                                    Duration.ofMillis(100), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdaptiveConcurrencyController(1, 10, 5,
                                                                    Duration.ofSeconds(Long.MAX_VALUE), 10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void admitsUpToLimitAndRejectsAdditionalRequests() {
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(1, 10, 2, Duration.ofMillis(100), 10);

        final SafeCloseable permit1 = controller.tryAcquire();
        final SafeCloseable permit2 = controller.tryAcquire();
        assertThat(permit1).isNotNull();
        assertThat(permit2).isNotNull();
        assertThat(controller.numActiveRequests()).isEqualTo(2);
        assertThat(controller.tryAcquire()).isNull();
        assertThat(controller.numRejectedRequests()).isEqualTo(1);

        permit1.close();
        final SafeCloseable permit3 = controller.tryAcquire();
        assertThat(permit3).isNotNull();
        assertThat(controller.numActiveRequests()).isEqualTo(2);
        permit2.close();
        permit3.close();
    }

    @Test
    void completesRequestsAndReleasesCapacityExactlyOnce() {
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(1, 10, 1, Duration.ofMillis(100), 10);

        final SafeCloseable permit = controller.tryAcquire();
        assertThat(permit).isNotNull();
        permit.close();
        permit.close();

        assertThat(controller.numActiveRequests()).isZero();
        final SafeCloseable acquiredPermit = controller.tryAcquire();
        assertThat(acquiredPermit).isNotNull();
        acquiredPermit.close();
        assertThat(controller.numActiveRequests()).isZero();
    }

    @Test
    void healthyLatencyIncreasesLimit() {
        final MutableTicker ticker = new MutableTicker();
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(1, 10, 2,
                                                  Duration.ofMillis(100), 2, ticker);

        SafeCloseable permit = controller.tryAcquire();
        assertThat(permit).isNotNull();
        ticker.advanceNanos(Duration.ofMillis(50).toNanos());
        permit.close();
        assertThat(controller.currentLimit()).isEqualTo(2);

        permit = controller.tryAcquire();
        assertThat(permit).isNotNull();
        ticker.advanceNanos(Duration.ofMillis(50).toNanos());
        permit.close();

        assertThat(controller.currentLimit()).isEqualTo(3);
        assertThat(controller.numActiveRequests()).isZero();
    }

    @Test
    void highLatencyDecreasesLimit() {
        final MutableTicker ticker = new MutableTicker();
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(1, 10, 10,
                                                  Duration.ofMillis(100), 2, ticker);

        SafeCloseable permit = controller.tryAcquire();
        assertThat(permit).isNotNull();
        ticker.advanceNanos(Duration.ofMillis(150).toNanos());
        permit.close();
        assertThat(controller.currentLimit()).isEqualTo(10);

        permit = controller.tryAcquire();
        assertThat(permit).isNotNull();
        ticker.advanceNanos(Duration.ofMillis(150).toNanos());
        permit.close();

        assertThat(controller.currentLimit()).isEqualTo(5);
        assertThat(controller.numActiveRequests()).isZero();
    }

    @Test
    void respectsMinimumAndMaximumBounds() {
        final MutableTicker healthyTicker = new MutableTicker();
        final AdaptiveConcurrencyController healthy =
                new AdaptiveConcurrencyController(2, 4, 4,
                                                  Duration.ofMillis(100), 1, healthyTicker);
        SafeCloseable permit = healthy.tryAcquire();
        assertThat(permit).isNotNull();
        healthyTicker.advanceNanos(Duration.ofMillis(50).toNanos());
        permit.close();
        assertThat(healthy.currentLimit()).isEqualTo(4);

        final MutableTicker overloadedTicker = new MutableTicker();
        final AdaptiveConcurrencyController overloaded =
                new AdaptiveConcurrencyController(2, 10, 3,
                                                  Duration.ofMillis(100), 1, overloadedTicker);
        permit = overloaded.tryAcquire();
        assertThat(permit).isNotNull();
        overloadedTicker.advanceNanos(Duration.ofMillis(150).toNanos());
        permit.close();
        assertThat(overloaded.currentLimit()).isEqualTo(2);

        permit = overloaded.tryAcquire();
        assertThat(permit).isNotNull();
        overloadedTicker.advanceNanos(Duration.ofMillis(150).toNanos());
        permit.close();
        assertThat(overloaded.currentLimit()).isEqualTo(2);

        final MutableTicker maxTicker = new MutableTicker();
        final AdaptiveConcurrencyController maxInt =
                new AdaptiveConcurrencyController(1, Integer.MAX_VALUE, Integer.MAX_VALUE,
                                                  Duration.ofMillis(100), 1, maxTicker);
        final SafeCloseable maxPermit = maxInt.tryAcquire();
        assertThat(maxPermit).isNotNull();
        maxTicker.advanceNanos(Duration.ofMillis(50).toNanos());
        maxPermit.close();
        assertThat(maxInt.currentLimit()).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void concurrentAcquisitionsCannotExceedLimit() throws Exception {
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(1, 20, 10, Duration.ofMillis(100), 10);
        final ExecutorService executor = Executors.newFixedThreadPool(20);
        final CountDownLatch start = new CountDownLatch(1);
        final List<SafeCloseable> permits = Collections.synchronizedList(new ArrayList<>(100));
        final List<Future<?>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < 100; i++) {
                futures.add(executor.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    final SafeCloseable permit = controller.tryAcquire();
                    if (permit != null) {
                        permits.add(permit);
                    }
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }

            assertThat(controller.numActiveRequests()).isEqualTo(10);
            assertThat(permits).hasSize(10);
            assertThat(controller.numRejectedRequests()).isEqualTo(90);

            permits.forEach(SafeCloseable::close);
            assertThat(controller.numActiveRequests()).isZero();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void doesNotExceedReducedLimitWhileRequestsAreActive() {
        final MutableTicker ticker = new MutableTicker();
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(1, 10, 4,
                                                  Duration.ofMillis(100), 2, ticker);

        final SafeCloseable permit1 = controller.tryAcquire();
        final SafeCloseable permit2 = controller.tryAcquire();
        final SafeCloseable permit3 = controller.tryAcquire();
        final SafeCloseable permit4 = controller.tryAcquire();
        assertThat(permit1).isNotNull();
        assertThat(permit2).isNotNull();
        assertThat(permit3).isNotNull();
        assertThat(permit4).isNotNull();

        ticker.advanceNanos(Duration.ofMillis(150).toNanos());
        permit1.close();

        assertThat(controller.currentLimit()).isEqualTo(4);
        assertThat(controller.numActiveRequests()).isEqualTo(3);

        permit2.close();
        assertThat(controller.currentLimit()).isEqualTo(2);
        assertThat(controller.numActiveRequests()).isEqualTo(2);
        assertThat(controller.tryAcquire()).isNull();

        permit3.close();
        final SafeCloseable permit5 = controller.tryAcquire();
        assertThat(permit5).isNotNull();

        permit4.close();
        permit5.close();

        assertThat(controller.numActiveRequests()).isZero();
    }

    @Test
    void permitCloseFailureLeavesPermitClosable() {
        final MutableTicker ticker = new MutableTicker();
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(1, 10, 1,
                                                  Duration.ofMillis(100), 10, ticker);

        final SafeCloseable permit = controller.tryAcquire();
        assertThat(permit).isNotNull();
        ticker.failNextRead();

        assertThatThrownBy(permit::close)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("ticker failure");
        assertThat(controller.numActiveRequests()).isEqualTo(1);

        permit.close();
        assertThat(controller.numActiveRequests()).isZero();
    }

    @Test
    void targetLatencyBoundaryIsHealthy() {
        final MutableTicker ticker = new MutableTicker();
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(1, 10, 2,
                                                  Duration.ofMillis(100), 1, ticker);

        final SafeCloseable permit = controller.tryAcquire();
        assertThat(permit).isNotNull();
        ticker.advanceNanos(Duration.ofMillis(100).toNanos());
        permit.close();

        assertThat(controller.currentLimit()).isEqualTo(3);
    }

    @Test
    void initialConcurrencyAtMinimumAndMaximumBounds() {
        final MutableTicker minimumTicker = new MutableTicker();
        final AdaptiveConcurrencyController minimum =
                new AdaptiveConcurrencyController(1, 10, 1,
                                                  Duration.ofMillis(100), 1, minimumTicker);
        SafeCloseable permit = minimum.tryAcquire();
        assertThat(permit).isNotNull();
        minimumTicker.advanceNanos(Duration.ofMillis(50).toNanos());
        permit.close();
        assertThat(minimum.currentLimit()).isEqualTo(2);

        final MutableTicker maximumTicker = new MutableTicker();
        final AdaptiveConcurrencyController maximum =
                new AdaptiveConcurrencyController(1, 10, 10,
                                                  Duration.ofMillis(100), 1, maximumTicker);
        permit = maximum.tryAcquire();
        assertThat(permit).isNotNull();
        maximumTicker.advanceNanos(Duration.ofMillis(50).toNanos());
        permit.close();
        assertThat(maximum.currentLimit()).isEqualTo(10);
    }

    @Test
    void acquisitionTickerFailureDoesNotLeakPermit() {
        final MutableTicker ticker = new MutableTicker();
        ticker.failNextRead();
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(1, 10, 1,
                                                  Duration.ofMillis(100), 10, ticker);

        assertThatThrownBy(controller::tryAcquire)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("ticker failure");
        assertThat(controller.numActiveRequests()).isZero();

        final SafeCloseable permit = controller.tryAcquire();
        assertThat(permit).isNotNull();
        assertThat(controller.numActiveRequests()).isEqualTo(1);
        permit.close();
    }

    @Test
    void rejectedRequestsDoNotAffectLatencyWindow() {
        final MutableTicker ticker = new MutableTicker();
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(1, 10, 1,
                                                  Duration.ofMillis(100), 2, ticker);

        final SafeCloseable permit1 = controller.tryAcquire();
        assertThat(permit1).isNotNull();
        assertThat(controller.tryAcquire()).isNull();
        assertThat(controller.numRejectedRequests()).isEqualTo(1);

        ticker.advanceNanos(Duration.ofMillis(50).toNanos());
        permit1.close();
        assertThat(controller.currentLimit()).isEqualTo(1);

        final SafeCloseable permit2 = controller.tryAcquire();
        assertThat(permit2).isNotNull();
        ticker.advanceNanos(Duration.ofMillis(50).toNanos());
        permit2.close();
        assertThat(controller.currentLimit()).isEqualTo(2);
    }

    @Test
    void failureHalvesLimitAndResetsLatencyWindow() {
        final MutableTicker ticker = new MutableTicker();
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(1, 10, 8,
                                                  Duration.ofMillis(100), 3, ticker);

        final AdaptiveConcurrencyPermit first = controller.tryAcquire();
        assertThat(first).isNotNull();
        ticker.advanceNanos(Duration.ofMillis(50).toNanos());
        first.close(false);
        assertThat(controller.currentLimit()).isEqualTo(8);

        final AdaptiveConcurrencyPermit failed = controller.tryAcquire();
        assertThat(failed).isNotNull();
        ticker.advanceNanos(Duration.ofMillis(50).toNanos());
        failed.close(true);
        assertThat(controller.currentLimit()).isEqualTo(4);

        final AdaptiveConcurrencyPermit afterFailure = controller.tryAcquire();
        assertThat(afterFailure).isNotNull();
        ticker.advanceNanos(Duration.ofMillis(50).toNanos());
        afterFailure.close(false);
        assertThat(controller.currentLimit()).isEqualTo(4);
    }

    @Test
    void repeatedFailuresRespectMinimum() {
        final MutableTicker ticker = new MutableTicker();
        final AdaptiveConcurrencyController controller =
                new AdaptiveConcurrencyController(2, 10, 3,
                                                  Duration.ofMillis(100), 10, ticker);

        for (int i = 0; i < 3; i++) {
            final AdaptiveConcurrencyPermit permit = controller.tryAcquire();
            assertThat(permit).isNotNull();
            permit.close(true);
        }

        assertThat(controller.currentLimit()).isEqualTo(2);
    }

    private static final class MutableTicker implements Ticker {
        private long nanos;
        private boolean failNextRead;

        @Override
        public long read() {
            if (failNextRead) {
                failNextRead = false;
                throw new IllegalStateException("ticker failure");
            }
            return nanos;
        }

        void advanceNanos(long amount) {
            nanos += amount;
        }

        void failNextRead() {
            failNextRead = true;
        }
    }
}
