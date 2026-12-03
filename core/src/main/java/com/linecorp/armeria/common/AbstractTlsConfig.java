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

package com.linecorp.armeria.common;

import static com.google.common.base.MoreObjects.firstNonNull;
import static com.linecorp.armeria.internal.common.util.SslContextUtil.DEFAULT_ALPN_PROTOCOLS;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import javax.net.ssl.TrustManagerFactory;

import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.util.TlsEngineType;
import com.linecorp.armeria.internal.common.util.SslContextUtil;

import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.SslContextBuilder;

/**
 * Provides common configuration for TLS.
 */
@UnstableApi
public abstract class AbstractTlsConfig {

    private final boolean allowsUnsafeCiphers;
    @Nullable
    private final MeterIdPrefix meterIdPrefix;
    private final Consumer<SslContextBuilder> tlsCustomizer;
    @Nullable
    private final Set<TlsVersion> tlsVersions;
    @Nullable
    private final Set<String> alpnProtocols;
    @Nullable
    private final Set<String> ciphers;
    private final List<X509Certificate> trustedCertificates;
    private final List<TlsPeerVerifierFactory> verifierFactories;
    @Nullable
    private final TlsEngineType engineType;
    @Nullable
    private final TrustManagerFactory trustManagerFactory;

    /**
     * Creates a new instance with the specified TLS policy. The collections must be immutable.
     */
    protected AbstractTlsConfig(boolean allowsUnsafeCiphers, @Nullable MeterIdPrefix meterIdPrefix,
                                Consumer<SslContextBuilder> tlsCustomizer,
                                @Nullable Set<TlsVersion> tlsVersions, @Nullable Set<String> alpnProtocols,
                                @Nullable Set<String> ciphers, List<X509Certificate> trustedCertificates,
                                List<TlsPeerVerifierFactory> verifierFactories,
                                @Nullable TlsEngineType engineType,
                                @Nullable TrustManagerFactory trustManagerFactory) {
        this.allowsUnsafeCiphers = allowsUnsafeCiphers;
        this.meterIdPrefix = meterIdPrefix;
        this.tlsCustomizer = tlsCustomizer;
        this.tlsVersions = tlsVersions;
        this.alpnProtocols = alpnProtocols;
        this.ciphers = ciphers;
        this.trustedCertificates = trustedCertificates;
        this.verifierFactories = verifierFactories;
        this.engineType = engineType;
        this.trustManagerFactory = trustManagerFactory;
    }

    /**
     * Returns whether to allow the bad cipher suites listed in
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#appendix-A">RFC7540</a> for TLS handshake.
     */
    public final boolean allowsUnsafeCiphers() {
        return allowsUnsafeCiphers;
    }

    /**
     * Returns the configured prefix for TLS metrics, or {@code null} if unspecified.
     */
    @Nullable
    public final MeterIdPrefix meterIdPrefix() {
        return meterIdPrefix;
    }

    /**
     * Returns the {@link Consumer} which can arbitrarily configure the {@link SslContextBuilder}.
     * @deprecated Use the TLS spec API to configure HTTP TLS settings.
     */
    @Deprecated
    public final Consumer<SslContextBuilder> tlsCustomizer() {
        return tlsCustomizer;
    }

    /**
     * Returns the configured TLS protocol versions, or {@code null} if unspecified.
     */
    public final @Nullable Set<TlsVersion> tlsVersions() {
        return tlsVersions;
    }

    /**
     * Returns the configured ALPN protocols, or {@code null} if unspecified.
     */
    public final @Nullable Set<String> alpnProtocols() {
        return alpnProtocols;
    }

    /**
     * Returns the configured cipher suites, or {@code null} if unspecified.
     */
    public final @Nullable Set<String> ciphers() {
        return ciphers;
    }

    /**
     * Returns the trusted certificates for peer verification.
     */
    public final List<X509Certificate> trustedCertificates() {
        return trustedCertificates;
    }

    /**
     * Returns the TLS peer verifier factories.
     */
    public final List<TlsPeerVerifierFactory> verifierFactories() {
        return verifierFactories;
    }

    /**
     * Returns the configured TLS engine type, or {@code null} if unspecified.
     */
    public final @Nullable TlsEngineType engineType() {
        return engineType;
    }

    /**
     * Returns the trust manager factory, or {@code null} if not configured.
     */
    public final @Nullable TrustManagerFactory trustManagerFactory() {
        return trustManagerFactory;
    }

    /**
     * Returns whether unsafe ciphers are allowed for this TLS configuration.
     * @deprecated will be removed
     */
    @Deprecated
    public final boolean allowUnsafeCiphers() {
        return allowsUnsafeCiphers();
    }

    /**
     * Validates the configured cipher suites for HTTP/2 when the specification enables TLS 1.2 only.
     */
    public final void validate() {
        final Set<String> alpnProtocols = firstNonNull(this.alpnProtocols, DEFAULT_ALPN_PROTOCOLS);
        if (ciphers != null && alpnProtocols.contains(ApplicationProtocolNames.HTTP_2)) {
            SslContextUtil.validateRequiredHttp2Cipher(ciphers, allowsUnsafeCiphers, tlsVersions);
        }
    }

    @Override
    public boolean equals(@Nullable Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        final AbstractTlsConfig that = (AbstractTlsConfig) o;
        return allowsUnsafeCiphers == that.allowsUnsafeCiphers &&
               engineType == that.engineType &&
               Objects.equals(tlsVersions, that.tlsVersions) &&
               Objects.equals(alpnProtocols, that.alpnProtocols) &&
               Objects.equals(ciphers, that.ciphers) &&
               trustedCertificates.equals(that.trustedCertificates) &&
               verifierFactories.equals(that.verifierFactories) &&
               Objects.equals(trustManagerFactory, that.trustManagerFactory) &&
               Objects.equals(meterIdPrefix, that.meterIdPrefix) &&
               tlsCustomizer.equals(that.tlsCustomizer);
    }

    @Override
    public int hashCode() {
        return Objects.hash(allowsUnsafeCiphers, meterIdPrefix, tlsCustomizer,
                            tlsVersions, alpnProtocols, ciphers, trustedCertificates, verifierFactories,
                            engineType, trustManagerFactory);
    }
}
