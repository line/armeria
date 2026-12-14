/*
 * Copyright 2021 LINE Corporation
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

package com.linecorp.armeria.server.graphql;

import static net.javacrumbs.jsonunit.fluent.JsonFluentAssert.assertThatJson;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;

import org.dataloader.DataLoaderRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.client.websocket.WebSocketClient;
import com.linecorp.armeria.client.websocket.WebSocketSession;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.SerializationFormat;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.stream.AbortedStreamException;
import com.linecorp.armeria.common.stream.CancelledSubscriptionException;
import com.linecorp.armeria.common.stream.StreamMessage;
import com.linecorp.armeria.common.stream.StreamWriter;
import com.linecorp.armeria.common.util.UnmodifiableFuture;
import com.linecorp.armeria.common.websocket.WebSocket;
import com.linecorp.armeria.common.websocket.WebSocketFrame;
import com.linecorp.armeria.common.websocket.WebSocketFrameType;
import com.linecorp.armeria.common.websocket.WebSocketWriter;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

import graphql.ExecutionResult;
import graphql.schema.DataFetcher;
import graphql.schema.StaticDataFetcher;

class GraphqlServiceSubscriptionTest {

    private static AtomicReference<StreamMessage<String>> streamRef;

    @RegisterExtension
    static ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) throws Exception {
            final File graphqlSchemaFile =
                    new File(getClass().getResource("/testing/graphql/subscription.graphqls").toURI());
            final GraphqlService service =
                    GraphqlService.builder()
                                  .schemaFile(graphqlSchemaFile)
                                  .enableWebSocket(true)
                                  .runtimeWiring(c -> {
                                      final StaticDataFetcher bar = new StaticDataFetcher("bar");
                                      c.type("Query",
                                             typeWiring -> typeWiring.dataFetcher("foo", bar));
                                      c.type("Subscription",
                                             typeWiring -> typeWiring.dataFetcher("hello", dataFetcher())
                                                                     .dataFetcher("bye", notCompleting()));
                                  })
                                  .build();
            sb.service("/graphql", service);
        }
    };

    private static DataFetcher<Publisher<String>> dataFetcher() {
        return environment -> StreamMessage.of("Armeria");
    }

    private static DataFetcher<Publisher<String>> notCompleting() {
        return environment -> streamRef.get();
    }

    @BeforeEach
    void beforeEach() {
        streamRef = new AtomicReference<>(StreamMessage.streaming());
    }

    @Test
    void failedWriteCancelsAllSubscriptions() throws Exception {
        final ServiceRequestContext ctx = ServiceRequestContext.of(HttpRequest.of(HttpMethod.GET, "/graphql"));
        final WebSocketWriter out = WebSocket.streaming();
        final StreamWriter<ExecutionResult> first = StreamMessage.streaming();
        final StreamWriter<ExecutionResult> second = StreamMessage.streaming();
        subscribeBoth(ctx, out, first, second);

        ctx.eventLoop().submit(() -> {
            out.close();
            first.write(ExecutionResult.newExecutionResult().data("hello").build());
        }).get();

        for (StreamWriter<ExecutionResult> stream : List.of(first, second)) {
            assertThat(stream.whenComplete()).isCompletedExceptionally();
            assertThatThrownBy(() -> stream.whenComplete().join())
                    .hasCauseInstanceOf(CancelledSubscriptionException.class);
        }
    }

    @Test
    void cancellationCanCompleteAnotherSubscription() throws Exception {
        final ServiceRequestContext ctx = ServiceRequestContext.of(HttpRequest.of(HttpMethod.GET, "/graphql"));
        final WebSocketWriter out = WebSocket.streaming();
        final StreamWriter<ExecutionResult> first = StreamMessage.streaming();
        final StreamWriter<ExecutionResult> second = StreamMessage.streaming();
        final GraphqlWSSubProtocol protocol = subscribeBoth(ctx, out, first, second);

        final List<Throwable> causes = new ArrayList<>();
        ctx.eventLoop().submit(() -> {
            first.whenComplete().whenComplete((unused, cause) -> {
                causes.add(cause);
                second.close();
            });
            second.whenComplete().whenComplete((unused, cause) -> {
                causes.add(cause);
                first.close();
            });
            out.close();
            protocol.cancel();
        }).get();

        assertThat(causes).hasSize(2);
        assertThat(causes.get(0)).isInstanceOf(CancelledSubscriptionException.class);
        assertThat(causes.get(1)).isNull();
    }

    private static GraphqlWSSubProtocol subscribeBoth(
            ServiceRequestContext ctx, WebSocketWriter out, StreamWriter<ExecutionResult> first,
            StreamWriter<ExecutionResult> second) throws Exception {
        final GraphqlExecutor executor = (context, input) -> {
            final StreamWriter<ExecutionResult> stream = "first".equals(input.getOperationName()) ?
                                                         first : second;
            return UnmodifiableFuture.completedFuture(
                    ExecutionResult.newExecutionResult().data(stream).build());
        };
        final GraphqlWSSubProtocol protocol =
                new GraphqlWSSubProtocol(ctx, executor, unused -> new DataLoaderRegistry());
        ctx.eventLoop().submit(() -> {
            protocol.handleText("{\"type\":\"connection_init\"}", out);
            for (String id : List.of("first", "second")) {
                protocol.handleText("{\"type\":\"subscribe\",\"id\":\"" + id + "\",\"payload\":" +
                                    "{\"operationName\":\"" + id + "\",\"query\":\"subscription {hello}\"}}",
                                    out);
            }
        }).get();
        ctx.eventLoop().submit(() -> {
            assertThat(first.demand()).isPositive();
            assertThat(second.demand()).isPositive();
        }).get();
        return protocol;
    }

    @Test
    void cancellationDuringSendStopsFurtherRequests() throws Exception {
        final GraphqlSubProtocol protocol = mock(GraphqlSubProtocol.class);
        final ExecutionResultSubscriber subscriber = new ExecutionResultSubscriber("1", protocol);
        final Subscription subscription = mock(Subscription.class);
        subscriber.onSubscribe(subscription);
        verify(subscription).request(1);

        subscriber.onNext(ExecutionResult.newExecutionResult().data("first").build());
        verify(subscription, times(2)).request(1);

        final ExecutionResult second = ExecutionResult.newExecutionResult().data("second").build();
        doAnswer(invocation -> {
            subscriber.setCompleted();
            return null;
        }).when(protocol).sendResult("1", second);
        subscriber.onNext(second);

        verify(subscription).cancel();
        verifyNoMoreInteractions(subscription);
    }

    @Test
    void abortSubscriptionResolvedAfterWriterClosed() throws Exception {
        final ServiceRequestContext ctx = ServiceRequestContext.of(HttpRequest.of(HttpMethod.GET, "/graphql"));
        final CompletableFuture<ExecutionResult> result = new CompletableFuture<>();
        final GraphqlWSSubProtocol protocol =
                new GraphqlWSSubProtocol(ctx, (context, input) -> result, unused -> new DataLoaderRegistry());
        final WebSocketWriter out = WebSocket.streaming();
        ctx.eventLoop().submit(() -> {
            protocol.handleText("{\"type\":\"connection_init\"}", out);
            protocol.handleText("{\"type\":\"subscribe\",\"id\":\"1\"," +
                                "\"payload\":{\"query\":\"subscription {hello}\"}}", out);
            out.close();
        }).get();

        final StreamWriter<ExecutionResult> stream = StreamMessage.streaming();
        result.complete(ExecutionResult.newExecutionResult().data(stream).build());
        assertThat(ctx.eventLoop().submit(stream::demand).get()).isZero();
        assertThat(stream.whenComplete()).isCompletedExceptionally();
        assertThatThrownBy(() -> stream.whenComplete().join())
                .hasCauseInstanceOf(AbortedStreamException.class);
    }

    @Test
    void testSubscriptionOverHttp() {
        final HttpRequest request = HttpRequest.builder().post("/graphql")
                                               .content(MediaType.GRAPHQL, "subscription {hello}")
                                               .build();
        final AggregatedHttpResponse response = WebClient.of(server.httpUri())
                                                         .execute(request)
                                                         .aggregate().join();

        assertThat(response.status()).isEqualTo(HttpStatus.NOT_IMPLEMENTED);
        assertThatJson(response.contentUtf8())
                .node("errors[0].message")
                .isEqualTo("Use GraphQL over WebSocket for subscription");
    }

    @CsvSource({ "H1C", "H2C" })
    @ParameterizedTest
    void testSubscriptionOverWebSocketHttp1(SessionProtocol sessionProtocol) {
        final WebSocketClient webSocketClient =
                WebSocketClient.builder(server.uri(sessionProtocol, SerializationFormat.WS))
                               .subprotocols("graphql-transport-ws")
                               .build();
        final WebSocketSession webSocketSession = webSocketClient.connect("/graphql").join();
        final WebSocketWriter outbound = webSocketSession.outbound();

        final List<String> receivedEvents = new ArrayList<>();
        webSocketSession.inbound().subscribe(new TestSubscriber(receivedEvents));

        outbound.write("{\"type\":\"ping\"}");
        outbound.write("{\"type\":\"connection_init\"}");
        outbound.write(
                "{\"id\":\"1\",\"type\":\"subscribe\",\"payload\":{\"query\":\"subscription {hello}\"}}");

        await().until(() -> receivedEvents.size() >= 4);
        assertThatJson(receivedEvents.get(0)).node("type").isEqualTo("pong");
        assertThatJson(receivedEvents.get(1)).node("type").isEqualTo("connection_ack");
        assertThatJson(receivedEvents.get(2))
                .node("type").isEqualTo("next")
                .node("id").isEqualTo("\"1\"")
                .node("payload.data.hello").isEqualTo("Armeria");
        assertThatJson(receivedEvents.get(3))
                .node("type").isEqualTo("complete")
                .node("id").isEqualTo("\"1\"");
    }

    @Test
    void testSubscriptionCleanedUpWhenClosed() {
        final WebSocketClient webSocketClient =
                WebSocketClient.builder(server.uri(SessionProtocol.H1C, SerializationFormat.WS))
                               .subprotocols("graphql-transport-ws")
                               .build();
        final WebSocketSession webSocketSession = webSocketClient.connect("/graphql").join();
        final WebSocketWriter outbound = webSocketSession.outbound();

        final List<String> receivedEvents = new ArrayList<>();
        webSocketSession.inbound().subscribe(new TestSubscriber(receivedEvents));

        outbound.write("{\"type\":\"ping\"}");
        outbound.write("{\"type\":\"connection_init\"}");
        outbound.write(
                "{\"id\":\"1\",\"type\":\"subscribe\",\"payload\":{\"query\":\"subscription {bye}\"}}");
        // wait until the streamRef is subscribed
        await().untilAsserted(() -> assertThat(streamRef.get().demand()).isGreaterThan(0));
        outbound.close();

        await().untilAsserted(() -> assertThat(streamRef.get().whenComplete()).isDone());
        assertThatThrownBy(() -> streamRef.get().whenComplete().join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(CancelledSubscriptionException.class);
    }

    @Test
    void completeEventIdIsNotSplit() {
        final WebSocketClient webSocketClient =
                WebSocketClient.builder(server.uri(SessionProtocol.H1C, SerializationFormat.WS))
                               .subprotocols("graphql-transport-ws")
                               .build();
        final WebSocketSession webSocketSession = webSocketClient.connect("/graphql").join();
        final WebSocketWriter outbound = webSocketSession.outbound();

        final List<String> receivedEvents = new ArrayList<>();
        webSocketSession.inbound().subscribe(new TestSubscriber(receivedEvents));

        outbound.write("{\"type\":\"connection_init\"}");
        outbound.write(
                "{\"id\":\"1\\\",\\\"hehe\\\":\\\"hehe\", " +
                "\"type\":\"subscribe\",\"payload\":{\"query\":\"subscription {hello}\"}}");

        await().until(() -> receivedEvents.size() >= 3);
        assertThatJson(receivedEvents.get(0)).node("type").isEqualTo("connection_ack");
        assertThatJson(receivedEvents.get(1))
                .node("type").isEqualTo("next")
                .node("id").isEqualTo("\"1\\\",\\\"hehe\\\":\\\"hehe\"")
                .node("payload.data.hello").isEqualTo("Armeria");
        assertThatJson(receivedEvents.get(2))
                .node("type").isEqualTo("complete")
                // Before #5531, "hehe" was set as another property.
                .node("id").isEqualTo("\"1\\\",\\\"hehe\\\":\\\"hehe\"");
    }

    @SuppressWarnings("ReactiveStreamsSubscriberImplementation")
    private static class TestSubscriber implements Subscriber<WebSocketFrame> {

        private final List<String> receivedEvents;

        TestSubscriber(List<String> receivedEvents) {
            this.receivedEvents = receivedEvents;
        }

        @Override
        public void onSubscribe(Subscription s) {
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(WebSocketFrame webSocketFrame) {
            if (webSocketFrame.type() == WebSocketFrameType.TEXT) {
                receivedEvents.add(webSocketFrame.text());
            }
        }

        @Override
        public void onError(Throwable t) {}

        @Override
        public void onComplete() {}
    }
}
