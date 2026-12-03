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

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import javax.net.ssl.TrustManagerFactory;

import com.google.common.base.MoreObjects;

import com.linecorp.armeria.common.AbstractTlsConfig;
import com.linecorp.armeria.common.TlsPeerVerifierFactory;
import com.linecorp.armeria.common.TlsProvider;
import com.linecorp.armeria.common.TlsVersion;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.util.TlsEngineType;

import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContextBuilder;

/**
 * Provides server-side TLS policy for {@link TlsProvider} and {@link ServerTlsSpec}.
 */
@UnstableApi
public class ServerTlsConfig extends AbstractTlsConfig {

    /**
     * Returns a new {@link ServerTlsConfigBuilder}.
     */
    public static ServerTlsConfigBuilder builder() {
        return new ServerTlsConfigBuilder();
    }

    @Nullable
    private final ClientAuth clientAuth;

    ServerTlsConfig(boolean allowsUnsafeCiphers, @Nullable MeterIdPrefix meterIdPrefix,
                    @Nullable Consumer<SslContextBuilder> tlsCustomizer,
                    @Nullable Set<TlsVersion> tlsVersions, @Nullable Set<String> alpnProtocols,
                    @Nullable Set<String> ciphers, @Nullable List<X509Certificate> trustedCertificates,
                    @Nullable List<TlsPeerVerifierFactory> verifierFactories,
                    @Nullable TlsEngineType engineType,
                    @Nullable TrustManagerFactory trustManagerFactory, @Nullable ClientAuth clientAuth) {
        super(allowsUnsafeCiphers, meterIdPrefix, tlsCustomizer,
              tlsVersions, alpnProtocols, ciphers, trustedCertificates, verifierFactories,
              engineType, trustManagerFactory);
        this.clientAuth = clientAuth;
    }

    /**
     * Returns the configured client authentication mode, or {@code null} if unspecified.
     */
    public final @Nullable ClientAuth clientAuth() {
        return clientAuth;
    }

    /**
     * Returns the configured TLS engine type, or {@code null} if unspecified.
     */
    public final @Nullable TlsEngineType tlsEngineType() {
        return engineType();
    }

    @Override
    public boolean equals(@Nullable Object o) {
        if (!super.equals(o)) {
            return false;
        }
        if (!(o instanceof ServerTlsConfig)) {
            return false;
        }
        return clientAuth == ((ServerTlsConfig) o).clientAuth;
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), clientAuth);
    }

    @Override
    public String toString() {
        return MoreObjects.toStringHelper(this)
                          .omitNullValues()
                          .add("allowsUnsafeCiphers", allowsUnsafeCiphers())
                          .add("meterIdPrefix", meterIdPrefix())
                          .add("clientAuth", clientAuth)
                          .add("tlsCustomizer", tlsCustomizer())
                          .add("tlsEngineType", tlsEngineType())
                          .toString();
    }
}
