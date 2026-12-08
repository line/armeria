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

import static com.linecorp.armeria.server.RouteCache.wrapVirtualHostRouter;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableSet;

import com.linecorp.armeria.client.BlockingWebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.RequestTarget;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.server.cors.CorsService;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;

class RouteCacheTest {

    @RegisterExtension
    static final ServerExtension server = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.route()
              .get("/exact/items")
              .matchesParams("itemIds")
              .build((ctx, req) -> HttpResponse.of("items"));
            sb.service("/exact/items", (ctx, req) -> HttpResponse.of(HttpStatus.NOT_FOUND));

            sb.route()
              .get("/prefix/items")
              .matchesParams("itemIds")
              .build((ctx, req) -> HttpResponse.of("items"));
            sb.serviceUnder("/prefix/", (ctx, req) -> HttpResponse.of(HttpStatus.NOT_FOUND));

            sb.route()
              .get("regex:/regex/items")
              .matchesParams("itemIds")
              .build((ctx, req) -> HttpResponse.of("items"));
            sb.serviceUnder("/regex/", (ctx, req) -> HttpResponse.of(HttpStatus.NOT_FOUND));

            sb.route()
              .get("/excluded/items")
              .exclude(Route.builder()
                            .path("/excluded/items")
                            .matchesParams("skip"
                            ).build())
              .build((ctx, req) -> HttpResponse.of("items"));
            sb.serviceUnder("/excluded/", (ctx, req) -> HttpResponse.of(HttpStatus.NOT_FOUND));

            sb.route().get("/header-excluded/items")
              .exclude(Route.builder()
                            .path("/header-excluded/items")
                            .matchesHeaders("x-skip")
                            .build())
              .build((ctx, req) -> HttpResponse.of("items"));
            sb.serviceUnder("/header-excluded/", (ctx, req) -> HttpResponse.of(HttpStatus.NOT_FOUND));

            sb.route()
              .get("/exact/headers")
              .matchesHeaders("x-item-ids")
              .build((ctx, req) -> HttpResponse.of("items"));
            sb.service("/exact/headers", (ctx, req) -> HttpResponse.of(HttpStatus.NOT_FOUND));

            sb.route()
              .get("/header-prefix/items")
              .matchesHeaders("x-item-ids")
              .build((ctx, req) -> HttpResponse.of("items"));
            sb.serviceUnder("/header-prefix/", (ctx, req) -> HttpResponse.of(HttpStatus.NOT_FOUND));

