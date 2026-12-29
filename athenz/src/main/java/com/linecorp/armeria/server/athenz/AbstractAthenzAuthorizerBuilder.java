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

package com.linecorp.armeria.server.athenz;

import static com.google.common.base.MoreObjects.firstNonNull;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static java.util.Objects.requireNonNull;

import java.net.URI;
import java.time.Duration;

import com.yahoo.athenz.zpe.ZpeConsts;

import com.linecorp.armeria.client.athenz.ZtsBaseClient;
import com.linecorp.armeria.common.Flags;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.metric.MeterIdPrefix;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * A base builder for creating an Athenz authorizer that checks access permissions using Athenz policies.
 */
@UnstableApi
public abstract class AbstractAthenzAuthorizerBuilder<SELF extends AbstractAthenzAuthorizerBuilder<SELF>> {

    private static final MeterIdPrefix DEFAULT_METER_ID_PREFIX = new MeterIdPrefix("armeria.server.athenz");
    private static final Duration DEFAULT_OAUTH2_KEYS_REFRESH_INTERVAL = Duration.ofHours(1);
    private static final String DEFAULT_OAUTH2_KEY_PATH = "/oauth2/keys?rfc=true";
    private static final int MAX_TOKEN_CACHE_SIZE = 10240;

    private Duration oauth2KeysRefreshInterval = DEFAULT_OAUTH2_KEYS_REFRESH_INTERVAL;

    @Nullable
    private final ZtsBaseClient ztsBaseClient;
    @Nullable
    private final AthenzAuthorizer authorizer;
    @Nullable
    private AthenzPolicyConfig policyConfig;
    private String oauth2KeysPath = DEFAULT_OAUTH2_KEY_PATH;
    private int maxTokenCacheSize = MAX_TOKEN_CACHE_SIZE;
    private MeterIdPrefix meterIdPrefix = DEFAULT_METER_ID_PREFIX;
    @Nullable
    private MeterRegistry meterRegistry;

    AbstractAthenzAuthorizerBuilder(ZtsBaseClient ztsBaseClient) {
        this.ztsBaseClient = ztsBaseClient;
        authorizer = null;
    }

    AbstractAthenzAuthorizerBuilder(AthenzAuthorizer authorizer) {
        ztsBaseClient = null;
        this.authorizer = authorizer;
    }

    /**
     * Sets the {@link AthenzPolicyConfig} to fetch Athenz policies from the ZTS server.
     * This setting is required when building an authorizer from a {@link ZtsBaseClient}.
     *
     * @throws IllegalStateException if an existing {@link AthenzAuthorizer} was supplied
     */
    public final SELF policyConfig(AthenzPolicyConfig policyConfig) {
        checkCanConfigureAuthorizer("policyConfig");
        requireNonNull(policyConfig, "policyConfig");
        this.policyConfig = policyConfig;
        return self();
    }

    /**
     * Sets the interval for refreshing OAuth2 keys from the ZTS server.
     * If not set, defaults to 1 hour.
     *
     * @throws IllegalStateException if an existing {@link AthenzAuthorizer} was supplied
     */
    public final SELF oauth2KeysRefreshInterval(Duration oauth2KeysRefreshInterval) {
        checkCanConfigureAuthorizer("oauth2KeysRefreshInterval");
        requireNonNull(oauth2KeysRefreshInterval, "oauth2KeysRefreshInterval");
        this.oauth2KeysRefreshInterval = oauth2KeysRefreshInterval;
        return self();
    }

    /**
     * Sets the URI to fetch OAuth2 keys (JWK) from the ZTS server. The path is relative to the base {@link URI}
     * of {@link ZtsBaseClient}.
     * If not set, defaults to {@value #DEFAULT_OAUTH2_KEY_PATH}.
     * If {@value ZpeConsts#ZPE_PROP_JWK_URI} is set as a system property, this option is ignored.
     *
     * @throws IllegalStateException if an existing {@link AthenzAuthorizer} was supplied
     */
    public final SELF oauth2KeysPath(String oauth2KeysPath) {
        checkCanConfigureAuthorizer("oauth2KeysPath");
        requireNonNull(oauth2KeysPath, "oauth2KeysPath");
        checkArgument(!oauth2KeysPath.isEmpty(), "oauth2KeysPath must not be empty");
        checkArgument(oauth2KeysPath.charAt(0) == '/',
                      "oauth2KeysPath: %s (expected: a relative path starting with '/')",
                      oauth2KeysPath);
        this.oauth2KeysPath = oauth2KeysPath;
        return self();
    }

    /**
     * Set the limit of role and access tokens that are cached to improve the performance of validating
     * signatures since the tokens must be re-used by clients until they're about to be expired.
     * If not set, defaults to {@value MAX_TOKEN_CACHE_SIZE}.
     *
     * @throws IllegalStateException if an existing {@link AthenzAuthorizer} was supplied
     */
    public final SELF maxTokenCacheSize(int maxTokenCacheSize) {
        checkCanConfigureAuthorizer("maxTokenCacheSize");
        checkArgument(maxTokenCacheSize > 0, "maxTokenCacheSize: %s (expected > 0)", maxTokenCacheSize);
        this.maxTokenCacheSize = maxTokenCacheSize;
        return self();
    }

    /**
     * Sets the {@link MeterIdPrefix} for metrics. When an existing {@link AthenzAuthorizer} is supplied,
     * this setting applies only to the service's request authorization metrics.
     * If not set, a default {@link MeterIdPrefix} with the name {@code "armeria.server.athenz"} is used.
     */
    public SELF meterIdPrefix(MeterIdPrefix meterIdPrefix) {
        this.meterIdPrefix = requireNonNull(meterIdPrefix, "meterIdPrefix");
        return self();
    }

    MeterIdPrefix meterIdPrefix() {
        return meterIdPrefix;
    }

    /**
     * Sets the {@link MeterRegistry} for metrics. When an existing {@link AthenzAuthorizer} is supplied,
     * this setting applies only to the service's request authorization metrics.
     */
    public SELF meterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = requireNonNull(meterRegistry, "meterRegistry");
        return self();
    }

    @Nullable
    MeterRegistry meterRegistry() {
        return meterRegistry;
    }

    final AthenzAuthorizer buildAuthorizer() {
        if (authorizer != null) {
            return authorizer;
        }
        assert ztsBaseClient != null;
        checkState(policyConfig != null, "policyConfig must be set before creating an " +
                                         "Athenz authorizer");
        final AthenzPublicKeyProvider publicKeyStore = new AthenzPublicKeyProvider(
                ztsBaseClient, oauth2KeysRefreshInterval, oauth2KeysPath);
        // NB: publicKeyStore.init() will block until the initial keys are loaded.
        publicKeyStore.init();
        final AthenzPolicyClient zpeClient =
                new AthenzPolicyClient(ztsBaseClient, policyConfig, publicKeyStore, maxTokenCacheSize,
                                       firstNonNull(meterRegistry, Flags.meterRegistry()), meterIdPrefix);
        // NB: zpeClient.init() will block until the initial policy data is loaded.
        zpeClient.init(null);
        return new AthenzAuthorizer(new MinifiedAuthZpeClient(ztsBaseClient,
                                                              publicKeyStore,
                                                              zpeClient,
                                                              oauth2KeysPath));
    }

    private void checkCanConfigureAuthorizer(String setting) {
        checkState(authorizer == null, "%s cannot be set when using an existing AthenzAuthorizer", setting);
    }

    @SuppressWarnings("unchecked")
    private SELF self() {
        return (SELF) this;
    }
}
