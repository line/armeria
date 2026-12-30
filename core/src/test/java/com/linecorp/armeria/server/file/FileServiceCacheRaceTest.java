/*
 * Copyright 2026 LY Corporation
 *
 * LY Corporation licenses this file to you under the Apache License,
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
package com.linecorp.armeria.server.file;

import static com.linecorp.armeria.server.file.FileServiceTest.baseResourceDir;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.base.Strings;
import com.google.common.io.Resources;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpHeaders;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.util.UnmodifiableFuture;
import com.linecorp.armeria.server.HttpService;
import com.linecorp.armeria.server.Server;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

/**
 * Verifies that cached content stays readable across concurrent cache and service replacements.
 */
class FileServiceCacheRaceTest {

    private static final int CONCURRENCY = 32;

    // Large enough for the aggregation of concurrent requests to overlap, but small enough to stay under
    // the default 'maxCacheEntrySizeBytes' (64KiB) so that the files are cached at all.
    private static final String FOO_CONTENT = Strings.repeat("foo0123456789abcdef\n", 3000);
    private static final String BAR_CONTENT = Strings.repeat("bar0123456789abcdef\n", 3000);

    @TempDir
    Path tmpDir;

    @BeforeEach
    void createFiles() throws IOException {
        Files.write(tmpDir.resolve("foo.html"), FOO_CONTENT.getBytes(UTF_8));
        Files.write(tmpDir.resolve("bar.html"), BAR_CONTENT.getBytes(UTF_8));
    }

    /**
     * When many requests hit the same path while the entry cache is still empty, they all miss the cache and
     * each of them stores its own aggregated file. Responses must survive concurrent replacements.
     */
    @RepeatedTest(4)
    void concurrentColdCacheMissesAreServedIntact() {
        final RecordingHttpVfs vfs = new RecordingHttpVfs(HttpVfs.of(tmpDir));
        // Hold every aggregation until all of them are in flight, so that the first request cannot
        // populate the cache for the rest.
        vfs.gateAggregations(CONCURRENCY);
        try (TestServer server = TestServer.of(FileService.of(vfs))) {
            assertAllServedIntact(server.client(), "/foo.html", FOO_CONTENT);
            // A subsequent hit must reuse the last entry.
            assertServedIntact(server.client().get("/foo.html").aggregate().join(), FOO_CONTENT);
            assertThat(vfs.contents).hasSize(CONCURRENCY).noneMatch(HttpData::isPooled);
        }
    }

    /**
     * The same lifetime problem, reached through size-based eviction rather than a replacement: an entry is
     * evicted as soon as the other path is cached.
     */
    @Test
    void concurrentRequestsAreServedIntactWhileTheCachedFileIsEvicted() {
        final RecordingHttpVfs vfs = new RecordingHttpVfs(HttpVfs.of(tmpDir));
        // 'maximumSize=1' makes a request for one path evict the entry the other path is serving.
        try (TestServer server = TestServer.of(FileService.builder(vfs)
                                                          .entryCacheSpec("maximumSize=1")
                                                          .build())) {
            final WebClient client = server.client();
            assertServedIntact(client.get("/foo.html").aggregate().join(), FOO_CONTENT);

            final BlockingPoint blockingPoint = vfs.blockNextToHttpFile();
            final CompletableFuture<AggregatedHttpResponse> oldResponse =
                    client.get("/foo.html").aggregate();
            blockingPoint.awaitEntered();
            try {
                assertServedIntact(client.get("/bar.html").aggregate().join(), BAR_CONTENT);
                final int aggregationsBeforeEviction = vfs.contents.size();
                // Caffeine evicts on its own maintenance thread, so wait until '/foo.html' really left the
                // cache: it is gone once a fresh request has to aggregate the file again.
                await().untilAsserted(() -> {
                    client.get("/foo.html").aggregate().join();
                    assertThat(vfs.contents).hasSizeGreaterThan(aggregationsBeforeEviction);
                });
            } finally {
                blockingPoint.resume();
            }
            assertServedIntact(oldResponse.join(), FOO_CONTENT);
        }
    }

