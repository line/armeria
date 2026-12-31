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

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.common.SplitHttpResponse;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.logging.ContentPreviewerFactory;
import com.linecorp.armeria.common.logging.RequestLog;
import com.linecorp.armeria.internal.testing.AnticipatedException;
import com.linecorp.armeria.server.encoding.EncodingService;
import com.linecorp.armeria.server.logging.ContentPreviewingService;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

class ErrorHandlingServiceTest {

    @RegisterExtension
    static final ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.verboseResponses(false);
            sb.errorHandler((ctx, cause) -> {
                assertThat(ServiceRequestContext.current()).isSameAs(ctx);
                if (cause instanceof IllegalArgumentException) {
                    return HttpResponse.ofFailure(new AnticipatedException());
                }
                if (cause instanceof IllegalStateException) {
                    return HttpResponse.of("outer error");
                }
                if (cause instanceof AnticipatedException) {
                    return HttpResponse.of(HttpStatus.BAD_REQUEST, MediaType.PLAIN_TEXT_UTF_8, "server error");
                }
                return null;
            });

            sb.service("/server", (ctx, req) -> {
                throw new AnticipatedException();
            });
            sb.route()
              .get("/service")
              .errorHandler((ctx, cause) -> HttpResponse.of("service error"))
              .build((ctx, req) -> HttpResponse.ofFailure(new AnticipatedException()));

            sb.service("/status", (ctx, req) -> {
                throw HttpStatusException.of(HttpStatus.NOT_FOUND);
            });
            sb.route()
              .get("/custom-status")
              .errorHandler(new CustomStatusHandler())
              .build((ctx, req) -> HttpResponse.ofFailure(HttpStatusException.of(HttpStatus.NOT_FOUND)));
            sb.service("/response", (ctx, req) -> {
                final HttpResponse response = HttpResponse.of("custom response");
                return HttpResponse.ofFailure(HttpResponseException.of(response));
            });
            sb.service("/direct", (ctx, req) ->
                    HttpResponse.of(HttpStatus.CONFLICT, MediaType.PLAIN_TEXT_UTF_8, "direct response"));

            final HttpService failedService = (ctx, req) ->
                    HttpResponse.ofFailure(HttpStatusException.of(HttpStatus.BAD_REQUEST));
            sb.route().get("/mapped-status")
              .errorHandler((ctx, cause) -> HttpResponse.ofFailure(
                      HttpStatusException.of(HttpStatus.NOT_FOUND, new AnticipatedException())))
              .build(failedService);
            sb.route().get("/mapped-response")
              .errorHandler((ctx, cause) -> HttpResponse.ofFailure(
                      HttpResponseException.of(HttpResponse.of("mapped"), new AnticipatedException())))
              .build(failedService);

            sb.service("/failed-handler", (ctx, req) ->
                    HttpResponse.ofFailure(new IllegalArgumentException()));
            sb.service("/after-recovery", (ctx, req) ->
                    HttpResponse.ofFailure(new AnticipatedException()));
            sb.service("/outer", (ctx, req) -> HttpResponse.of(HttpStatus.OK));

