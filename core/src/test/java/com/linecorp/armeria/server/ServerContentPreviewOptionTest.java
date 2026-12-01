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

package com.linecorp.armeria.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.linecorp.armeria.client.BlockingWebClient;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.ExchangeType;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpHeaders;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.logging.ContentPreviewerFactory;
import com.linecorp.armeria.common.logging.RequestLog;
import com.linecorp.armeria.server.logging.ContentPreview;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

class ServerContentPreviewOptionTest {

    @RegisterExtension
    static final ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            final ContentPreviewerFactory factory = ContentPreviewerFactory.text(100);
            sb.option(ServerOptions.CONTENT_PREVIEW, ContentPreview.of(factory));
            for (ExchangeType type : ExchangeType.values()) {
                sb.serviceUnder("/" + type, new HttpService() {
                    @Override
                    public ExchangeType exchangeType(RoutingContext ctx) {
                        return type;
                    }

                    @Override
                    public HttpResponse serve(ServiceRequestContext ctx, HttpRequest req) {
                        assertThat(ctx.exchangeType()).isEqualTo(type);
                        if (!type.isRequestStreaming()) {
                            assertThat(req.isOpen()).isFalse();
                        }
                        if (req.path().endsWith("/error")) {
                            throw new IllegalStateException("service failed");
                        }
                        if (req.path().endsWith("/trailers")) {
                            final ResponseHeaders headers = ResponseHeaders.of(
                                    HttpStatus.OK, HttpHeaderNames.CONTENT_TYPE, "text/plain");
                            return HttpResponse.of(headers, HttpData.ofUtf8(CONTENT),
                                                   HttpHeaders.of("x-trailer", "done"));
                        }
                        if (req.path().endsWith("/empty")) {
                            return HttpResponse.of(HttpStatus.NO_CONTENT);
                        }
                        if (req.method() == HttpMethod.HEAD) {
                            return HttpResponse.of(CONTENT);
                        }
                        return HttpResponse.of(req.aggregate()
                                                  .thenApply(agg -> HttpResponse.of(agg.contentUtf8())));
                    }
                });
            }
            sb.errorHandler((ctx, cause) -> HttpResponse.of(HttpStatus.INTERNAL_SERVER_ERROR,
                                                            MediaType.PLAIN_TEXT_UTF_8, "mapped error"));
            sb.route()
              .get("/timeout")
              .requestTimeoutMillis(50)
              .build((ctx, req) -> HttpResponse.streaming());
            sb.route()
              .get("/decorated")
              .decorator((delegate, ctx, req) -> {
                  final HttpResponse res = delegate.serve(ctx, req);
                  return res.mapHeaders(headers -> headers.withMutations(
                                    builder -> builder.remove(HttpHeaderNames.CONTENT_LENGTH)))
                            .mapData(data -> HttpData.ofUtf8("changed"));
              })
              .build((ctx, req) -> HttpResponse.of("original"));
            sb.service("/body-failure", (ctx, req) -> {
                final HttpResponseWriter res = HttpResponse.streaming();
                res.write(ResponseHeaders.of(HttpStatus.OK, HttpHeaderNames.CONTENT_TYPE, "text/plain"));
                res.write(HttpData.ofUtf8("partial"));
                ctx.eventLoop().schedule(() -> {
                    res.close(new IllegalStateException("body failed"));
                }, 100, TimeUnit.MILLISECONDS);
                return res;
            });
            sb.service("/already-encoded", (ctx, req) -> {
                final ResponseHeaders headers = ResponseHeaders.of(
                        HttpStatus.OK, HttpHeaderNames.CONTENT_ENCODING, "custom",
                        HttpHeaderNames.CONTENT_TYPE, "text/plain");
                return HttpResponse.of(req.aggregate()
                                          .thenApply(agg -> HttpResponse.of(headers, agg.content())));
            });
            sb.route()
              .get("/fallback")
              .errorHandler((ctx, cause) -> HttpResponse.ofFailure(cause))
              .build((ctx, req) -> HttpResponse.ofFailure(new IllegalStateException("fallback")));

            final ContentPreview sanitized =
                    ContentPreview.builder(factory)
                                  .responsePreviewSanitizer((ctx, preview) -> "redacted")
                                  .build();
            sb.route()
              .get("/sanitized")
              .option(ServerOptions.CONTENT_PREVIEW, sanitized)
              .build((ctx, req) -> HttpResponse.of("secret"));