    /**
     * A file whose attributes changed on disk makes the cached entry out of date, so it is invalidated and
     * re-cached while the responses that were serving it are still in flight.
     */
    @Test
    void concurrentRequestsAreServedIntactWhileTheCachedFileIsUpdated() throws IOException {
        final RecordingHttpVfs vfs = new RecordingHttpVfs(HttpVfs.of(tmpDir));
        try (TestServer server = TestServer.of(FileService.builder(vfs).build())) {
            final WebClient client = server.client();
            assertServedIntact(client.get("/foo.html").aggregate().join(), FOO_CONTENT);

            final BlockingPoint blockingPoint = vfs.blockNextToHttpFile();
            final CompletableFuture<AggregatedHttpResponse> oldResponse =
                    client.get("/foo.html").aggregate();
            blockingPoint.awaitEntered();
            try {
                final Path fooPath = tmpDir.resolve("foo.html");
                final long oldLastModifiedMillis = Files.getLastModifiedTime(fooPath).toMillis();
                Files.write(fooPath, BAR_CONTENT.getBytes(UTF_8));
                Files.setLastModifiedTime(fooPath, FileTime.fromMillis(oldLastModifiedMillis + 5000));

                assertServedIntact(client.get("/foo.html").aggregate().join(), BAR_CONTENT);
            } finally {
                blockingPoint.resume();
            }
            assertServedIntact(oldResponse.join(), FOO_CONTENT);
        }
    }

    @Test
    void replacingServiceDoesNotLeavePooledContentOrInterruptPendingReads() {
        final RecordingHttpVfs vfs = new RecordingHttpVfs(HttpVfs.of(tmpDir));
        try (TestServer server = TestServer.of(FileService.of(vfs))) {
            final WebClient client = server.client();
            assertServedIntact(client.get("/foo.html").aggregate().join(), FOO_CONTENT);
            final BlockingPoint point = vfs.blockNextToHttpFile();
            final CompletableFuture<AggregatedHttpResponse> pending = client.get("/foo.html").aggregate();
            point.awaitEntered();
            try {
                server.server.reconfigure(sb -> sb.serviceUnder("/", FileService.of(tmpDir)));
                assertServedIntact(client.get("/bar.html").aggregate().join(), BAR_CONTENT);
                assertThat(vfs.contents).hasSize(1).noneMatch(HttpData::isPooled);
            } finally {
                point.resume();
            }
            assertServedIntact(pending.join(), FOO_CONTENT);
        }
    }

    @Test
    void sharedPooledFileRemainsOwnedByTheVfs() {
        final ByteBuf buf = ByteBufAllocator.DEFAULT.buffer().writeBytes(FOO_CONTENT.getBytes(UTF_8));
        try (HttpData content = HttpData.wrap(buf)) {
            final HttpFile file = HttpFile.of(content);
            final HttpVfs vfs = new AbstractHttpVfs() {
                @Deprecated
                @Override
                public HttpFile get(Executor fileReadExecutor, String path, Clock clock,
                                    @Nullable String contentEncoding, HttpHeaders additionalHeaders) {
                    return file;
                }

                @Override
                public String meterTag() {
                    return "shared";
                }
            };
            try (TestServer server = TestServer.of(FileService.of(vfs))) {
                final WebClient client = server.client();
                assertServedIntact(client.get("/foo.html").aggregate().join(), FOO_CONTENT);
                assertServedIntact(client.get("/foo.html").aggregate().join(), FOO_CONTENT);
            }
            assertThat(buf.refCnt()).isOne();
        }
        assertThat(buf.refCnt()).isZero();
    }

    @Test
    void failedDecompressionDoesNotCacheCorruptContent() throws IOException {
        final byte[] gzip = Resources.toByteArray(Resources.getResource(baseResourceDir + "foo/foo.txt.gz"));
        final byte[] corrupt = gzip.clone();
        corrupt[0] = 0; // Break the gzip magic number without changing the file size.
        final Path path = Files.write(tmpDir.resolve("foo.txt.gz"), corrupt);
        final FileTime lastModified = Files.getLastModifiedTime(path);

        try (TestServer server = TestServer.of(FileService.builder(tmpDir)
                                                          .serveCompressedFiles(true)
                                                          .autoDecompress(true)
                                                          .build())) {
            final WebClient client = server.client();
            client.get("/foo.txt").aggregate().join();

            // Keep the file attributes unchanged so a stale cache entry would still be used.
            Files.write(path, gzip);
            Files.setLastModifiedTime(path, lastModified);
            assertServedIntact(client.get("/foo.txt").aggregate().join(), "foo");
        }
    }