            sb.decorator(ErrorHandlingService.newDecorator());
            sb.decorator("/after-recovery", (delegate, ctx, req) -> {
                final HttpResponse response = delegate.serve(ctx, req);
                return response.mapHeaders(headers -> {
                    assertThat(headers.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    throw new IllegalStateException();
                });
            });

            sb.decorator(ContentPreviewingService.newDecorator(128));
            sb.decorator("/outer", (delegate, ctx, req) -> {
                throw new AnticipatedException();
            });
            sb.decorator("/server",
                         ContentPreviewingService.builder(ContentPreviewerFactory.text(6))
                                                 .responsePreviewSanitizer((ctx, preview) -> {
                                                     previews.incrementAndGet();
                                                     return "sanitized " + preview;
                                                 })
                                                 .newDecorator());
            sb.decorator(EncodingService.builder()
                                        .minBytesToForceChunkedEncoding(1)
                                        .newDecorator());
        }
    };

    private static final AtomicInteger previews = new AtomicInteger();

    @Test
    void previewsErrorOnceBeforeCompression() throws Exception {
        final RequestHeaders headers = RequestHeaders.of(HttpMethod.GET, "/server",
                                                         HttpHeaderNames.ACCEPT_ENCODING, "gzip");
        final AggregatedHttpResponse response = server.blockingWebClient().execute(headers);

        assertThat(response.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.headers().get(HttpHeaderNames.CONTENT_ENCODING)).isEqualTo("gzip");

        final ServiceRequestContext ctx = server.requestContextCaptor().poll();
        final RequestLog log = ctx.log().whenComplete().join();
        assertThat(log.responseContentPreview()).isEqualTo("sanitized server");
        assertThat(log.responseCause()).isInstanceOf(AnticipatedException.class);
        assertThat(previews).hasValue(1);
    }

    @ParameterizedTest
    @CsvSource({
            "/service, 200, service error",
            "/status, 404, Status: 404",
            "/custom-status, 404, custom status",
            "/response, 200, custom response",
            "/direct, 409, direct response"
    })
    void outerDecoratorSeesResponse(String path, int status, String content) throws Exception {
        final AggregatedHttpResponse response = server.blockingWebClient().get(path);

        assertThat(response.status().code()).isEqualTo(status);
        assertThat(response.contentUtf8()).startsWith(content);

        final ServiceRequestContext ctx = server.requestContextCaptor().poll();
        final RequestLog log = ctx.log().whenComplete().join();
        assertThat(log.responseContentPreview()).isEqualTo(response.contentUtf8());
    }

    @Test
    void serverHandlesFailedErrorResponse() {
        final AggregatedHttpResponse response = server.blockingWebClient().get("/failed-handler");
        assertThat(response.contentUtf8()).isEqualTo("server error");
    }

    @ParameterizedTest
    @CsvSource({ "/mapped-status, 404", "/mapped-response, 200" })
    void recordsCauseAddedByErrorHandler(String path, int status) throws Exception {
        final AggregatedHttpResponse response = server.blockingWebClient().get(path);
        assertThat(response.status().code()).isEqualTo(status);

        final ServiceRequestContext ctx = server.requestContextCaptor().poll();
        final RequestLog log = ctx.log().whenComplete().join();
        assertThat(log.responseCause()).isInstanceOf(AnticipatedException.class);
    }

    @Test
    void serverHandlesNewFailureAfterRecovery() {
        final AggregatedHttpResponse response = server.blockingWebClient().get("/after-recovery");
        assertThat(response.contentUtf8()).isEqualTo("outer error");
    }

    @Test
    void skipsPreviewWhenOuterDecoratorFails() throws Exception {
        final AggregatedHttpResponse response = server.blockingWebClient().get("/outer");
        assertThat(response.contentUtf8()).isEqualTo("server error");

        final ServiceRequestContext ctx = server.requestContextCaptor().poll();
        final RequestLog log = ctx.log().whenComplete().join();
        assertThat(log.responseContentPreview()).isNull();
    }

    @Test
    void propagatesFailureAfterHeaders() {
        final HttpRequest req = HttpRequest.of(HttpMethod.GET, "/");
        final ServiceRequestContext ctx = ServiceRequestContext.of(req);
        final HttpResponseWriter writer = HttpResponse.streaming();
        final HttpService service = (c, r) -> writer;
        final ErrorHandlingService decorated = service.decorate(ErrorHandlingService.newDecorator());

        final HttpResponse response = decorated.serve(ctx, req);
        final SplitHttpResponse split = response.split();
        writer.write(ResponseHeaders.of(HttpStatus.OK));
        final ResponseHeaders headers = split.headers().join();
        assertThat(headers.status()).isEqualTo(HttpStatus.OK);

        final AnticipatedException cause = new AnticipatedException();
        writer.close(cause);
        assertThatThrownBy(() -> split.body().collect().join()).hasCause(cause);
    }

    private static final class CustomStatusHandler implements ServiceErrorHandler {
        @Nullable
        @Override
        public HttpResponse onServiceException(ServiceRequestContext ctx, Throwable cause) {
            return null;
        }

        @Override
        public AggregatedHttpResponse renderStatus(ServiceRequestContext ctx, RequestHeaders headers,
                                                   HttpStatus status, @Nullable String description,
                                                   @Nullable Throwable cause) {
            return AggregatedHttpResponse.of(status, MediaType.PLAIN_TEXT_UTF_8, "custom status");
        }
    }
}
