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

import java.io.InterruptedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.linecorp.armeria.client.ClientFactory;
import com.linecorp.armeria.client.retrofit2.ArmeriaRetrofit;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

import okhttp3.ResponseBody;
import retrofit2.Call;
import retrofit2.http.GET;

abstract class AbstractVirtualThreadCancellationTest {

    interface Service {
        @GET("/hang")
        Call<ResponseBody> get();
    }

    final HttpResponseWriter response = HttpResponse.streaming();
    final CompletableFuture<ServiceRequestContext> requestStarted = new CompletableFuture<>();
    private final ClientFactory clientFactory = ClientFactory.builder().build();

    @RegisterExtension
    final ServerExtension server = new ServerExtension() {
        @Override
        protected boolean runForEachTest() {
            return true;
        }

        @Override
        protected void configure(ServerBuilder sb) {
            sb.requestTimeoutMillis(0);
            sb.service("/hang", (ctx, req) -> {
                requestStarted.complete(ctx);
                return response;
            });
        }
    };

    @AfterEach
    void tearDown() {
        response.abort();
        clientFactory.close();
    }

    final Call<ResponseBody> newCall(SessionProtocol protocol) {
        return ArmeriaRetrofit.builder(server.uri(protocol))
                              .factory(clientFactory)
                              .responseTimeoutMillis(0)
                              .build()
                              .create(Service.class)
                              .get();
    }

    static void assertInterruptedCall(Call<ResponseBody> call, CompletableFuture<Void> result) {
        try {
            assertThat(Thread.currentThread().isVirtual()).isTrue();
            assertThatThrownBy(() -> {
                try (ResponseBody ignored = call.execute().body()) {
                    throw new AssertionError("Received a response instead of cancellation");
                }
            }).isInstanceOf(InterruptedIOException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            result.complete(null);
        } catch (Throwable cause) {
            result.completeExceptionally(cause);
        }
    }

    static void assertServerCancelled(ServiceRequestContext ctx) throws Exception {
        assertThat(ctx.log().whenComplete().get(3, TimeUnit.SECONDS).responseCause()).isNotNull();
    }
}