    /**
     * A file that is small enough to cache while compressed can outgrow {@code maxCacheEntrySizeBytes} once
     * it is decompressed, in which case it is served without being cached and belongs to its request alone.
     */
    @Test
    void aDecompressedFileTooLargeToCacheIsServedIntact() throws IOException {
        final int maxCacheEntrySizeBytes = 1024;
        final String quxContent = Strings.repeat("qux0123456789abcdef\n", 5000);
        final Path quxPath = tmpDir.resolve("qux.html.gz");
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(quxPath))) {
            out.write(quxContent.getBytes(UTF_8));
        }
        // Small enough to cache while compressed, too large to cache once decompressed.
        assertThat(Files.size(quxPath)).isLessThan(maxCacheEntrySizeBytes);
        assertThat(quxContent.length()).isGreaterThan(maxCacheEntrySizeBytes);

        try (TestServer server = TestServer.of(FileService.builder(tmpDir)
                                                          .serveCompressedFiles(true)
                                                          .autoDecompress(true)
                                                          .maxCacheEntrySizeBytes(maxCacheEntrySizeBytes)
                                                          .build())) {
            assertServedIntact(server.client().get("/qux.html").aggregate().join(), quxContent);
        }
    }

    private static void assertServedIntact(AggregatedHttpResponse res, String expectedContent) {
        final HttpStatus status = res.status();
        final String content = res.contentUtf8();
        assertThat(status).withFailMessage("%s%n%s", status, content).isSameAs(HttpStatus.OK);
        assertThat(content).isEqualTo(expectedContent);
    }

    private static void assertAllServedIntact(WebClient client, String path, String expectedContent) {
        final List<CompletableFuture<AggregatedHttpResponse>> futures = new ArrayList<>();
        for (int i = 0; i < CONCURRENCY; i++) {
            futures.add(client.get(path).aggregate());
        }
        for (CompletableFuture<AggregatedHttpResponse> future : futures) {
            assertServedIntact(future.join(), expectedContent);
        }
    }

    private static final class RecordingHttpVfs implements HttpVfs {

        private final HttpVfs delegate;
        final List<HttpData> contents = new CopyOnWriteArrayList<>();
        private final AtomicReference<BlockingPoint> nextToHttpFile = new AtomicReference<>();
        private final AtomicReference<Gate> aggregationGate = new AtomicReference<>();

        RecordingHttpVfs(HttpVfs delegate) {
            this.delegate = delegate;
        }

        void gateAggregations(int count) {
            aggregationGate.set(new Gate(count));
        }

        BlockingPoint blockNextToHttpFile() {
            final BlockingPoint blockingPoint = new BlockingPoint();
            if (!nextToHttpFile.compareAndSet(null, blockingPoint)) {
                throw new IllegalStateException("a blocking point is already installed");
            }
            return blockingPoint;
        }

        @Deprecated
        @Override
        public HttpFile get(Executor fileReadExecutor, String path, Clock clock,
                            @Nullable String contentEncoding, HttpHeaders additionalHeaders) {
            return new RecordingHttpFile(
                    delegate.get(fileReadExecutor, path, clock, contentEncoding, additionalHeaders));
        }

        @Override
        public HttpFile get(Executor fileReadExecutor, String path, Clock clock,
                            @Nullable String contentEncoding, HttpHeaders additionalHeaders,
                            MediaTypeResolver mediaTypeResolver) {
            return new RecordingHttpFile(delegate.get(fileReadExecutor, path, clock, contentEncoding,
                                                      additionalHeaders, mediaTypeResolver));
        }

        @Override
        public CompletableFuture<Boolean> canList(Executor fileReadExecutor, String path) {
            return delegate.canList(fileReadExecutor, path);
        }

        @Override
        public CompletableFuture<List<String>> list(Executor fileReadExecutor, String path) {
            return delegate.list(fileReadExecutor, path);
        }

        @Override
        public String meterTag() {
            return delegate.meterTag();
        }

        private final class RecordingHttpFile implements HttpFile {

            private final HttpFile delegate;

            RecordingHttpFile(HttpFile delegate) {
                this.delegate = delegate;
            }

            @Override
            public CompletableFuture<HttpFileAttributes> readAttributes(Executor fileReadExecutor) {
                return delegate.readAttributes(fileReadExecutor);
            }

            @Override
            public CompletableFuture<ResponseHeaders> readHeaders(Executor fileReadExecutor) {
                return delegate.readHeaders(fileReadExecutor);
            }

            @Override
            public CompletableFuture<HttpResponse> read(Executor fileReadExecutor, ByteBufAllocator alloc) {
                return delegate.read(fileReadExecutor, alloc);
            }

            @Override
            public CompletableFuture<AggregatedHttpFile> aggregate(Executor fileReadExecutor) {
                return delegate.aggregate(fileReadExecutor).thenCompose(agg -> {
                    final HttpData content = agg.content();
                    if (content != null) {
                        contents.add(content);
                    }
                    final AggregatedHttpFile file = new BlockingAggregatedHttpFile(agg);
                    final Gate gate = aggregationGate.get();
                    if (gate == null) {
                        return UnmodifiableFuture.completedFuture(file);
                    }
                    // Resume on the read executor, so that the requests really run in parallel
                    // instead of serially on whichever thread opened the gate.
                    return gate.arrive().thenApplyAsync(unused -> file, fileReadExecutor);
                });
            }

            @Override
            public CompletableFuture<AggregatedHttpFile> aggregateWithPooledObjects(
                    Executor fileReadExecutor, ByteBufAllocator alloc) {
                throw new AssertionError("FileService must not cache pooled content");
            }

            @Override
            public HttpService asService() {
                return delegate.asService();
            }
        }

        private final class BlockingAggregatedHttpFile implements AggregatedHttpFile {

            private final AggregatedHttpFile delegate;

            BlockingAggregatedHttpFile(AggregatedHttpFile delegate) {
                this.delegate = delegate;
            }

            @Override
            public @Nullable HttpFileAttributes attributes() {
                return delegate.attributes();
            }

            @Override
            public @Nullable ResponseHeaders headers() {
                return delegate.headers();
            }

            @Override
            public @Nullable HttpData content() {
                return delegate.content();
            }

            @Override
            public HttpFile toHttpFile() {
                final BlockingPoint blockingPoint = nextToHttpFile.getAndSet(null);
                final HttpFile file = delegate.toHttpFile();
                if (blockingPoint == null) {
                    return file;
                }
                return new BlockingHttpFile(file, blockingPoint);
            }
        }

        private static final class BlockingHttpFile implements HttpFile {

            private final HttpFile delegate;
            private final BlockingPoint blockingPoint;

            BlockingHttpFile(HttpFile delegate, BlockingPoint blockingPoint) {
                this.delegate = delegate;
                this.blockingPoint = blockingPoint;
            }

            @Override
            public CompletableFuture<HttpFileAttributes> readAttributes(Executor fileReadExecutor) {
                return delegate.readAttributes(fileReadExecutor);
            }

            @Override
            public CompletableFuture<ResponseHeaders> readHeaders(Executor fileReadExecutor) {
                return delegate.readHeaders(fileReadExecutor);
            }

            @Override
            public CompletableFuture<HttpResponse> read(Executor fileReadExecutor, ByteBufAllocator alloc) {
                blockingPoint.enter();
                return blockingPoint.resumed.thenCompose(unused -> delegate.read(fileReadExecutor, alloc));
            }

            @Override
            public CompletableFuture<AggregatedHttpFile> aggregate(Executor fileReadExecutor) {
                return delegate.aggregate(fileReadExecutor);
            }

            @Override
            public CompletableFuture<AggregatedHttpFile> aggregateWithPooledObjects(
                    Executor fileReadExecutor, ByteBufAllocator alloc) {
                return delegate.aggregateWithPooledObjects(fileReadExecutor, alloc);
            }

            @Override
            public HttpService asService() {
                return (ctx, req) -> HttpResponse.of(read(ctx.blockingTaskExecutor(), ctx.alloc()));
            }
        }
    }

    /**
     * Releases every aggregation at once, but only once {@code count} of them have arrived.
     */
    private static final class Gate {

        private final int count;
        private final AtomicInteger arrived = new AtomicInteger();
        private final CompletableFuture<Void> opened = new CompletableFuture<>();

        Gate(int count) {
            this.count = count;
        }

        CompletableFuture<Void> arrive() {
            if (arrived.incrementAndGet() >= count) {
                opened.complete(null);
            }
            return opened;
        }
    }

    private static final class BlockingPoint {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CompletableFuture<Void> resumed = new CompletableFuture<>();

        void enter() {
            entered.countDown();
        }

        void awaitEntered() {
            await().untilAsserted(() -> assertThat(entered.getCount()).isZero());
        }

        void resume() {
            resumed.complete(null);
        }
    }

    /**
     * A server with a {@link FileService} whose entry cache starts out empty.
     */
    private static final class TestServer implements AutoCloseable {

        static TestServer of(FileService service) {
            final Server server = Server.builder()
                                        .serviceUnder("/", service)
                                        // Let a 500 carry the server-side stack trace, so that a failure
                                        // says which exception broke the response.
                                        .verboseResponses(true)
                                        .build();
            server.start().join();
            return new TestServer(server);
        }

        private final Server server;

        private TestServer(Server server) {
            this.server = server;
        }

        WebClient client() {
            return WebClient.of("http://127.0.0.1:" + server.activeLocalPort());
        }

        @Override
        public void close() {
            server.stop().join();
        }
    }
}
