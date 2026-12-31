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
package com.linecorp.armeria.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpHeaders;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpObject;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

/**
 * A service that writes the streamed request data straight into its response must not end the response
 * when that data arrives with the END_STREAM frame. The trailers and the abort that follow must be delivered.
 */
class StreamingRequestEndOfStreamTest {

    private static final RequestHeaders ECHO = RequestHeaders.of(HttpMethod.POST, "/echo");
    private static final RequestHeaders ECHO_THEN_ABORT = RequestHeaders.of(HttpMethod.POST, "/abort");

    private static final List<Boolean> dataEndOfStreamFlags = new CopyOnWriteArrayList<>();

    @RegisterExtension
    static final ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.service("/echo", (ctx, req) -> echo(req, false));
            sb.service("/abort", (ctx, req) -> echo(req, true));
        }
    };

    private static HttpResponse echo(HttpRequest req, boolean abort) {
        final HttpResponseWriter res = HttpResponse.streaming();
        res.write(ResponseHeaders.of(HttpStatus.OK));
        req.subscribe(new Subscriber<HttpObject>() {
            @Override
            public void onSubscribe(Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(HttpObject obj) {
                dataEndOfStreamFlags.add(obj.isEndOfStream());
                res.write(obj);
            }

            @Override
            public void onError(Throwable t) {
                res.close(t);
            }

            @Override
            public void onComplete() {
                if (abort) {
                    res.close(new IllegalStateException("aborted after streaming the request"));
                } else {
                    res.write(HttpHeaders.of("x-t", "v"));
                    res.close();
                }
            }
        });
        return res;
    }

    @Test
    void streamedDataIsNotEndOfStreamAndTrailersAreDelivered() {
        dataEndOfStreamFlags.clear();
        final AggregatedHttpResponse res =
                WebClient.of(server.httpUri())
                         .execute(HttpRequest.of(ECHO, HttpData.ofUtf8("payload").withEndOfStream()))
                         .aggregate().join();
        assertThat(res.status()).isEqualTo(HttpStatus.OK);
        assertThat(res.contentUtf8()).isEqualTo("payload");
        assertThat(res.trailers().get("x-t")).isEqualTo("v");
        assertThat(dataEndOfStreamFlags).isNotEmpty().doesNotContain(true);
    }

    @Test
    void abortAfterStreamedEndOfStreamDataFailsTheResponse() {
        assertThatThrownBy(() -> WebClient.of(server.httpUri())
                                          .execute(HttpRequest.of(ECHO_THEN_ABORT,
                                                                  HttpData.ofUtf8("payload").withEndOfStream()))
                                          .aggregate().join())
                .isInstanceOf(CompletionException.class);
    }
}
