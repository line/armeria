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

package com.linecorp.armeria.client;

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

import io.netty.handler.ssl.SslContextBuilder;

/**
 * Provides client-side TLS policy for {@link TlsProvider} and {@link ClientTlsSpec}.
 */
@UnstableApi
public class ClientTlsConfig extends AbstractTlsConfig {

    static final ClientTlsConfig NOOP = builder().build();

    /**
     * Returns a new {@link ClientTlsConfigBuilder}.
     */
    public static ClientTlsConfigBuilder builder() {
        return new ClientTlsConfigBuilder();
    }

    private final boolean tlsNoVerifySet;
    @Nullable
    private final Set<String> insecureHosts;

    @Nullable
    private final String endpointIdentificationAlgorithm;

    ClientTlsConfig(boolean allowsUnsafeCiphers, @Nullable MeterIdPrefix meterIdPrefix,
                    @Nullable Consumer<SslContextBuilder> tlsCustomizer,
                    @Nullable Set<TlsVersion> tlsVersions, @Nullable Set<String> alpnProtocols,
                    @Nullable Set<String> ciphers, @Nullable List<X509Certificate> trustedCertificates,
                    @Nullable List<TlsPeerVerifierFactory> verifierFactories,
                    @Nullable TlsEngineType engineType,
                    @Nullable TrustManagerFactory trustManagerFactory, boolean tlsNoVerifySet,
                    @Nullable Set<String> insecureHosts, @Nullable String endpointIdentificationAlgorithm) {
        super(allowsUnsafeCiphers, meterIdPrefix, tlsCustomizer,
              tlsVersions, alpnProtocols, ciphers, trustedCertificates, verifierFactories,
              engineType, trustManagerFactory);
        this.tlsNoVerifySet = tlsNoVerifySet;
        this.insecureHosts = insecureHosts;
        this.endpointIdentificationAlgorithm = endpointIdentificationAlgorithm;
    }

    /**
     * Returns the configured JSSE hostname verification algorithm, or {@code null} if unspecified.
     * An empty string {@code ""} disables JSSE hostname verification.
     */
    public final @Nullable String endpointIdentificationAlgorithm() {
        return endpointIdentificationAlgorithm;
    }

    /**
     * Returns whether the verification of server's TLS certificate chain is disabled.
     */
    public final boolean tlsNoVerifySet() {
        return tlsNoVerifySet;
    }

    /**
     * Returns the configured hosts with TLS certificate verification disabled, or {@code null} if unspecified.
     */
    public final @Nullable Set<String> insecureHosts() {
        return insecureHosts;
    }

    @Override
    public boolean equals(@Nullable Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        if (!super.equals(o)) {
            return false;
        }

        final ClientTlsConfig that = (ClientTlsConfig) o;
        return tlsNoVerifySet == that.tlsNoVerifySet &&
               Objects.equals(insecureHosts, that.insecureHosts) &&
               Objects.equals(endpointIdentificationAlgorithm, that.endpointIdentificationAlgorithm);
    }

    @Override
    public int hashCode() {
        return Objects.hash(super.hashCode(), tlsNoVerifySet, insecureHosts, endpointIdentificationAlgorithm);
    }

    @Override
    public String toString() {
        return MoreObjects.toStringHelper(this)
                          .add("allowsUnsafeCiphers", allowsUnsafeCiphers())
                          .add("meterIdPrefix", meterIdPrefix())
                          .add("tlsCustomizer", tlsCustomizer())
                          .add("tlsNoVerifySet", tlsNoVerifySet)
                          .add("insecureHosts", insecureHosts)
                          .toString();
    }
}
