/*
 * Copyright 2018 LINE Corporation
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

import static com.linecorp.armeria.internal.testing.Http2ByteUtil.handleInitialExchange;
import static com.linecorp.armeria.internal.testing.Http2ByteUtil.newClientFactory;
import static com.linecorp.armeria.internal.testing.Http2ByteUtil.readFrame;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.testing.junit5.common.EventLoopExtension;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.codec.http2.Http2FrameTypes;

@Timeout(10)
class Http2GoAwayTest {

    @RegisterExtension
    static final EventLoopExtension eventLoop = new EventLoopExtension();

    /**
     * Server sends a GOAWAY frame after finishing all streams.
     */
    @ParameterizedTest
    @ValueSource(ints = { 3, Integer.MAX_VALUE })
    void streamEndsBeforeGoAway(int lastStreamId) throws Exception {
        try (ServerSocket ss = new ServerSocket(0);
             ClientFactory clientFactory = ClientFactory.builder()
                                                        .useHttp2Preface(true)
                                                        .http2InitialConnectionWindowSize(
                                                                Http2CodecUtil.DEFAULT_WINDOW_SIZE)
                                                        .http2InitialStreamWindowSize(
                                                                Http2CodecUtil.DEFAULT_WINDOW_SIZE)
                                                        .workerGroup(eventLoop.get(), false)
                                                        .idleTimeoutMillis(0)
                                                        .pingIntervalMillis(0)
                                                        .maxConnectionAgeMillis(0)
                                                        .maxNumRequestsPerConnection(0)
                                                        .build()) {

            final int port = ss.getLocalPort();

            final WebClient client = WebClient.builder("h2c://127.0.0.1:" + port)
                                              .factory(clientFactory)
                                              .build();
            final CompletableFuture<AggregatedHttpResponse> future = client.get("/").aggregate();

            try (Socket s = ss.accept()) {
                s.setSoTimeout(5000);
                final InputStream in = s.getInputStream();
                final BufferedOutputStream bos = new BufferedOutputStream(s.getOutputStream());
                handleInitialExchange(in, bos);

                // Read a HEADERS frame.
                assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.HEADERS);

                // Send a HEADERS frame to finish the response followed by a GOAWAY frame.
                bos.write(new byte[] {
                        0x00, 0x00, 0x06, 0x01, 0x25, 0x00, 0x00, 0x00, 0x03,
                        0x00, 0x00, 0x00, 0x00, 0x0f, (byte) 0x88
                });
                final DataOutputStream out = new DataOutputStream(bos);
                out.write(new byte[] { 0, 0, 8, 7, 0, 0, 0, 0, 0 });
                out.writeInt(lastStreamId);
                out.writeInt(0);
                bos.flush();

                // Read a GOAWAY frame.
                assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.GO_AWAY);

                // Request should not fail.
                future.join();

                // The connection should be closed by the client because there is no pending request.
                assertThat(in.read()).isEqualTo(-1);
            }
        }
    }

    /**
     * Server sends GOAWAY before finishing all streams.
     */
    @ParameterizedTest
    @ValueSource(ints = { 3, Integer.MAX_VALUE })
    void streamEndsAfterGoAway(int lastStreamId) throws Exception {
        try (ServerSocket ss = new ServerSocket(0);
             ClientFactory clientFactory = newClientFactory(eventLoop.get())) {

            final int port = ss.getLocalPort();

            final WebClient client = WebClient.builder("h2c://127.0.0.1:" + port)
                                              .factory(clientFactory)
                                              .build();
            final CompletableFuture<AggregatedHttpResponse> future = client.get("/").aggregate();

            try (Socket s = ss.accept()) {
                s.setSoTimeout(5000);
                final InputStream in = s.getInputStream();
                final BufferedOutputStream bos = new BufferedOutputStream(s.getOutputStream());
                handleInitialExchange(in, bos);

                // Read a HEADERS frame.
                assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.HEADERS);

                // Send a GOAWAY frame first followed by a HEADERS frame.
                final DataOutputStream out = new DataOutputStream(bos);
                out.write(new byte[] { 0, 0, 8, 7, 0, 0, 0, 0, 0 });
                out.writeInt(lastStreamId);
                out.writeInt(0);
                bos.write(new byte[] {
                        0x00, 0x00, 0x06, 0x01, 0x25, 0x00, 0x00, 0x00, 0x03,
                        0x00, 0x00, 0x00, 0x00, 0x0f, (byte) 0x88
                });
                bos.flush();

                // Read a GOAWAY frame.
                assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.GO_AWAY);

                // Request should not fail.
                future.join();

                // The connection should be closed by the client because there is no pending request.
                assertThat(in.read()).isEqualTo(-1);
            }
        }
    }

    @Test
    void replacementRetiresAfterInitialGracefulGoAway() throws Exception {
        try (ServerSocket ss = new ServerSocket(0);
             ClientFactory factory = ClientFactory.builder()
                                                  .useHttp2Preface(true)
                                                  .http2InitialConnectionWindowSize(
                                                          Http2CodecUtil.DEFAULT_WINDOW_SIZE)
                                                  .http2InitialStreamWindowSize(
                                                          Http2CodecUtil.DEFAULT_WINDOW_SIZE)
                                                  .workerGroup(eventLoop.get(), false)
                                                  .idleTimeoutMillis(0)
                                                  .maxConnectionAgeMillis(1500)
                                                  .maxConnectionAgeJitterRate(0)
                                                  .replaceRetiringConnections(true)
                                                  .build()) {
            ss.setSoTimeout(5000);
            final WebClient client = WebClient.builder("h2c://127.0.0.1:" + ss.getLocalPort())
                                              .factory(factory)
                                              .build();
            final CompletableFuture<AggregatedHttpResponse> response = client.get("/").aggregate();
            try (Socket original = ss.accept()) {
                original.setSoTimeout(5000);
                final InputStream in = original.getInputStream();
                final BufferedOutputStream out = new BufferedOutputStream(original.getOutputStream());
                handleInitialExchange(in, out);
                assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.HEADERS);

                try (Socket replacement = ss.accept()) {
                    replacement.setSoTimeout(5000);
                    handleInitialExchange(replacement.getInputStream(),
                                          new BufferedOutputStream(replacement.getOutputStream()));
                    await().untilAsserted(() -> assertThat(factory.numConnections()).isEqualTo(2));

                    out.write(new byte[] {
                            0x00, 0x00, 0x08, 0x07, 0x00, 0x00, 0x00, 0x00, 0x00,
                            0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff, // lastStreamId = Integer.MAX_VALUE
                            0x00, 0x00, 0x00, 0x00
                    });
                    out.write(new byte[] {
                            0x00, 0x00, 0x06, 0x01, 0x25, 0x00, 0x00, 0x00, 0x03,
                            0x00, 0x00, 0x00, 0x00, 0x0f, (byte) 0x88
                    });
                    out.flush();

                    response.join();
                    assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.GO_AWAY);
                    assertThat(in.read()).isEqualTo(-1);
                }
            }
        }
    }

    @Test
    void pingTimeoutClosesUnhealthyConnectionWhileReplacementConnects() throws Exception {
        final AtomicInteger numChannels = new AtomicInteger();
        final CompletableFuture<ChannelPromise> replacementConnect = new CompletableFuture<>();
        final Consumer<ChannelPipeline> holdReplacement = pipeline -> {
            if (numChannels.incrementAndGet() == 2) {
                pipeline.addFirst(new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void connect(ChannelHandlerContext ctx, SocketAddress remote,
                                        SocketAddress local, ChannelPromise promise) {
                        replacementConnect.complete(promise);
                    }
                });
            }
        };
        try (ServerSocket server = new ServerSocket(0);
             ClientFactory factory = ClientFactory.builder()
                                                  .useHttp2Preface(true)
                                                  .http2InitialConnectionWindowSize(
                                                          Http2CodecUtil.DEFAULT_WINDOW_SIZE)
                                                  .http2InitialStreamWindowSize(
                                                          Http2CodecUtil.DEFAULT_WINDOW_SIZE)
                                                  .workerGroup(eventLoop.get(), false)
                                                  .connectTimeoutMillis(10000)
                                                  .idleTimeoutMillis(0)
                                                  .pingIntervalMillis(1500)
                                                  .maxConnectionAgeMillis(1200)
                                                  .maxConnectionAgeJitterRate(0)
                                                  .replaceRetiringConnections(true)
                                                  .option(ClientFactoryOptions.CHANNEL_PIPELINE_CUSTOMIZER,
                                                          holdReplacement)
                                                  .build()) {
            server.setSoTimeout(5000);
            final WebClient client = WebClient.builder("h2c://127.0.0.1:" + server.getLocalPort())
                                              .factory(factory)
                                              .build();
            final CompletableFuture<AggregatedHttpResponse> response = client.get("/").aggregate();
            try (Socket original = server.accept()) {
                original.setSoTimeout(5000);
                final InputStream in = original.getInputStream();
                handleInitialExchange(in, new BufferedOutputStream(original.getOutputStream()));
                assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.HEADERS);

                final ChannelPromise replacement = replacementConnect.get(5, TimeUnit.SECONDS);
                try {
                    // Leave the replacement pending and withhold the original PING ACK.
                    assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.PING);
                    assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.GO_AWAY);
                    assertThat(in.read()).isEqualTo(-1);
                    assertThatThrownBy(response::join).isInstanceOf(CompletionException.class);
                    assertThat(replacement.isDone()).isFalse();
                } finally {
                    replacement.tryFailure(new ClosedChannelException());
                    replacement.channel().close();
                }
            }
        }
    }

    /**
     * Client sends two requests whose streamIds are 3 and 5 respectively. Server sends a GOAWAY frame
     * whose lastStreamId is 3. The request with streamId 5 should fail.
     */
    @Test
    void streamGreaterThanLastStreamId() throws Exception {
        try (ServerSocket ss = new ServerSocket(0);
             ClientFactory clientFactory = newClientFactory(eventLoop.get())) {

            final int port = ss.getLocalPort();

            final WebClient client = WebClient.builder("h2c://127.0.0.1:" + port)
                                              .factory(clientFactory)
                                              .build();
            final CompletableFuture<AggregatedHttpResponse> future1 = client.get("/").aggregate();
            try (Socket s = ss.accept()) {

                final InputStream in = s.getInputStream();
                final BufferedOutputStream bos = new BufferedOutputStream(s.getOutputStream());
                handleInitialExchange(in, bos);

                // Read a HEADERS frame.
                assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.HEADERS);

                // Send the second request.
                final CompletableFuture<AggregatedHttpResponse> future2 = client.get("/").aggregate();

                // Read a HEADERS frame for the second request.
                assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.HEADERS);

                // Send a GOAWAY frame.
                bos.write(new byte[] {
                        0x00, 0x00, 0x08, 0x07, 0x00, 0x00, 0x00, 0x00, 0x00,
                        0x00, 0x00, 0x00, 0x03, // lastStreamId = 3
                        0x00, 0x00, 0x00, 0x00  // errorCode = 0
                });
                bos.flush();

                // The second request should fail with UnprocessedRequestException
                // which has a cause of GoAwayReceivedException.
                assertThatThrownBy(future2::join).isInstanceOf(CompletionException.class)
                                                 .hasCauseInstanceOf(UnprocessedRequestException.class)
                                                 .hasRootCauseInstanceOf(GoAwayReceivedException.class);

                // The first request should not fail.
                assertThat(future1).isNotDone();

                // Read a GOAWAY frame.
                assertThat(readFrame(in).getByte(3)).isEqualTo(Http2FrameTypes.GO_AWAY);

                // Send a HEADERS frame for the first request.
                bos.write(new byte[] {
                        0x00, 0x00, 0x06, 0x01, 0x25, 0x00, 0x00, 0x00, 0x03,
                        0x00, 0x00, 0x00, 0x00, 0x0f, (byte) 0x88
                });
                bos.flush();

                // Request should not fail.
                future1.join();

                // The connection should be closed by the client because there is no pending request.
                assertThat(in.read()).isEqualTo(-1);
            }
        }
    }
}
