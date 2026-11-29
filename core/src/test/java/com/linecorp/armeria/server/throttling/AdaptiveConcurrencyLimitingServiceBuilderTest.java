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

import org.junit.jupiter.api.Test;

import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.HttpService;

class AdaptiveConcurrencyLimitingServiceBuilderTest {

    private static final HttpService DELEGATE = (ctx, req) -> HttpResponse.of(HttpStatus.OK);

    @Test
    void buildsWithAllRequiredProperties() {
        final AdaptiveConcurrencyLimitingService service =
                AdaptiveConcurrencyLimitingService.builder()
                                                  .minConcurrency(1)
                                                  .maxConcurrency(10)
                                                  .initialConcurrency(2)
                                                  .targetLatency(Duration.ofMillis(100))
                                                  .adjustmentWindowSize(10)
                                                  .build(DELEGATE);

        assertThat(service).isNotNull();
    }

    @Test
    void requiresMinimumConcurrency() {
        assertMissingProperty(adaptiveBuilderWithoutMin(), "minConcurrency must be configured");
    }

    @Test
    void requiresMaximumConcurrency() {
        assertMissingProperty(AdaptiveConcurrencyLimitingService.builder()
                                                               .minConcurrency(1)
                                                               .initialConcurrency(1)
                                                               .targetLatency(Duration.ofMillis(100))
                                                               .adjustmentWindowSize(10),
                             "maxConcurrency must be configured");
    }

    @Test
    void requiresInitialConcurrency() {
        assertMissingProperty(AdaptiveConcurrencyLimitingService.builder()
                                                               .minConcurrency(1)
                                                               .maxConcurrency(10)
                                                               .targetLatency(Duration.ofMillis(100))
                                                               .adjustmentWindowSize(10),
                             "initialConcurrency must be configured");
    }

    @Test
    void requiresTargetLatency() {
        assertMissingProperty(AdaptiveConcurrencyLimitingService.builder()
                                                               .minConcurrency(1)
                                                               .maxConcurrency(10)
                                                               .initialConcurrency(1)
                                                               .adjustmentWindowSize(10),
                             "targetLatency must be configured");
    }

    @Test
    void requiresAdjustmentWindowSize() {
        assertMissingProperty(AdaptiveConcurrencyLimitingService.builder()
                                                               .minConcurrency(1)
                                                               .maxConcurrency(10)
                                                               .initialConcurrency(1)
                                                               .targetLatency(Duration.ofMillis(100)),
                             "adjustmentWindowSize must be configured");
    }

    @Test
    void rejectsInvalidConcurrencyRange() {
        assertThatThrownBy(() -> AdaptiveConcurrencyLimitingService.builder()
                                                                  .minConcurrency(5)
                                                                  .maxConcurrency(10)
                                                                  .initialConcurrency(11)
                                                                  .targetLatency(Duration.ofMillis(100))
                                                                  .adjustmentWindowSize(10)
                                                                  .build(DELEGATE))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> AdaptiveConcurrencyLimitingService.builder()
                                                                  .minConcurrency(5)
                                                                  .maxConcurrency(3)
                                                                  .initialConcurrency(4)
                                                                  .targetLatency(Duration.ofMillis(100))
                                                                  .adjustmentWindowSize(10)
                                                                  .build(DELEGATE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNullDelegate() {
        final AdaptiveConcurrencyLimitingServiceBuilder builder = configuredBuilder();
        assertThatThrownBy(() -> builder.build(null))
                .isInstanceOf(NullPointerException.class);
    }

    private static AdaptiveConcurrencyLimitingServiceBuilder configuredBuilder() {
        return AdaptiveConcurrencyLimitingService.builder()
                                                 .minConcurrency(1)
                                                 .maxConcurrency(10)
                                                 .initialConcurrency(2)
                                                 .targetLatency(Duration.ofMillis(100))
                                                 .adjustmentWindowSize(10);
    }

    private static AdaptiveConcurrencyLimitingServiceBuilder adaptiveBuilderWithoutMin() {
        return AdaptiveConcurrencyLimitingService.builder()
                                                 .maxConcurrency(10)
                                                 .initialConcurrency(1)
                                                 .targetLatency(Duration.ofMillis(100))
                                                 .adjustmentWindowSize(10);
    }

    private static void assertMissingProperty(AdaptiveConcurrencyLimitingServiceBuilder builder,
                                              String message) {
        assertThatThrownBy(() -> builder.build(DELEGATE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(message);
    }
}
