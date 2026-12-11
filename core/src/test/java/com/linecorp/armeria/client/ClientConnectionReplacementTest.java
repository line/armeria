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

package com.linecorp.armeria.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.linecorp.armeria.client.HttpChannelPool.PoolKey;
import com.linecorp.armeria.client.proxy.ProxyConfig;
import com.linecorp.armeria.client.websocket.WebSocketClient;
import com.linecorp.armeria.client.websocket.WebSocketSession;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.SerializationFormat;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.ShuttingDownException;
import com.linecorp.armeria.common.stream.NoopSubscriber;
import com.linecorp.armeria.common.websocket.WebSocket;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.server.websocket.WebSocketService;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.util.AttributeMap;

class ClientConnectionReplacementTest {

    private static final long MAX_CONNECTION_AGE_MILLIS = 1500;
    private static final long CONNECT_TIMEOUT_MILLIS = 1500;
    private static final long SLOW_CONNECT_MILLIS = 1000;
    private static final long SHORT_CONNECT_TIMEOUT_MILLIS = 500;

    @RegisterExtension
    static final ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.http(0);
            sb.https(0);
            sb.tlsSelfSigned();
            sb.idleTimeoutMillis(0);
            sb.service("/", (ctx, req) -> HttpResponse.of(HttpStatus.OK));
            sb.service("/ws", WebSocketService.of((ctx, in) -> {
                in.subscribe(NoopSubscriber.get());
                return WebSocket.streaming();
            }));
        }
    };

    @RegisterExtension
    static final ServerExtension oneStreamServer = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.http(0);
            sb.idleTimeoutMillis(0);
            sb.http2MaxStreamsPerConnection(1);
            sb.service("/short", (ctx, req) -> HttpResponse.delayed(HttpResponse.of(HttpStatus.OK),
                                                                  Duration.ofMillis(200)));
        }
    };

    @Test
    void disabledByDefault() {
        assertThat(ClientFactoryOptions.of().replaceRetiringConnections()).isFalse();
    }

    @Test
    void rejectsReplacementWhilePoolIsClosing() throws Exception {
        try (ClientFactory factory = ClientFactory.builder().workerGroup(1).build()) {
            final EventLoop eventLoop = factory.eventLoopGroup().next();
            final HttpChannelPool pool = ((HttpClientFactory) factory.unwrap()).pool(eventLoop);
            pool.closeAsync().join();

            final PoolKey key = new PoolKey(Endpoint.of("127.0.0.1", server.httpPort()),
                                            ProxyConfig.direct(), null, null);
            final CompletableFuture<Void> replacement = eventLoop.submit(
                    () -> pool.connectReplacement(SessionProtocol.H1C, SerializationFormat.NONE, key))
                    .get(5, TimeUnit.SECONDS);
            assertThatThrownBy(replacement::join).hasCauseInstanceOf(ShuttingDownException.class);
        }
    }

    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H1", "H2C", "H2" })
    @ParameterizedTest
    void steadyTrafficNeverWaitsForAConnectionAtMaxAge(SessionProtocol protocol) throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        try (ClientFactory factory = factoryBuilder(connections).build()) {
            final WebClient client = WebClient.builder(server.uri(protocol)).factory(factory).build();
            final List<Integer> requestsThatWaited =
                    sendSteadyRequests(client, 3 * MAX_CONNECTION_AGE_MILLIS + 500);

            assertThat(connections.closed())
                    .as("connections must still rotate at the max age")
                    .isGreaterThanOrEqualTo(2);
            assertThat(requestsThatWaited)
                    .as("only the very first request may wait for a connection to be established")
                    .containsExactly(0);
        }
    }

    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    @ParameterizedTest
    void requestLimitStartsReplacement(SessionProtocol protocol) {
        final ConnectionEvents connections = new ConnectionEvents();
        final ClientFactoryBuilder builder =
                factoryBuilder(connections).maxConnectionAgeMillis(0)
                                           .idleTimeoutMillis(0)
                                           .maxNumRequestsPerConnection(1);
        try (ClientFactory factory = builder.build()) {
            final WebClient client = WebClient.builder(server.uri(protocol)).factory(factory).build();
            assertThat(client.get("/").aggregate().join().status()).isEqualTo(HttpStatus.OK);
            await().untilAsserted(() -> assertThat(connections.closed()).isOne());
            assertThat(connections.events()).extracting(event -> event.open)
                                           .containsExactly(true, true, false);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    void startsReplacementAtApplicationRequestLimitOnUpgradedConnection(int maxNumRequests) throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        final AtomicInteger requestsSent = new AtomicInteger();
        final CompletableFuture<Integer> requestsAtReplacement = new CompletableFuture<>();
        final ClientFactoryBuilder builder =
                factoryBuilder(connections).useHttp2Preface(false)
                                           .maxConnectionAgeMillis(0)
                                           .idleTimeoutMillis(0)
                                           .maxNumRequestsPerConnection(maxNumRequests)
                                           .option(ClientFactoryOptions.CHANNEL_PIPELINE_CUSTOMIZER,
                                                   onSecondChannel(unused -> requestsAtReplacement.complete(
                                                           requestsSent.get())));
        try (ClientFactory factory = builder.build()) {
            final WebClient client = WebClient.builder(server.httpUri()).factory(factory).build();
            for (int i = 0; i < maxNumRequests; i++) {
                requestsSent.incrementAndGet();
                try (ClientRequestContextCaptor captor = Clients.newContextCaptor()) {
                    assertThat(client.get("/").aggregate().join().status()).isEqualTo(HttpStatus.OK);
                    assertThat(captor.get().log().whenComplete().join().sessionProtocol())
                            .isEqualTo(SessionProtocol.H2C);
                }
            }
            assertThat(requestsAtReplacement.get(5, TimeUnit.SECONDS)).isEqualTo(maxNumRequests);
            await().untilAsserted(() -> assertThat(connections.closed()).isOne());
            assertThat(connections.events()).extracting(event -> event.open)
                                           .containsExactly(true, true, false);
        }
    }

    @ParameterizedTest
    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    void idleTimeoutDoesNotInterruptReplacement(SessionProtocol protocol) throws InterruptedException {
        final ConnectionEvents connections = new ConnectionEvents();
        final ClientFactoryBuilder builder =
                factoryBuilder(connections).idleTimeoutMillis(MAX_CONNECTION_AGE_MILLIS)
                                           .option(ClientFactoryOptions.CHANNEL_PIPELINE_CUSTOMIZER,
                                                   onSecondChannel(pipeline -> pipeline.addFirst(
                                                           new SlowConnectHandler(SLOW_CONNECT_MILLIS))));
        try (ClientFactory factory = builder.build()) {
            final WebClient client = WebClient.builder(server.uri(protocol)).factory(factory).build();
            sendSteadyRequests(client, MAX_CONNECTION_AGE_MILLIS / 3);
            await().untilAsserted(() -> assertThat(connections.closed()).isGreaterThanOrEqualTo(1));
            final List<ConnectionEvent> events = connections.events();
            final ConnectionEvent original = events.get(0);
            final ConnectionEvent replacement = events.get(1);
            assertThat(events).extracting(ConnectionEvent::toString)
                              .startsWith("opened " + original.localPort, "opened " + replacement.localPort,
                                          "closed " + original.localPort);
        }
    }

    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    @ParameterizedTest
    void retiringConnectionServesUntilItsReplacementIsEstablished(SessionProtocol protocol) throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        final ClientFactoryBuilder builder = factoryBuilder(connections).option(
                ClientFactoryOptions.CHANNEL_PIPELINE_CUSTOMIZER,
                onSecondChannel(pipeline -> pipeline.addFirst(new SlowConnectHandler(SLOW_CONNECT_MILLIS))));
        try (ClientFactory factory = builder.build()) {
            final WebClient client = WebClient.builder(server.uri(protocol)).factory(factory).build();
            final List<Integer> requestsThatWaited =
                    sendSteadyRequests(client, MAX_CONNECTION_AGE_MILLIS + SLOW_CONNECT_MILLIS + 1000);

            assertThat(requestsThatWaited)
                    .as("no request waits while the replacement connects")
                    .containsExactly(0);
            await().untilAsserted(() -> assertThat(connections.closed()).isGreaterThanOrEqualTo(1));
            final List<ConnectionEvent> events = connections.events();
            final ConnectionEvent firstOpened = events.get(0);
            final ConnectionEvent replacementOpened = events.get(1);
            final ConnectionEvent firstClosed = events.get(2);
            assertThat(events)
                    .extracting(ConnectionEvent::toString)
                    .as("the retiring connection closes only after its replacement opens")
                    .startsWith("opened " + firstOpened.localPort, "opened " + replacementOpened.localPort,
                                "closed " + firstOpened.localPort);
            assertThat(TimeUnit.NANOSECONDS.toMillis(firstClosed.nanoTime - firstOpened.nanoTime))
                    .as("the retiring connection outlives its max age while the replacement connects")
                    .isGreaterThanOrEqualTo(MAX_CONNECTION_AGE_MILLIS + SLOW_CONNECT_MILLIS / 2);
        }
    }

    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    @ParameterizedTest
    void failedReplacementStillRetiresTheConnection(SessionProtocol protocol) throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        final ClientFactoryBuilder builder = factoryBuilder(connections).option(
                ClientFactoryOptions.CHANNEL_PIPELINE_CUSTOMIZER,
                onSecondChannel(pipeline -> pipeline.addFirst(new CloseOnActiveHandler())));
        try (ClientFactory factory = builder.build()) {
            final WebClient client = WebClient.builder(server.uri(protocol)).factory(factory).build();
            final List<Integer> requestsThatWaited =
                    sendSteadyRequests(client, MAX_CONNECTION_AGE_MILLIS + 1000);

            assertThat(requestsThatWaited)
                    .as("once the replacement fails, the connection retires and a request connects on demand")
                    .hasSize(2)
                    .startsWith(0);
        }
    }

    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C", "HTTP" })
    @ParameterizedTest
    void replacesOnlyConnectionsUsedByRequests(SessionProtocol protocol) {
        final ConnectionEvents connections = new ConnectionEvents();
        try (ClientFactory factory = factoryBuilder(connections).idleTimeoutMillis(0)
                                                                .useHttp2Preface(false)
                                                                .build()) {
            final WebClient client = WebClient.builder(server.uri(protocol)).factory(factory).build();
            try (ClientRequestContextCaptor captor = Clients.newContextCaptor()) {
                assertThat(client.get("/").aggregate().join().status()).isEqualTo(HttpStatus.OK);
                assertThat(captor.get().log().whenComplete().join().sessionProtocol())
                        .isEqualTo(protocol == SessionProtocol.HTTP ? SessionProtocol.H2C : protocol);
            }

            await().untilAsserted(() -> assertThat(connections.closed()).isGreaterThanOrEqualTo(2));
            final List<ConnectionEvent> events = connections.events();
            final ConnectionEvent original = events.get(0);
            final ConnectionEvent replacement = events.get(1);
            assertThat(events).extracting(ConnectionEvent::toString)
                              .containsExactly("opened " + original.localPort,
                                               "opened " + replacement.localPort,
                                               "closed " + original.localPort,
                                               "closed " + replacement.localPort);
        }
    }

    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    @ParameterizedTest
    void waitsForReplacementPastConnectTimeout(SessionProtocol protocol) {
        final long slowConnectMillis = 4 * SHORT_CONNECT_TIMEOUT_MILLIS;
        final ConnectionEvents connections = new ConnectionEvents();
        final ClientFactoryBuilder builder = factoryBuilder(connections)
                .connectTimeoutMillis(SHORT_CONNECT_TIMEOUT_MILLIS)
                .idleTimeoutMillis(0)
                .option(ClientFactoryOptions.CHANNEL_PIPELINE_CUSTOMIZER,
                        onSecondChannel(pipeline -> pipeline.addFirst(
                                new SlowConnectHandler(slowConnectMillis))));
        try (ClientFactory factory = builder.build()) {
            final WebClient client = WebClient.builder(server.uri(protocol)).factory(factory).build();
            assertThat(client.get("/").aggregate().join().status()).isEqualTo(HttpStatus.OK);

            await().untilAsserted(() -> assertThat(connections.closed()).isOne());
            final List<ConnectionEvent> events = connections.events();
            assertThat(events).extracting(event -> event.open).containsExactly(true, true, false);
            assertThat(events.get(2).localPort).isEqualTo(events.get(0).localPort);
        }
    }

    @Test
    void connectionsRetiringTogetherShareOneReplacement() throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        // Keep the first replacement connecting while the second connection starts its replacement.
        final ClientFactoryBuilder builder = factoryBuilder(connections).idleTimeoutMillis(0).option(
                ClientFactoryOptions.CHANNEL_PIPELINE_CUSTOMIZER,
                afterSecondChannel(pipeline -> pipeline.addFirst(new SlowConnectHandler(SLOW_CONNECT_MILLIS)),
                                   new AtomicInteger()));
        try (ClientFactory factory = builder.build()) {
            final WebClient client =
                    WebClient.builder(oneStreamServer.uri(SessionProtocol.H2C)).factory(factory).build();
            // The server allows one stream per connection, so two concurrent requests open two connections
            // that reach their max age together.
            sendConcurrentRequests(client);
            await().untilAsserted(() -> assertThat(connections.closed()).isEqualTo(2));
            await().untilAsserted(() -> assertThat(connections.opened()).isGreaterThanOrEqualTo(3));
            Thread.sleep(200);
            assertThat(connections.opened())
                    .as("the second connection waits for the replacement that the first one started")
                    .isEqualTo(3);
        }
    }

    @Test
    void sharedReplacementUsesThePoolFallbackAfterFailure() throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        final AtomicInteger numChannels = new AtomicInteger();
        final AtomicBoolean failed = new AtomicBoolean();
        final AtomicBoolean fallbackAfterFailure = new AtomicBoolean();
        final ClientFactoryBuilder builder = factoryBuilder(connections).idleTimeoutMillis(0).option(
                ClientFactoryOptions.CHANNEL_PIPELINE_CUSTOMIZER, pipeline -> {
                    final int channelId = numChannels.incrementAndGet();
                    if (channelId == 3) {
                        pipeline.addFirst(new SlowConnectHandler(SLOW_CONNECT_MILLIS));
                        pipeline.addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelActive(ChannelHandlerContext ctx) {
                                failed.set(true);
                                ctx.close();
                            }
                        });
                    } else if (channelId == 4) {
                        fallbackAfterFailure.set(failed.get());
                    }
                });
        try (ClientFactory factory = builder.build()) {
            final WebClient client =
                    WebClient.builder(oneStreamServer.uri(SessionProtocol.H2C)).factory(factory).build();
            sendConcurrentRequests(client);
            await().untilAsserted(() -> assertThat(connections.closed()).isEqualTo(2));
            assertThat(connections.opened()).isEqualTo(3);
            assertThat(numChannels).hasValue(4);
            assertThat(fallbackAfterFailure).isTrue();
        }
    }

    @Test
    void webSocketConnectionRetiresAtItsMaxAge() throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        try (ClientFactory factory = factoryBuilder(connections).build()) {
            final WebSocketSession session =
                    WebSocketClient.builder(server.uri(SessionProtocol.H2C, SerializationFormat.WS))
                                   .factory(factory)
                                   .build()
                                   .connect("/ws")
                                   .join();
            Thread.sleep(MAX_CONNECTION_AGE_MILLIS + 300);
            final long sessionClosedNanos = System.nanoTime();
            session.outbound().close();
            session.inbound().abort();

            await().untilAsserted(() -> assertThat(connections.closed()).isOne());
            assertThat(connections.opened()).as("a WebSocket connection is not replaced").isOne();
            assertThat(TimeUnit.NANOSECONDS.toMillis(connections.events().get(1).nanoTime - sessionClosedNanos))
                    .as("the WebSocket connection retires at its max age instead of waiting for a replacement")
                    .isLessThan(MAX_CONNECTION_AGE_MILLIS / 2);
        }
    }

    private static ClientFactoryBuilder factoryBuilder(ConnectionPoolListener listener) {
        return ClientFactory.builder()
                            .connectionPoolListener(listener)
                            .connectTimeoutMillis(CONNECT_TIMEOUT_MILLIS)
                            .maxConnectionAgeMillis(MAX_CONNECTION_AGE_MILLIS)
                            // The timing assertions assume every connection retires at the same age.
                            .maxConnectionAgeJitterRate(0)
                            .replaceRetiringConnections(true)
                            .tlsNoVerify();
    }

    /**
     * Sends a request every 20 milliseconds and returns the indexes of the requests that waited for
     * a connection to be established instead of using a pooled one.
     */
    private static List<Integer> sendSteadyRequests(WebClient client, long durationMillis)
            throws InterruptedException {
        final List<Integer> requestsThatWaited = new ArrayList<>();
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(durationMillis);
        for (int i = 0; System.nanoTime() < deadlineNanos; i++) {
            final ClientRequestContext ctx;
            try (ClientRequestContextCaptor captor = Clients.newContextCaptor()) {
                assertThat(client.get("/").aggregate().join().status()).isEqualTo(HttpStatus.OK);
                ctx = captor.get();
            }
            if (ctx.log().whenComplete().join().connectionTimings() != null) {
                requestsThatWaited.add(i);
            }
            Thread.sleep(20);
        }
        return requestsThatWaited;
    }

    private static void sendConcurrentRequests(WebClient client) {
        final CompletableFuture<AggregatedHttpResponse> res1 = client.get("/short").aggregate();
        final CompletableFuture<AggregatedHttpResponse> res2 = client.get("/short").aggregate();
        assertThat(res1.join().status()).isEqualTo(HttpStatus.OK);
        assertThat(res2.join().status()).isEqualTo(HttpStatus.OK);
    }

    private static Consumer<ChannelPipeline> afterSecondChannel(Consumer<ChannelPipeline> customizer,
                                                                AtomicInteger numChannels) {
        return pipeline -> {
            if (numChannels.incrementAndGet() > 2) {
                customizer.accept(pipeline);
            }
        };
    }

    private static Consumer<ChannelPipeline> onSecondChannel(Consumer<ChannelPipeline> customizer) {
        final AtomicInteger numChannels = new AtomicInteger();
        return pipeline -> {
            if (numChannels.incrementAndGet() == 2) {
                customizer.accept(pipeline);
            }
        };
    }

    private static final class SlowConnectHandler extends ChannelOutboundHandlerAdapter {

        private final long delayMillis;

        SlowConnectHandler(long delayMillis) {
            this.delayMillis = delayMillis;
        }

        @Override
        public void connect(ChannelHandlerContext ctx, SocketAddress remoteAddress,
                            SocketAddress localAddress, ChannelPromise promise) {
            ctx.executor().schedule(() -> ctx.connect(remoteAddress, localAddress, promise),
                                    delayMillis, TimeUnit.MILLISECONDS);
        }
    }

    private static final class CloseOnActiveHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            ctx.close();
        }
    }

    private static final class ConnectionEvents implements ConnectionPoolListener {

        private final List<ConnectionEvent> events = new CopyOnWriteArrayList<>();

        List<ConnectionEvent> events() {
            return new ArrayList<>(events);
        }

        long opened() {
            return events.stream().filter(e -> e.open).count();
        }

        long closed() {
            return events.stream().filter(e -> !e.open).count();
        }

        @Override
        public void connectionOpen(SessionProtocol protocol, InetSocketAddress remoteAddr,
                                   InetSocketAddress localAddr, AttributeMap attrs) {
            events.add(new ConnectionEvent(true, localAddr.getPort()));
        }

        @Override
        public void connectionClosed(SessionProtocol protocol, InetSocketAddress remoteAddr,
                                     InetSocketAddress localAddr, AttributeMap attrs) {
            events.add(new ConnectionEvent(false, localAddr.getPort()));
        }
    }

    private static final class ConnectionEvent {

        final boolean open;
        final int localPort;
        final long nanoTime = System.nanoTime();

        ConnectionEvent(boolean open, int localPort) {
            this.open = open;
            this.localPort = localPort;
        }

        @Override
        public String toString() {
            return (open ? "opened " : "closed ") + localPort;
        }
    }
}
