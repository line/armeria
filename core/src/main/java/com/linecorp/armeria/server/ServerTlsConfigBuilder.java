/*
 * Copyright 2024 LINE Corporation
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

import static java.util.Objects.requireNonNull;

import com.linecorp.armeria.common.AbstractTlsConfigBuilder;
import com.linecorp.armeria.common.Flags;
import com.linecorp.armeria.common.TlsProvider;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.util.TlsEngineType;

import io.netty.handler.ssl.ClientAuth;

/**
 * Builds server-side TLS policy for {@link TlsProvider} and {@link ServerTlsSpec}.
 */
@UnstableApi
public class ServerTlsConfigBuilder extends AbstractTlsConfigBuilder<ServerTlsConfigBuilder> {

    @Nullable
    private ClientAuth clientAuth;

    ServerTlsConfigBuilder() {}

    ServerTlsConfigBuilder(ServerTlsConfig config) {
        super(config);
        clientAuth = config.clientAuth();
    }

    /**
     * Sets the client authentication mode.
     */
    public ServerTlsConfigBuilder clientAuth(ClientAuth clientAuth) {
        this.clientAuth = requireNonNull(clientAuth, "clientAuth");
        return this;
    }

    @Nullable
    final ClientAuth clientAuth() {
        return clientAuth;
    }

    /**
     * Sets the {@link TlsEngineType} to use for TLS.
     * If unspecified, {@link Flags#tlsEngineType()} is used when creating the SSL context.
     */
    public ServerTlsConfigBuilder tlsEngineType(TlsEngineType tlsEngineType) {
        return engineType(requireNonNull(tlsEngineType, "tlsEngineType"));
    }

    /**
     * Returns a newly created {@link ServerTlsConfig} based on the properties of this builder.
     */
    public ServerTlsConfig build() {
        return new ServerTlsConfig(allowsUnsafeCiphers(), meterIdPrefix(), tlsCustomizer(),
                                   tlsVersions(), alpnProtocols(), ciphers(),
                                   trustedCertificates(), verifierFactories(), engineType(),
                                   trustManagerFactory(), clientAuth);
    }
}