            final ContentPreview failingSanitizer =
                    ContentPreview.builder(factory)
                                  .responsePreviewSanitizer((ctx, preview) -> {
                                      throw new IllegalStateException("sanitize");
                                  })
                                  .build();
            sb.route()
              .get("/sanitizer-failure")
              .option(ServerOptions.CONTENT_PREVIEW, failingSanitizer)
              .build((ctx, req) -> HttpResponse.of("secret"));
            sb.route()
              .get("/disabled")
              .option(ServerOptions.CONTENT_PREVIEW, ContentPreview.disabled())
              .build((ctx, req) -> HttpResponse.of(CONTENT));
        }
    };

    private static final String CONTENT = "hello server content preview";

    private static RequestLog nextLog() throws Exception {
        return server.requestContextCaptor().poll().log().whenComplete().get(10, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @EnumSource(ExchangeType.class)
    void previewsRequestAndResponse(ExchangeType type) throws Exception {
        final RequestHeaders headers = RequestHeaders.of(HttpMethod.POST, "/" + type + "/echo",
                                                         HttpHeaderNames.ACCEPT_ENCODING, "gzip",
                                                         HttpHeaderNames.CONTENT_TYPE, "text/plain");
        final AggregatedHttpResponse res = server.blockingWebClient().execute(headers, CONTENT);
        assertThat(res.status()).isEqualTo(HttpStatus.OK);
        assertThat(res.headers().contains(HttpHeaderNames.CONTENT_ENCODING)).isFalse();
        assertThat(res.contentUtf8()).isEqualTo(CONTENT);
        final RequestLog log = nextLog();
        assertThat(log.requestContentPreview()).isEqualTo(CONTENT);
        assertThat(log.responseContentPreview()).isEqualTo(CONTENT);
        assertThat(log.responseLength()).isEqualTo(res.content().length());
    }

    @ParameterizedTest
    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    void completesLogWhenRequestBodyIsNotConsumed(SessionProtocol protocol) throws Exception {
        final RequestHeaders headers = RequestHeaders.of(HttpMethod.POST, "/UNARY/trailers",
                                                         HttpHeaderNames.CONTENT_TYPE, "text/plain");
        final BlockingWebClient client = WebClient.of(server.uri(protocol)).blocking();
        final AggregatedHttpResponse res = client.execute(headers, CONTENT);
        assertThat(res.status()).isEqualTo(HttpStatus.OK);

        final RequestLog log = nextLog();
        assertThat(log.requestLength()).isEqualTo(CONTENT.length());
        assertThat(log.requestContentPreview()).isNull();
    }

    @ParameterizedTest
    @EnumSource(ExchangeType.class)
    void errorResponseIsPreviewed(ExchangeType type) throws Exception {
        final AggregatedHttpResponse res = server.blockingWebClient().post("/" + type + "/error", CONTENT);
        assertThat(res.status()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(res.contentUtf8()).isEqualTo("mapped error");
        assertThat(nextLog().responseContentPreview()).isEqualTo("mapped error");
    }

    @ParameterizedTest
    @EnumSource(ExchangeType.class)
    void previewsResponseWithTrailers(ExchangeType type) throws Exception {
        final AggregatedHttpResponse res = server.blockingWebClient().get("/" + type + "/trailers");
        assertThat(res.contentUtf8()).isEqualTo(CONTENT);
        assertThat(res.trailers().get("x-trailer")).isEqualTo("done");
        assertThat(nextLog().responseContentPreview()).isEqualTo(CONTENT);
    }

    @ParameterizedTest
    @EnumSource(ExchangeType.class)
    void headDoesNotPreviewDiscardedBody(ExchangeType type) throws Exception {
        final AggregatedHttpResponse res = server.blockingWebClient().head("/" + type + "/head");
        assertThat(res.content().isEmpty()).isTrue();
        assertThat(nextLog().responseContentPreview()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(ExchangeType.class)
    void noContent(ExchangeType type) throws Exception {
        assertThat(server.blockingWebClient().get("/" + type + "/empty").content().isEmpty()).isTrue();
        assertThat(nextLog().responseContentPreview()).isNull();
    }

    @Test
    void sanitizerAndDisable() throws Exception {
        server.blockingWebClient().get("/sanitized");
        assertThat(nextLog().responseContentPreview()).isEqualTo("redacted");

        final AggregatedHttpResponse res1 = server.blockingWebClient().get("/sanitizer-failure");
        assertThat(res1.status()).isEqualTo(HttpStatus.OK);
        assertThat(nextLog().responseContentPreview()).isNull();

        final AggregatedHttpResponse res2 = server.blockingWebClient().get("/disabled");
        assertThat(res2.contentUtf8()).isEqualTo(CONTENT);
        assertThat(nextLog().responseContentPreview()).isNull();
    }

    @Test
    void lateFallbackResponse() throws Exception {
        final AggregatedHttpResponse res = server.blockingWebClient().get("/fallback");
        assertThat(res.status()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(nextLog().responseContentPreview()).isEqualTo(res.contentUtf8());
    }

    @ParameterizedTest
    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    void protocolsAndReplacementResponses(SessionProtocol protocol) throws Exception {
        final BlockingWebClient client = WebClient.of(server.uri(protocol)).blocking();
        for (String path : new String[] { "/BIDI_STREAMING/trailers", "/UNARY/trailers", "/timeout" }) {
            final AggregatedHttpResponse res = client.get(path);
            assertThat(nextLog().responseContentPreview()).isEqualTo(res.contentUtf8());
        }
    }

    @Test
    void finalDecoratorOutput() throws Exception {
        assertThat(server.blockingWebClient().get("/decorated").contentUtf8()).isEqualTo("changed");
        assertThat(nextLog().responseContentPreview()).isEqualTo("changed");
    }

    @Test
    void skipsEncodedRequestAndResponse() throws Exception {
        final RequestHeaders headers = RequestHeaders.of(HttpMethod.POST, "/already-encoded",
                                                         HttpHeaderNames.CONTENT_ENCODING, "custom",
                                                         HttpHeaderNames.CONTENT_TYPE, "text/plain");
        final AggregatedHttpResponse res = server.blockingWebClient().execute(headers, CONTENT);
        assertThat(res.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isEqualTo("custom");
        assertThat(res.contentUtf8()).isEqualTo(CONTENT);
        final RequestLog log = nextLog();
        assertThat(log.requestContentPreview()).isNull();
        assertThat(log.responseContentPreview()).isNull();
    }

    @Test
    void failureAfterHeadersKeepsPartialPreview() throws Exception {
        assertThatThrownBy(() -> server.blockingWebClient().get("/body-failure"))
                .isInstanceOf(Exception.class);
        final RequestLog log = nextLog();
        assertThat(log.responseHeaders().status()).isEqualTo(HttpStatus.OK);
        assertThat(log.responseContentPreview()).isEqualTo("partial");
        assertThat(log.responseCause()).isNotNull();
    }
}
