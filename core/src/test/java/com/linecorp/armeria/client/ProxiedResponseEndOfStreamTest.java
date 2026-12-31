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

import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpHeaders;
import com.linecorp.armeria.common.HttpObject;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

/**
 * A service that serves an HTTP/2 client response as its own response must not end its response when the
 * upstream's last DATA frame carries END_STREAM. The trailers and the abort that follow must be delivered,
 * whether the upstream response is streamed through or aggregated first.
 */
class ProxiedResponseEndOfStreamTest {

    private static final List<Boolean> upstreamDataEndOfStreamFlags = new CopyOnWriteArrayList<>();

    @RegisterExtension
    static final ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.service("/backend", (ctx, req) -> HttpResponse.of("payload"));
            sb.service("/stream", (ctx, req) -> stream(false));
            sb.service("/stream-abort", (ctx, req) -> stream(true));
            sb.service("/aggregate", (ctx, req) -> HttpResponse.from(
                    backend().get("/backend").aggregate().thenApply(
                            agg -> HttpResponse.of(agg.headers(), agg.content(),
                                                   HttpHeaders.of("x-t", "v")))));
            sb.service("/aggregate-abort", (ctx, req) -> {
                final HttpResponseWriter res = HttpResponse.streaming();
                backend().get("/backend").aggregate().thenAccept(agg -> {
                    res.write(agg.headers());
                    res.write(agg.content());
                    res.close(new IllegalStateException("aborted after the upstream's last frame"));
                });
                return res;
            });
        }
    };

    private static WebClient backend() {
        return WebClient.of(server.uri(SessionProtocol.H2C));
    }

    private static HttpResponse stream(boolean abort) {
        final HttpResponseWriter res = HttpResponse.streaming();
        backend().get("/backend").subscribe(new Subscriber<HttpObject>() {
            @Override
            public void onSubscribe(Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(HttpObject obj) {
                upstreamDataEndOfStreamFlags.add(obj.isEndOfStream());
                res.write(obj);
            }

            @Override
            public void onError(Throwable t) {
                res.close(t);
            }

            @Override
            public void onComplete() {
                if (abort) {
                    res.close(new IllegalStateException("aborted after the upstream's last frame"));
                } else {
                    res.write(HttpHeaders.of("x-t", "v"));
                    res.close();
                }
            }
        });
        return res;
    }

    private static AggregatedHttpResponse get(String path) {
        return WebClient.of(server.uri(SessionProtocol.H2C)).get(path).aggregate().join();
    }

    @Test
    void streamedUpstreamResponseKeepsTrailers() {
        upstreamDataEndOfStreamFlags.clear();
        final AggregatedHttpResponse res = get("/stream");
        assertThat(res.status()).isEqualTo(HttpStatus.OK);
        assertThat(res.contentUtf8()).isEqualTo("payload");
        assertThat(res.trailers().get("x-t")).isEqualTo("v");
        assertThat(upstreamDataEndOfStreamFlags).isNotEmpty().doesNotContain(true);
    }

    @Test
    void streamedUpstreamResponseKeepsAbort() {
        assertThatThrownBy(() -> get("/stream-abort")).isInstanceOf(CompletionException.class);
    }

    @Test
    void aggregatedUpstreamResponseKeepsTrailers() {
        final AggregatedHttpResponse res = get("/aggregate");
        assertThat(res.status()).isEqualTo(HttpStatus.OK);
        assertThat(res.contentUtf8()).isEqualTo("payload");
        assertThat(res.trailers().get("x-t")).isEqualTo("v");
    }

    @Test
    void aggregatedUpstreamResponseKeepsAbort() {
        assertThatThrownBy(() -> get("/aggregate-abort")).isInstanceOf(CompletionException.class);
    }
}
