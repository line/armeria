/*
 * Copyright 2025 LY Corporation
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
 *
 */

package com.linecorp.armeria.server.athenz;

import static java.util.Objects.requireNonNull;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.google.common.base.Strings;

import com.linecorp.armeria.client.athenz.ZtsBaseClient;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.athenz.AthenzTokenHeader;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.metric.MoreMeters;
import com.linecorp.armeria.common.util.Exceptions;
import com.linecorp.armeria.server.HttpService;
import com.linecorp.armeria.server.ServiceConfig;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.server.SimpleDecoratingHttpService;
import com.linecorp.armeria.server.athenz.resource.AthenzResourceProvider;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Decorates an {@link HttpService} to check access permissions using Athenz policies.
 *
 * <p>This decorator supports both static and dynamic resource configurations:
 * <ul>
 *   <li><strong>Static Resource</strong>: Use when the resource name is fixed
 *   (e.g., "users", "admin")</li>
 *   <li><strong>Dynamic Resource</strong>: Use when the resource varies per request
 *   (e.g., extracted from path, headers, or body)</li>
 * </ul>
 *
 * <p>The decorator performs the following steps for each request:
 * <ol>
 *   <li>Extracts authentication token from request headers</li>
 *   <li>Resolves the Athenz resource (either static or dynamic)</li>
 *   <li>Checks access permissions using the Athenz policy</li>
 *   <li>Either allows the request to proceed or returns an error response</li>
 * </ol>
 *
 * <p><strong>Static Resource Example:</strong>
 * <pre>{@code
 * ZtsBaseClient ztsBaseClient =
 *   ZtsBaseClient.builder("https://athenz.example.com:8443/zts/v1")
 *                .keyPair("/var/lib/athenz/service.key.pem", "/var/lib/athenz/service.cert.pem")
 *                .build();
 *
 * ServerBuilder sb = Server.builder();
 * sb.decorator("/users",
 *              AthenzService.builder(ztsBaseClient)
 *                           .policyConfig(new AthenzPolicyConfig("my-domain"))
 *                           .action("read")
 *                           .resource("users")
 *                           .newDecorator());
 * }</pre>
 *
 * <p><strong>Dynamic Resource Example (Path-based):</strong>
 * <pre>{@code
 * AthenzAuthorizer authorizer = AthenzAuthorizer.builder(ztsBaseClient)
 *                                               .policyConfig(new AthenzPolicyConfig("my-domain"))
 *                                               .build();
 * sb.decorator("/admin/users/:userId",
 *              AthenzService.builder(authorizer)
 *                           .action("read")
 *                           .resourceProvider(AthenzResourceProvider.ofPath())
 *                           .newDecorator());
 * }</pre>
 *
 * <p><strong>Dynamic Resource Example (Header-based):</strong>
 * <pre>{@code
 * sb.decorator("/api/resources",
 *              AthenzService.builder(authorizer)
 *                           .action("write")
 *                           .resourceProvider(AthenzResourceProvider.ofHeader("X-Resource-Id"))
 *                           .newDecorator());
 * }</pre>
 *
 * <p><strong>Error Handling:</strong>
 * <ul>
 *   <li>{@link HttpStatus#UNAUTHORIZED} (401) - Returned when the token is missing, access is denied,
 *       or the Athenz resource cannot be resolved.</li>
 *   <li>{@link HttpStatus#INTERNAL_SERVER_ERROR} (500) - Returned when an exception occurs while
 *       resolving the Athenz resource.</li>
 * </ul>
 *
 * @see AthenzServiceBuilder
 * @see AthenzResourceProvider
 */
@UnstableApi
public final class AthenzService extends SimpleDecoratingHttpService {

    /**
     * Returns a new {@link AthenzServiceBuilder} with the specified {@link ZtsBaseClient}.
     * Set {@link AthenzServiceBuilder#policyConfig(AthenzPolicyConfig) policyConfig} before calling
     * {@link AthenzServiceBuilder#newDecorator() newDecorator()}, which creates a new authorizer.
     */
    public static AthenzServiceBuilder builder(ZtsBaseClient ztsBaseClient) {
        requireNonNull(ztsBaseClient, "ztsBaseClient");
        return new AthenzServiceBuilder(ztsBaseClient);
    }

    /**
     * Returns a new {@link AthenzServiceBuilder} that uses the specified {@link AthenzAuthorizer}.
     * Decorators can share its keys, policies and token caches while using different resources,
     * actions and token headers.
     *
     * <p>Calling {@code policyConfig}, {@code oauth2KeysRefreshInterval}, {@code oauth2KeysPath} or
     * {@code maxTokenCacheSize} on this builder throws {@link IllegalStateException}. The builder's
     * {@code meterRegistry} and {@code meterIdPrefix} apply only to request authorization metrics.
     * Policy and token cache metrics use the authorizer's original settings.
     */
    public static AthenzServiceBuilder builder(AthenzAuthorizer authorizer) {
        requireNonNull(authorizer, "authorizer");
        return new AthenzServiceBuilder(authorizer);
    }

    private final AthenzAuthorizer authorizer;
    private final AthenzResourceProvider athenzResourceProvider;
    private final String athenzAction;
    private final List<AthenzTokenHeader> tokenHeaders;
    private final MeterIdPrefix meterIdPrefix;
    @Nullable
    private final MeterRegistry meterRegistry;
    private final String resourceTagValue;

    @Nullable
    private volatile Timer allowedTimer;
    @Nullable
    private volatile Timer deniedTimer;

    AthenzService(HttpService delegate, AthenzAuthorizer authorizer,
                  AthenzResourceProvider athenzResourceProvider, String athenzAction,
                  List<AthenzTokenHeader> tokenHeaders, MeterIdPrefix meterIdPrefix,
                  @Nullable MeterRegistry meterRegistry, String resourceTagValue) {
        super(delegate);

        this.authorizer = authorizer;
        this.athenzResourceProvider = athenzResourceProvider;
        this.athenzAction = athenzAction;
        this.tokenHeaders = tokenHeaders;
        this.meterIdPrefix = meterIdPrefix;
        this.meterRegistry = meterRegistry;
        this.resourceTagValue = resourceTagValue;
    }

    private static void record(@Nullable Timer timer, long startNanos) {
        if (timer != null) {
            timer.record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
        }
    }

    @Override
    public void serviceAdded(ServiceConfig cfg) throws Exception {
        super.serviceAdded(cfg);
        MeterRegistry meterRegistry = this.meterRegistry;
        if (meterRegistry == null) {
            meterRegistry = cfg.server().meterRegistry();
        }
        final String name = meterIdPrefix.name("token.authorization");
        allowedTimer = MoreMeters.newTimer(meterRegistry, name,
                                           meterIdPrefix.tags("result", "allowed",
                                                              "resource", resourceTagValue,
                                                              "action", athenzAction));
        deniedTimer = MoreMeters.newTimer(meterRegistry, name,
                                          meterIdPrefix.tags("result", "denied",
                                                             "resource", resourceTagValue,
                                                             "action", athenzAction));
    }

    @Override
    public HttpResponse serve(ServiceRequestContext ctx, HttpRequest req) throws Exception {
        final long startNanos = System.nanoTime();

        final String token = extractToken(req.headers());
        if (token == null) {
            record(deniedTimer, startNanos);
            return HttpResponse.of(HttpStatus.UNAUTHORIZED, MediaType.PLAIN_TEXT, "Missing token");
        }

        try {
            final CompletableFuture<String> resourceFuture = athenzResourceProvider.provide(ctx, req);
            final CompletableFuture<HttpResponse> future = resourceFuture
                    .thenApplyAsync(
                            athenzResource -> {
                                if (Strings.isNullOrEmpty(athenzResource)) {
                                    throw new IllegalArgumentException("Resource is null or empty");
                                }
                                final AccessCheckStatus status = authorizer.authorize(token, athenzResource,
                                                                                      athenzAction);
                                if (status == AccessCheckStatus.ALLOW) {
                                    record(allowedTimer, startNanos);
                                    try {
                                        return unwrap().serve(ctx, req);
                                    } catch (Exception e) {
                                        return Exceptions.throwUnsafely(e);
                                    }
                                } else {
                                    record(deniedTimer, startNanos);
                                    return HttpResponse.of(HttpStatus.UNAUTHORIZED, MediaType.PLAIN_TEXT,
                                                           status.toString());
                                }
                            },
                            ctx.blockingTaskExecutor())
                    .exceptionally(cause -> {
                        record(deniedTimer, startNanos);
                        return createErrorResponse(cause);
                    });
            return HttpResponse.of(future);
        } catch (Exception e) {
            record(deniedTimer, startNanos);
            return createErrorResponse(e);
        }
    }

    @Nullable
    private String extractToken(RequestHeaders headers) {
        for (AthenzTokenHeader tokenHeader : tokenHeaders) {
            final String token = headers.get(tokenHeader.headerName(), "");
            if (token.isEmpty()) {
                continue;
            }
            return token;
        }
        return null;
    }

    private static HttpResponse createErrorResponse(Throwable cause) {
        final Throwable peeled = Exceptions.peel(cause);
        if (peeled instanceof IllegalArgumentException) {
            return HttpResponse.of(HttpStatus.BAD_REQUEST, MediaType.PLAIN_TEXT,
                                   "Resource could not be resolved: " + cause.getMessage());
        }

        return Exceptions.throwUnsafely(peeled);
    }
}
