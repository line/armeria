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
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package com.linecorp.armeria.it.retrofit2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.server.ServiceRequestContext;

import okhttp3.ResponseBody;
import retrofit2.Call;

class StructuredTaskScopeCancellationTest extends AbstractVirtualThreadCancellationTest {

    @ParameterizedTest
    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    void structuredTaskScopeFailureCancelsSiblingCall(SessionProtocol protocol) throws Exception {
        final Call<ResponseBody> call = newCall(protocol);
        final CompletableFuture<Void> result = new CompletableFuture<>();
        final IllegalStateException siblingFailure = new IllegalStateException("Sibling task failed");
        try (StructuredTaskScope<Object, Void> scope = StructuredTaskScope.open()) {
            try {
                scope.fork(() -> assertInterruptedCall(call, result));
                final ServiceRequestContext serverCtx = requestStarted.get(5, TimeUnit.SECONDS);
                scope.fork(() -> {
                    throw siblingFailure;
                });

                assertThatThrownBy(scope::join)
                        .isInstanceOf(StructuredTaskScope.FailedException.class)
                        .hasCause(siblingFailure);
                result.get(3, TimeUnit.SECONDS);
                assertThat(call.isCanceled()).isTrue();
                assertServerCancelled(serverCtx);
            } finally {
                response.abort();
            }
        }
    }
}