            sb.route()
              .get("/cors/no-decorator")
              .build((ctx, req) -> HttpResponse.of("ok"));
            sb.route()
              .get("/cors/with-decorator")
              .decorator(CorsService.builderForAnyOrigin()
                                    .allowRequestMethods(HttpMethod.GET)
                                    .newDecorator())
              .build((ctx, req) -> HttpResponse.of("ok"));
            sb.route()
              .options("/cors/consumes-json")
              .consumes(MediaType.JSON)
              .build((ctx, req) -> HttpResponse.of("ok"));
            sb.route()
              .options("/cors/produces-json")
              .produces(MediaType.JSON)
              .build((ctx, req) -> HttpResponse.of("ok"));
        }
    };

    private static void assertRouteSelection(RequestHeaders matchingHeaders,
                                             RequestHeaders nonMatchingHeaders) {
        final BlockingWebClient client = server.blockingWebClient();
        // Start with a rejected predicate, which must not cause the fallback service to be cached.
        assertThat(client.execute(HttpRequest.of(nonMatchingHeaders)).status())
                .isEqualTo(HttpStatus.NOT_FOUND);
        final AggregatedHttpResponse response = client.execute(HttpRequest.of(matchingHeaders));
        assertThat(response.status()).isEqualTo(HttpStatus.OK);
        assertThat(response.contentUtf8()).isEqualTo("items");
    }

    private static VirtualHost newVirtualHost(Route conditionalRoute) {
        return Server.builder()
                     .service(conditionalRoute, (ctx, req) -> HttpResponse.of("items"))
                     .service("/items", (ctx, req) -> HttpResponse.of(HttpStatus.NOT_FOUND))
                     .build()
                     .config()
                     .defaultVirtualHost();
    }

    private static Router<ServiceConfig> newRouter(VirtualHost virtualHost) {
        return Routers.routers(virtualHost.serviceConfigs(), null, null, ServiceConfig::route,
                               (route, existingRoute) -> {
                                   throw new AssertionError("Unexpected duplicate route: " + route);
                               }, false)
                      .get(0);
    }

    @ParameterizedTest
    @CsvSource({
            "/exact/items?itemIds=example, /exact/items",
            "/prefix/items?itemIds=example, /prefix/items",
            "/regex/items?itemIds=example, /regex/items",
            "/excluded/items, /excluded/items?skip"
    })
    void queryPredicateIsReevaluated(String matchingPath, String nonMatchingPath) {
        assertRouteSelection(RequestHeaders.of(HttpMethod.GET, matchingPath),
                             RequestHeaders.of(HttpMethod.GET, nonMatchingPath));
    }

    @ParameterizedTest
    @ValueSource(strings = { "/exact/headers", "/header-prefix/items" })
    void headerPredicateIsReevaluated(String path) {
        assertRouteSelection(RequestHeaders.of(HttpMethod.GET, path, "x-item-ids", "example"),
                             RequestHeaders.of(HttpMethod.GET, path));
    }

    @Test
    void excludedHeaderPredicateIsReevaluated() {
        assertRouteSelection(RequestHeaders.of(HttpMethod.GET, "/header-excluded/items"),
                             RequestHeaders.of(HttpMethod.GET, "/header-excluded/items", "x-skip", "true"));
    }

    @Test
    void cachesRouteWhenPredicateIsNotEvaluated() {
        final Route conditionalRoute = Route.builder()
                                            .path("/items")
                                            .methods(HttpMethod.GET)
                                            .matchesParams("itemIds")
                                            .build();
        final VirtualHost virtualHost = newVirtualHost(conditionalRoute);
        @SuppressWarnings("unchecked")
        final Router<ServiceConfig> delegate = mock(Router.class, delegatesTo(newRouter(virtualHost)));
        final Router<ServiceConfig> router = wrapVirtualHostRouter(delegate, ImmutableSet.of(conditionalRoute));

        for (int i = 0; i < 2; i++) {
            final RoutingContext ctx = RoutingContextTest.create(virtualHost, "/items", null)
                                                         .withMethod(HttpMethod.POST);
            assertThat(router.find(ctx).route().methods()).contains(HttpMethod.POST);
            assertThat(ctx.isRouteSelectionCacheable()).isTrue();
        }
        verify(delegate).find(any(RoutingContext.class));
    }

    @Test
    void customRouteExplicitlyMarksSelectionUncacheable() {
        final Route pathRoute = Route.builder()
                                     .path("/items")
                                     .methods(HttpMethod.GET)
                                     .build();
        final Route customRoute = mock(Route.class, delegatesTo(pathRoute));
        doReturn(customRoute).when(customRoute).withPrefix("/");
        doReturn(false).when(customRoute).isCacheable();
        doAnswer(invocation -> {
            final RoutingContext ctx = invocation.getArgument(0);
            ctx.markRouteSelectionUncacheable();
            return ctx.params().contains("itemIds") ? pathRoute.apply(ctx, false)
                                                    : RoutingResult.empty();
        }).when(customRoute).apply(any(RoutingContext.class), anyBoolean());
        final VirtualHost virtualHost = newVirtualHost(customRoute);
        final Router<ServiceConfig> router = wrapVirtualHostRouter(newRouter(virtualHost),
                                                                   ImmutableSet.of(customRoute));

        final RoutingContext rejected = RoutingContextTest.create(virtualHost, "/items", null);
        assertThat(router.find(rejected).route()).isNotSameAs(customRoute);
        assertThat(rejected.isRouteSelectionCacheable()).isFalse();
        final RoutingContext matched = RoutingContextTest.create(virtualHost, "/items", "itemIds=123");
        assertThat(router.find(matched).route()).isSameAs(customRoute);
    }

    @Test
    void generatedRedirectRouteMarksRejectedPredicate() {
        final HttpService otherService = (ctx, req) -> HttpResponse.of(HttpStatus.NOT_FOUND);
        final VirtualHost virtualHost = Server.builder()
                                              .route()
                                              .get("/items/")
                                              .matchesParams("itemIds")
                                              .build((ctx, req) -> HttpResponse.of("items"))
                                              .serviceUnder("/", otherService)
                                              .build()
                                              .config()
                                              .defaultVirtualHost();
        final RoutingContext rejected = RoutingContextTest.create(virtualHost, "/items", null);
        assertThat(virtualHost.findServiceConfig(rejected).value().service()).isSameAs(otherService);
        assertThat(rejected.isRouteSelectionCacheable()).isFalse();

        final RoutingContext matched = RoutingContextTest.create(virtualHost, "/items", "itemIds=123");
        assertThat(virtualHost.findServiceConfig(matched).value().service())
                .isSameAs(FallbackService.INSTANCE);
    }

    @ParameterizedTest
    @EnumSource(value = SessionProtocol.class, names = { "H1C", "H2C" })
    void plainOptionsAfterCorsPreflight(SessionProtocol protocol) {
        final BlockingWebClient client = BlockingWebClient.of(server.uri(protocol));
        final String suffix = protocol.uriText();

        assertCorsAndPlainOptions(client, "/cors/no-decorator",
                                  HttpStatus.METHOD_NOT_ALLOWED, HttpStatus.FORBIDDEN);
        assertCorsAndPlainOptions(client, "/cors/with-decorator",
                                  HttpStatus.METHOD_NOT_ALLOWED, HttpStatus.OK);

        final RequestHeaders plainWithWrongContentType = RequestHeaders.of(
                HttpMethod.OPTIONS, "/cors/consumes-json?" + suffix,
                HttpHeaderNames.CONTENT_TYPE, MediaType.PLAIN_TEXT_UTF_8);
        final RequestHeaders preflightWithWrongContentType = RequestHeaders.of(
                HttpMethod.OPTIONS, "/cors/consumes-json?" + suffix,
                HttpHeaderNames.CONTENT_TYPE, MediaType.PLAIN_TEXT_UTF_8,
                HttpHeaderNames.ORIGIN, "https://example.com",
                HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "OPTIONS");
        assertThat(client.execute(plainWithWrongContentType).status())
                .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        assertThat(client.execute(preflightWithWrongContentType).status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(client.execute(plainWithWrongContentType).status())
                .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);

        final RequestHeaders plainWithWrongAccept = RequestHeaders.of(
                HttpMethod.OPTIONS, "/cors/produces-json?" + suffix,
                HttpHeaderNames.ACCEPT, MediaType.PLAIN_TEXT_UTF_8);
        final RequestHeaders preflightWithWrongAccept = RequestHeaders.of(
                HttpMethod.OPTIONS, "/cors/produces-json?" + suffix,
                HttpHeaderNames.ACCEPT, MediaType.PLAIN_TEXT_UTF_8,
                HttpHeaderNames.ORIGIN, "https://example.com",
                HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "OPTIONS");
        assertThat(client.execute(plainWithWrongAccept).status()).isEqualTo(HttpStatus.NOT_ACCEPTABLE);
        assertThat(client.execute(preflightWithWrongAccept).status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(client.execute(plainWithWrongAccept).status()).isEqualTo(HttpStatus.NOT_ACCEPTABLE);
    }

    private static void assertCorsAndPlainOptions(BlockingWebClient client, String path,
                                                  HttpStatus expectedPlainStatus,
                                                  HttpStatus expectedPreflightStatus) {
        final RequestHeaders plain = RequestHeaders.of(HttpMethod.OPTIONS, path);
        final RequestHeaders preflight = RequestHeaders.of(
                HttpMethod.OPTIONS, path,
                HttpHeaderNames.ORIGIN, "https://example.com",
                HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET");

        assertThat(client.execute(plain).status()).isEqualTo(expectedPlainStatus);
        assertThat(client.execute(preflight).status()).isEqualTo(expectedPreflightStatus);
        assertThat(client.execute(plain).status()).isEqualTo(expectedPlainStatus);
        assertThat(client.execute(preflight).status()).isEqualTo(expectedPreflightStatus);
    }

    @Test
    void corsPreflightAndPlainOptionsUseDistinctCacheKeys() {
        final Route getRoute = Route.builder()
                                    .path("/cors-cache-items")
                                    .methods(HttpMethod.GET)
                                    .build();
        final VirtualHost virtualHost = Server.builder()
                                              .service(getRoute, (ctx, req) -> HttpResponse.of("items"))
                                              .build()
                                              .config()
                                              .defaultVirtualHost();
        @SuppressWarnings("unchecked")
        final Router<ServiceConfig> delegate = mock(Router.class, delegatesTo(newRouter(virtualHost)));
        final Router<ServiceConfig> router = wrapVirtualHostRouter(delegate, ImmutableSet.of());

        final RequestTarget reqTarget = RequestTarget.forServer("/cors-cache-items");
        assertThat(reqTarget).isNotNull();
        final RoutingContext preflightCtx = DefaultRoutingContext.of(
                virtualHost, "example.com", reqTarget,
                RequestHeaders.of(HttpMethod.OPTIONS, "/cors-cache-items",
                                  HttpHeaderNames.ORIGIN, "https://example.com",
                                  HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "GET"),
                RoutingStatus.CORS_PREFLIGHT, SessionProtocol.H2C);
        final RoutingContext plainOptionsCtx = DefaultRoutingContext.of(
                virtualHost, "example.com", reqTarget,
                RequestHeaders.of(HttpMethod.OPTIONS, "/cors-cache-items"),
                RoutingStatus.OK, SessionProtocol.H2C);

        // Preflight populates findCache, plain OPTIONS must not collide with it.
        assertThat(router.find(preflightCtx).routingResultType()).isEqualTo(RoutingResultType.CORS_PREFLIGHT);
        assertThat(router.find(plainOptionsCtx).isPresent()).isFalse();
        // Repeated preflight still hits findCache.
        assertThat(router.find(preflightCtx).routingResultType()).isEqualTo(RoutingResultType.CORS_PREFLIGHT);
        verify(delegate, times(2)).find(any(RoutingContext.class));

        // findAllCache must also distinguish OK vs CORS_PREFLIGHT.
        assertThat(router.findAll(plainOptionsCtx)).isEmpty();
        assertThat(router.findAll(preflightCtx)).hasSize(1);
    }
}
