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

package com.linecorp.armeria.it.retrofit2

import com.linecorp.armeria.client.ClientFactory
import com.linecorp.armeria.client.retrofit2.ArmeriaRetrofit
import com.linecorp.armeria.common.ClosedSessionException
import com.linecorp.armeria.common.HttpData
import com.linecorp.armeria.common.HttpObject
import com.linecorp.armeria.common.HttpResponse
import com.linecorp.armeria.common.HttpStatus
import com.linecorp.armeria.common.ResponseHeaders
import com.linecorp.armeria.common.SessionProtocol
import com.linecorp.armeria.common.stream.ClosedStreamException
import com.linecorp.armeria.common.stream.StreamMessageWrapper
import com.linecorp.armeria.common.stream.SubscriptionOption
import com.linecorp.armeria.server.ServerBuilder
import com.linecorp.armeria.server.ServiceRequestContext
import com.linecorp.armeria.testing.junit5.server.ServerExtension
import io.netty.util.concurrent.EventExecutor
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.ResponseBody
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription
import retrofit2.Response
import retrofit2.http.GET
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

class RetrofitCancellationTest {
    private interface Service {
        @GET("/hang")
        suspend fun get(): ResponseBody

        @GET("/hang")
        suspend fun getResponse(): Response<ResponseBody>
    }

    @ParameterizedTest
    @MethodSource("protocolsAndResponsePhases")
    fun cancellationAbortsServerRequest(
        protocol: SessionProtocol,
        sendPartialResponse: Boolean,
    ) {
        assertCancellationAbortsServerRequest(protocol, sendPartialResponse) { it.get().close() }
    }

    @ParameterizedTest
    @MethodSource("protocolsAndResponsePhases")
    fun responseCancellationAbortsServerRequest(
        protocol: SessionProtocol,
        sendPartialResponse: Boolean,
    ) {
        assertCancellationAbortsServerRequest(protocol, sendPartialResponse) {
            it.getResponse().body()?.close()
        }
    }

    private fun assertCancellationAbortsServerRequest(
        protocol: SessionProtocol,
        sendPartialResponse: Boolean,
        request: suspend (Service) -> Unit,
    ) {
        val exchange = Exchange()
        current.set(exchange)
        ClientFactory.builder().build().use { factory ->
            val service =
                ArmeriaRetrofit
                    .builder(server.uri(protocol))
                    .factory(factory)
                    .responseTimeoutMillis(0)
                    .decorator { delegate, ctx, req ->
                        HttpResponse.of(ObservedResponse(delegate.execute(ctx, req), exchange))
                    }.build()
                    .create(Service::class.java)
            runBlocking {
                val call =
                    launch {
                        request(service)
                        error("Received a response before cancellation")
                    }
                try {
                    val context =
                        withTimeout(5_000) {
                            exchange.subscribed.await()
                            exchange.started.await()
                        }
                    if (sendPartialResponse) {
                        exchange.response.write(ResponseHeaders.of(HttpStatus.OK))
                        exchange.response.write(HttpData.ofUtf8("partial body"))
                        withTimeout(5_000) { exchange.receivedBody.await() }
                    }
                    withTimeout(3_000) { call.cancelAndJoin() }
                    val cause = withTimeout(3_000) { context.log().whenComplete().await() }.responseCause()
                    if (protocol.isMultiplex) {
                        assertThat(cause)
                            .isInstanceOf(ClosedStreamException::class.java)
                            .hasMessageContaining("received a RST_STREAM frame: CANCEL")
                    } else {
                        assertThat(cause).isInstanceOf(ClosedSessionException::class.java)
                    }
                } finally {
                    exchange.response.abort()
                }
            }
        }
    }

    private class Exchange {
        val response = HttpResponse.streaming()
        val started = CompletableFuture<ServiceRequestContext>()
        val subscribed = CompletableFuture<Unit>()
        val receivedBody = CompletableFuture<Unit>()
    }

    private class ObservedResponse(
        response: HttpResponse,
        private val exchange: Exchange,
    ) : StreamMessageWrapper<HttpObject>(response) {
        override fun subscribe(
            subscriber: Subscriber<in HttpObject>,
            executor: EventExecutor,
            vararg options: SubscriptionOption,
        ) {
            super.subscribe(
                object : Subscriber<HttpObject> {
                    override fun onSubscribe(subscription: Subscription) {
                        subscriber.onSubscribe(subscription)
                        exchange.subscribed.complete(Unit)
                    }

                    override fun onNext(item: HttpObject) {
                        val hasData = item is HttpData && !item.isEmpty
                        subscriber.onNext(item)
                        if (hasData) {
                            exchange.receivedBody.complete(Unit)
                        }
                    }

                    override fun onError(cause: Throwable) = subscriber.onError(cause)

                    override fun onComplete() = subscriber.onComplete()
                },
                executor,
                *options,
            )
        }
    }

    companion object {
        private val current = AtomicReference<Exchange>()

        @JvmStatic
        fun protocolsAndResponsePhases(): List<Arguments> =
            listOf(
                Arguments.of(SessionProtocol.H1C, false),
                Arguments.of(SessionProtocol.H1C, true),
                Arguments.of(SessionProtocol.H2C, false),
                Arguments.of(SessionProtocol.H2C, true),
            )

        @JvmField
        @RegisterExtension
        val server: ServerExtension =
            object : ServerExtension() {
                override fun configure(sb: ServerBuilder) {
                    sb.requestTimeoutMillis(0)
                    sb.service("/hang") { context, _ ->
                        val exchange = current.get()
                        exchange.started.complete(context)
                        exchange.response
                    }
                }
            }
    }
}
