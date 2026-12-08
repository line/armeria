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
import static org.awaitility.Awaitility.await;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.linecorp.armeria.client.websocket.WebSocketClient;
import com.linecorp.armeria.client.websocket.WebSocketSession;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.SerializationFormat;
import com.linecorp.armeria.common.SessionProtocol;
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
import io.netty.util.AttributeMap;

class ClientConnectionReplacementTest {

    private static final long MAX_CONNECTION_AGE_MILLIS = 1500;
    private static final long CONNECT_TIMEOUT_MILLIS = 1500;
    private static final long SLOW_CONNECT_MILLIS = 1000;
    private static final long SHORT_CONNECT_TIMEOUT_MILLIS = 500;
    private static final int MAX_NUM_REQUESTS_PER_CONNECTION = 20;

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

    @RegisterExtension
    static final ServerExtension otherServer = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.http(0);
            sb.idleTimeoutMillis(0);
            sb.service("/", (ctx, req) -> HttpResponse.of(HttpStatus.OK));
        }
    };

    @Test
    void disabledByDefault() {
        assertThat(ClientFactoryOptions.of().replaceRetiringConnections()).isFalse();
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
    void steadyTrafficNeverWaitsForAConnectionAtMaxNumRequests(SessionProtocol protocol) throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        final ClientFactoryBuilder builder =
                factoryBuilder(connections).maxConnectionAgeMillis(0)
                                           .maxNumRequestsPerConnection(MAX_NUM_REQUESTS_PER_CONNECTION);
        try (ClientFactory factory = builder.build()) {
            final WebClient client = WebClient.builder(server.uri(protocol)).factory(factory).build();
            final List<Integer> requestsThatWaited = sendSteadyRequests(client, 2000);

            assertThat(connections.closed())
                    .as("connections must still rotate at the max number of requests")
                    .isGreaterThanOrEqualTo(2);
            assertThat(requestsThatWaited)
                    .as("only the very first request may wait for a connection to be established")
                    .containsExactly(0);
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

    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    @ParameterizedTest
    void connectionNoRequestSelectsIsNotReplaced(SessionProtocol protocol) throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        try (ClientFactory factory = factoryBuilder(connections).build()) {
            final WebClient client = WebClient.builder(server.uri(protocol)).factory(factory).build();
            sendSteadyRequests(client, MAX_CONNECTION_AGE_MILLIS - 500);
            // After the max age, requests select a different endpoint, as when DNS changes or the endpoint
            // is removed from its group.
            final WebClient otherClient =
                    WebClient.builder(otherServer.uri(protocol)).factory(factory).build();
            Thread.sleep(700);
            sendSteadyRequests(otherClient, 500);

            await().untilAsserted(() -> assertThat(connections.closedTo(server.httpPort())).isOne());
            assertThat(connections.openedTo(server.httpPort()))
                    .as("a retiring connection that no request selects is not replaced")
                    .isOne();
        }
    }

    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    @ParameterizedTest
    void retiringConnectionWaitsForARequestForAtMostTheConnectTimeout(SessionProtocol protocol)
            throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        final ClientFactoryBuilder builder =
                // Without an idle timeout, only the replacement timeout can close the idle connection.
                factoryBuilder(connections).connectTimeoutMillis(SHORT_CONNECT_TIMEOUT_MILLIS)
                                           .idleTimeoutMillis(0);
        try (ClientFactory factory = builder.build()) {
            final WebClient client = WebClient.builder(server.uri(protocol)).factory(factory).build();
            sendSteadyRequests(client, 100);

            await().atMost(Duration.ofMillis(MAX_CONNECTION_AGE_MILLIS + 2 * SHORT_CONNECT_TIMEOUT_MILLIS))
                   .untilAsserted(() -> assertThat(connections.closed()).isOne());
            final List<ConnectionEvent> events = connections.events();
            assertThat(TimeUnit.NANOSECONDS.toMillis(events.get(1).nanoTime - events.get(0).nanoTime))
                    .as("a retiring connection that no request selects closes within the connect timeout")
                    .isBetween(MAX_CONNECTION_AGE_MILLIS,
                               MAX_CONNECTION_AGE_MILLIS + SHORT_CONNECT_TIMEOUT_MILLIS + 300);
            assertThat(connections.opened()).as("no request selected it, so it is not replaced").isOne();
        }
    }

    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    @ParameterizedTest
    void slowReplacementDelaysRetirementByAtMostTheConnectTimeout(SessionProtocol protocol)
            throws Exception {
        final long slowConnectMillis = 6 * SHORT_CONNECT_TIMEOUT_MILLIS;
        final ConnectionEvents connections = new ConnectionEvents();
        final ClientFactoryBuilder builder =
                factoryBuilder(connections)
                        .connectTimeoutMillis(SHORT_CONNECT_TIMEOUT_MILLIS)
                        .option(ClientFactoryOptions.CHANNEL_PIPELINE_CUSTOMIZER,
                                onSecondChannel(pipeline -> pipeline.addFirst(
                                        new SlowConnectHandler(slowConnectMillis))));
        try (ClientFactory factory = builder.build()) {
            final WebClient client = WebClient.builder(server.uri(protocol)).factory(factory).build();
            sendSteadyRequests(client, MAX_CONNECTION_AGE_MILLIS + 200);

            await().untilAsserted(() -> assertThat(connections.closed()).isGreaterThanOrEqualTo(1));
            final List<ConnectionEvent> events = connections.events();
            final ConnectionEvent firstOpened = events.get(0);
            final ConnectionEvent firstClosed =
                    events.stream().filter(e -> !e.open).findFirst().get();
            assertThat(firstClosed.localPort).isEqualTo(firstOpened.localPort);
            assertThat(TimeUnit.NANOSECONDS.toMillis(firstClosed.nanoTime - firstOpened.nanoTime))
                    .as("the retiring connection stops waiting once the attempt exceeds the connect timeout")
                    .isLessThan(MAX_CONNECTION_AGE_MILLIS + 2 * SHORT_CONNECT_TIMEOUT_MILLIS + 300);
        }
    }

    @Test
    void connectionsRetiringTogetherShareOneReplacement() throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        // Keep the first replacement connecting while the second connection starts its replacement.
        final ClientFactoryBuilder builder = factoryBuilder(connections).option(
                ClientFactoryOptions.CHANNEL_PIPELINE_CUSTOMIZER,
                afterSecondChannel(pipeline -> pipeline.addFirst(new SlowConnectHandler(SLOW_CONNECT_MILLIS)),
                                   new AtomicInteger()));
        try (ClientFactory factory = builder.build()) {
            final WebClient client =
                    WebClient.builder(oneStreamServer.uri(SessionProtocol.H2C)).factory(factory).build();
            // The server allows one stream per connection, so two concurrent requests open two connections
            // that reach their max age together.
            sendConcurrentRequests(client);
            sleepUntilJustAfterMaxAge(connections);
            // Each retiring connection gets a request and starts a replacement.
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
    void failedSharedReplacementIsNotRetried() throws Exception {
        final ConnectionEvents connections = new ConnectionEvents();
        final AtomicInteger numChannels = new AtomicInteger();
        final ClientFactoryBuilder builder = factoryBuilder(connections).option(
                ClientFactoryOptions.CHANNEL_PIPELINE_CUSTOMIZER,
                afterSecondChannel(pipeline -> {
                    pipeline.addFirst(new SlowConnectHandler(SLOW_CONNECT_MILLIS));
                    pipeline.addLast(new CloseOnActiveHandler());
                }, numChannels));
        try (ClientFactory factory = builder.build()) {
            final WebClient client =
                    WebClient.builder(oneStreamServer.uri(SessionProtocol.H2C)).factory(factory).build();
            sendConcurrentRequests(client);
            sleepUntilJustAfterMaxAge(connections);
            // Both retiring connections wait for the same replacement attempt, which fails.
            sendConcurrentRequests(client);

            await().untilAsserted(() -> assertThat(connections.closed()).isEqualTo(2));
            Thread.sleep(200);
            assertThat(numChannels)
                    .as("the failed replacement is not retried for the connection that shared it")
                    .hasValue(3);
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

    /**
     * Sleeps until just after the connections opened so far reach their max age, and before the idle
     * timeout, which is capped at the max age, closes them.
     */
    private static void sleepUntilJustAfterMaxAge(ConnectionEvents connections) throws InterruptedException {
        final List<ConnectionEvent> events = connections.events();
        final long lastOpenedNanos = events.get(events.size() - 1).nanoTime;
        final long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastOpenedNanos);
        Thread.sleep(MAX_CONNECTION_AGE_MILLIS + 50 - elapsedMillis);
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

        long openedTo(int remotePort) {
            return events.stream().filter(e -> e.open && e.remotePort == remotePort).count();
        }

        long closedTo(int remotePort) {
            return events.stream().filter(e -> !e.open && e.remotePort == remotePort).count();
        }

        @Override
        public void connectionOpen(SessionProtocol protocol, InetSocketAddress remoteAddr,
                                   InetSocketAddress localAddr, AttributeMap attrs) {
            events.add(new ConnectionEvent(true, localAddr.getPort(), remoteAddr.getPort()));
        }

        @Override
        public void connectionClosed(SessionProtocol protocol, InetSocketAddress remoteAddr,
                                     InetSocketAddress localAddr, AttributeMap attrs) {
            events.add(new ConnectionEvent(false, localAddr.getPort(), remoteAddr.getPort()));
        }
    }

    private static final class ConnectionEvent {

        final boolean open;
        final int localPort;
        final int remotePort;
        final long nanoTime = System.nanoTime();

        ConnectionEvent(boolean open, int localPort, int remotePort) {
            this.open = open;
            this.localPort = localPort;
            this.remotePort = remotePort;
        }

        @Override
        public String toString() {
            return (open ? "opened " : "closed ") + localPort;
        }
    }
}
