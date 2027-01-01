/*
 * Copyright 2017 LINE Corporation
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

package com.linecorp.armeria.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.linecorp.armeria.common.ExchangeType;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpRequestWriter;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.TlsPeerVerifierFactory;
import com.linecorp.armeria.common.logging.ClientConnectionTimings;
import com.linecorp.armeria.common.logging.RequestOnlyLog;
import com.linecorp.armeria.common.util.EventLoopGroups;
import com.linecorp.armeria.internal.testing.AnticipatedException;
import com.linecorp.armeria.internal.testing.BlockingUtils;
import com.linecorp.armeria.server.AbstractHttpService;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.testing.junit5.common.EventLoopGroupExtension;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

import io.netty.channel.EventLoopGroup;

class HttpClientPipeliningTest {

    // Server-side configuration
    private static final Semaphore semaphore = new Semaphore(0);
    private static final Lock lock = new ReentrantLock();
    private static final Condition condition = lock.newCondition();
    private static volatile boolean connectionReturnedToPool;
    private static final BlockingQueue<String> receivedRequests = new LinkedBlockingQueue<>();
    private static volatile CompletableFuture<Void> responsePermit = new CompletableFuture<>();

    @RegisterExtension
    static final ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) throws Exception {
            sb.http(0);
            sb.https(0);
            sb.tlsSelfSigned();
            sb.http2MaxStreamsPerConnection(1);
            // Bind a service that returns the remote address of the connection to determine
            // if the same connection was used to handle more than one request.
            sb.service("/", new AbstractHttpService() {
                @Override
                protected HttpResponse doGet(ServiceRequestContext ctx, HttpRequest req) throws Exception {
                    // Consume the request completely so that the connection can be returned to the pool.
                    return HttpResponse.of(req.aggregate().handle((unused1, unused2) -> {
                        // Signal the main thread that the connection has been returned to the pool.
                        // Note that this is true only when pipelining is enabled. The connection is returned
                        // after response is fully sent if pipelining is disabled.
                        lock.lock();
                        try {
                            connectionReturnedToPool = true;
                            condition.signal();
                        } finally {
                            lock.unlock();
                        }

                        BlockingUtils.blockingRun(() -> semaphore.acquireUninterruptibly());
                        try {
                            return HttpResponse.of(HttpStatus.OK, MediaType.PLAIN_TEXT_UTF_8,
                                                   String.valueOf(ctx.remoteAddress()));
                        } finally {
                            semaphore.release();
                        }
                    }));
                }
            });
            sb.service("/methods", HttpClientPipeliningTest::respondWhenPermitted);
        }
    };

    private static HttpResponse respondWhenPermitted(ServiceRequestContext ctx, HttpRequest req) {
        final CompletableFuture<Void> permit = responsePermit;
        return HttpResponse.of(req.aggregate().thenCompose(unused -> {
            receivedRequests.add(req.method().name());
            return permit;
        }).thenApply(unused -> HttpResponse.of(HttpStatus.OK, MediaType.PLAIN_TEXT_UTF_8,
                                               String.valueOf(ctx.remoteAddress()))));
    }

    // Client-side configuration
    @RegisterExtension
    static final EventLoopGroupExtension eventLoopGroup = new EventLoopGroupExtension(1);
    private static ClientFactory factoryWithPipelining;
    private static ClientFactory factoryWithoutPipelining;

    private ClientFactory factory;

    private final EventLoopGroup aggregateExecutors = EventLoopGroups.newEventLoopGroup(2);

    @BeforeAll
    static void initClientFactory() {
        // Ensure only a single event loop is used so that there's only one connection pool.
        // Note: Each event loop has its own connection pool.
        factoryWithPipelining = ClientFactory.builder()
                                             .workerGroup(eventLoopGroup.get(), false)
                                             .useHttp1Pipelining(true)
                                             .build();

        factoryWithoutPipelining = ClientFactory.builder()
                                                .workerGroup(eventLoopGroup.get(), false)
                                                .useHttp1Pipelining(false)
                                                .build();
    }

    @AfterAll
    static void destroyClientFactory() {
        factoryWithPipelining.closeAsync();
        factoryWithoutPipelining.closeAsync();
    }

    @BeforeEach
    void resetState() {
        semaphore.drainPermits();
        connectionReturnedToPool = false;
        receivedRequests.clear();
        responsePermit = new CompletableFuture<>();
        // Do not share the connections between tests.
        factory = ClientFactory.builder()
                               .workerGroup(eventLoopGroup.get(), false)
                               .useHttp1Pipelining(true)
                               .build();
    }

    @AfterEach
    void cleanUp() {
        responsePermit.complete(null);
        factory.close();
    }

    @Test
    void withoutPipelining() throws Exception {
        final WebClient client = WebClient.builder("h1c://127.0.0.1:" + server.httpPort())
                                          .factory(factoryWithoutPipelining)
                                          .build();

        final HttpResponse res1 = client.get("/");
        final HttpResponse res2 = client.get("/");

        // At this point, the two requests have acquired two different connections from the pool
        // because pipelining is disabled and thus the connection of the first request will not
        // be returned to the pool until its response is fully received.

        // Give two permits to the Semaphore so that the two requests get their responses.
        semaphore.release(2);

        // Two requests should go through two different connections.
        final String remoteAddress1 = res1.aggregate(aggregateExecutors.next()).get().contentUtf8();
        final String remoteAddress2 = res2.aggregate(aggregateExecutors.next()).get().contentUtf8();
        assertThat(remoteAddress1).isNotEqualTo(remoteAddress2);
    }

    @Test
    void withPipelining() throws Exception {
        final WebClient client = WebClient.builder("h1c://127.0.0.1:" + server.httpPort())
                                          .factory(factoryWithPipelining)
                                          .build();

        final HttpResponse res1;
        lock.lock();
        try {
            res1 = client.get("/");
            // Wait until the connection used by res1 is returned to the pool,
            // so that the next request reuses the connection.
            while (!connectionReturnedToPool) {
                condition.await();
            }
        } finally {
            lock.unlock();
        }

        // At this point, we are sure the connection of the first request has been returned to the pool,
        // because pipelining is enabled and thus the connection will be returned to the pool once
        // the request has been fully sent.

        // Now, send the second request so that the client reuses the connection.
        final HttpResponse res2 = client.get("/");

        // Give two permits to the Semaphore so that the two requests get their responses.
        semaphore.release(2);

        // Two requests should go through one same connection.
        final String remoteAddress1 = res1.aggregate(aggregateExecutors.next()).get().contentUtf8();
        final String remoteAddress2 = res2.aggregate(aggregateExecutors.next()).get().contentUtf8();
        assertThat(remoteAddress1).isEqualTo(remoteAddress2);
    }

    @ParameterizedTest
    @CsvSource({
            "GET,   GET,   true",
            "PUT,   GET,   true",
            "GET,   POST,  false",
            "GET,   PATCH, false",
            "POST,  GET,   false",
            "PATCH, GET,   false",
            "POST,  POST,  false",
    })
    void pipelineOnlyIdempotentRequests(HttpMethod first, HttpMethod second,
                                        boolean pipelined) throws Exception {
        final WebClient client = WebClient.builder("h1c://127.0.0.1:" + server.httpPort())
                                          .factory(factory)
                                          .build();

        final HttpResponse res1 = client.execute(HttpRequest.of(first, "/methods"));
        assertThat(receivedRequests.poll(10, TimeUnit.SECONDS)).isEqualTo(first.name());
        eventLoopGroup.get().submit(() -> {}).get(10, TimeUnit.SECONDS);

        final HttpResponse res2 = client.execute(HttpRequest.of(second, "/methods"));
        assertThat(receivedRequests.poll(10, TimeUnit.SECONDS)).isEqualTo(second.name());
        responsePermit.complete(null);

        assertSameConnection(res1, res2, pipelined);
    }

    @ParameterizedTest
    @CsvSource({
            "GET,  GET,  true",
            "GET,  POST, false",
            "POST, GET,  false",
            "POST, POST, false",
    })
    void pipelineOnlyIdempotentRequestsAfterPendingAcquisition(HttpMethod first, HttpMethod second,
                                                               boolean pipelined) throws Exception {
        final WebClient client = WebClient.builder("https://127.0.0.1:" + server.httpsPort())
                                          .factory(factory)
                                          .build();

        final RequestOptions options =
                RequestOptions.builder()
                              .clientTlsSpec(ClientTlsSpec.builder()
                                                          .alpnProtocols(SessionProtocol.H1)
                                                          .verifierFactories(
                                                                  TlsPeerVerifierFactory.noVerify())
                                                          .build())
                              .build();

        final HttpResponse[] responses = new HttpResponse[2];
        final ClientRequestContext ctx2 = eventLoopGroup.get().submit(() -> {
            responses[0] = client.execute(HttpRequest.of(first, "/methods"), options);
            try (ClientRequestContextCaptor captor = Clients.newContextCaptor()) {
                responses[1] = client.execute(HttpRequest.of(second, "/methods"), options);
                return captor.get();
            }
        }).get(10, TimeUnit.SECONDS);
        assertThat(receivedRequests.poll(10, TimeUnit.SECONDS)).isNotNull();
        assertThat(receivedRequests.poll(10, TimeUnit.SECONDS)).isNotNull();

        final RequestOnlyLog log = ctx2.log().whenRequestComplete().get(10, TimeUnit.SECONDS);
        assertThat(log.sessionProtocol()).isSameAs(SessionProtocol.H1);
        final ClientConnectionTimings timings = log.connectionTimings();
        assertThat(timings).isNotNull();
        assertThat(timings.pendingAcquisitionDurationNanos()).isNotNegative();

        responsePermit.complete(null);
        assertSameConnection(responses[0], responses[1], pipelined);
    }

    @Test
    void busyConnectionStaysInPoolAfterNonIdempotentRequest() throws Exception {
        final WebClient client = WebClient.builder("h1c://127.0.0.1:" + server.httpPort())
                                          .factory(factory)
                                          .build();

        final HttpMethod[] methods = { HttpMethod.GET, HttpMethod.POST, HttpMethod.GET };
        final HttpResponse[] responses = new HttpResponse[methods.length];
        for (int i = 0; i < methods.length; i++) {
            responses[i] = client.execute(HttpRequest.of(methods[i], "/methods"));
            assertThat(receivedRequests.poll(10, TimeUnit.SECONDS)).isEqualTo(methods[i].name());
            eventLoopGroup.get().submit(() -> {}).get(10, TimeUnit.SECONDS);
        }
        responsePermit.complete(null);

        assertSameConnection(responses[0], responses[1], false);
        assertSameConnection(responses[0], responses[2], true);
    }

    @ParameterizedTest
    @CsvSource({
            "H1C, UNARY,             false, true",
            "H1C, UNARY,             true,  true",
            "H2C, UNARY,             false, true",
            "H2C, UNARY,             true,  true",
            // The headers of a streaming request are sent before its body fails.
            "H1C, REQUEST_STREAMING, false, false",
            "H1C, REQUEST_STREAMING, true,  false",
            "H2C, REQUEST_STREAMING, false, true",
            "H2C, REQUEST_STREAMING, true,  true",
    })
    void releaseReservedResponseOnceWhenRequestFails(SessionProtocol protocol, ExchangeType exchangeType,
                                                     boolean cancel, boolean reused) throws Exception {
        final WebClient client = WebClient.builder(protocol.uriText() + "://127.0.0.1:" + server.httpPort())
                                          .factory(factory)
                                          .build();
        responsePermit.complete(null);
        final String remoteAddress = client.get("/methods").aggregate().get(10, TimeUnit.SECONDS).contentUtf8();
        assertThat(receivedRequests.poll(10, TimeUnit.SECONDS)).isEqualTo("GET");
        responsePermit = new CompletableFuture<>();

        final RequestOptions options = RequestOptions.builder().exchangeType(exchangeType).build();
        final HttpResponse failedRes = eventLoopGroup.get().submit(() -> {
            final HttpRequestWriter req = HttpRequest.streaming(HttpMethod.PUT, "/methods");
            try (ClientRequestContextCaptor captor = Clients.newContextCaptor()) {
                final HttpResponse res = client.execute(req, options);
                if (cancel) {
                    captor.get().cancel(new AnticipatedException());
                } else {
                    req.close(new AnticipatedException());
                }
                return res;
            }
        }).get(10, TimeUnit.SECONDS);
        assertThatThrownBy(() -> failedRes.aggregate().get(10, TimeUnit.SECONDS))
                .hasRootCauseInstanceOf(AnticipatedException.class);
        eventLoopGroup.get().submit(() -> {}).get(10, TimeUnit.SECONDS);

        // The first request needs all reserved responses to be released, and the second one must not fit in
        // the same connection.
        final HttpResponse res1 = client.execute(HttpRequest.of(HttpMethod.POST, "/methods"));
        assertThat(receivedRequests.poll(10, TimeUnit.SECONDS)).isEqualTo("POST");
        final HttpResponse res2 = client.execute(HttpRequest.of(HttpMethod.POST, "/methods"));
        assertThat(receivedRequests.poll(10, TimeUnit.SECONDS)).isEqualTo("POST");
        responsePermit.complete(null);

        final String remoteAddress1 = res1.aggregate().get(10, TimeUnit.SECONDS).contentUtf8();
        final String remoteAddress2 = res2.aggregate().get(10, TimeUnit.SECONDS).contentUtf8();
        assertThat(remoteAddress1.equals(remoteAddress)).isEqualTo(reused);
        assertThat(remoteAddress2).isNotEqualTo(remoteAddress1);
    }

    private void assertSameConnection(HttpResponse res1, HttpResponse res2, boolean expected) throws Exception {
        final String remoteAddress1 = res1.aggregate(aggregateExecutors.next())
                                          .get(10, TimeUnit.SECONDS).contentUtf8();
        final String remoteAddress2 = res2.aggregate(aggregateExecutors.next())
                                          .get(10, TimeUnit.SECONDS).contentUtf8();
        assertThat(remoteAddress1.equals(remoteAddress2))
                .as("first request used %s, second request used %s", remoteAddress1, remoteAddress2)
                .isEqualTo(expected);
    }
}
