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
 */

package com.linecorp.armeria.common;

import static com.google.common.base.MoreObjects.firstNonNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.linecorp.armeria.internal.common.util.SslContextUtil.DEFAULT_ALPN_PROTOCOLS;
import static com.linecorp.armeria.internal.common.util.SslContextUtil.DEFAULT_CIPHERS;
import static java.util.Objects.requireNonNull;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;

import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.util.Exceptions;
import com.linecorp.armeria.common.util.TlsEngineType;
import com.linecorp.armeria.internal.common.util.MinifiedBouncyCastleProvider;
import com.linecorp.armeria.internal.common.util.SslContextUtil;

import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolConfig.Protocol;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.SupportedCipherSuiteFilter;
import io.netty.util.ReferenceCountUtil;

/**
 * A TLS configuration with the local identity needed to create an SSL context.
 */
@UnstableApi
public interface TlsSpec {

    /**
     * Returns the configured TLS protocol versions, or {@code null} if unspecified.
     */
    @Nullable Set<TlsVersion> tlsVersions();

    /**
     * Returns the configured ALPN protocols, or {@code null} if unspecified.
     */
    @Nullable Set<String> alpnProtocols();

    /**
     * Validates the configured cipher suites for HTTP/2 when the specification enables TLS 1.2 only.
     */
    void validate();

    /**
     * Applies the specified TLS engine, versions and cipher suites to the
     * {@link SslContextBuilder} after the customizer runs.
     */
    default void configureSslContext(SslContextBuilder builder) {
        requireNonNull(builder, "builder");
        final TlsEngineType engineType = engineType();
        final Set<TlsVersion> tlsVersions = tlsVersions();
        final Set<String> ciphers = ciphers();

        if (engineType != null) {
            builder.sslProvider(engineType.sslProvider());
        }
        if (ciphers != null) {
            builder.ciphers(ciphers, SupportedCipherSuiteFilter.INSTANCE);
        }
        if (tlsVersions != null) {
            builder.protocols(tlsVersions.stream()
                                         .map(TlsVersion::protocolName)
                                         .collect(toImmutableList()));
        }
    }

    /**
     * Returns the configured cipher suites, or {@code null} if unspecified.
     */
    @Nullable Set<String> ciphers();

    /**
     * Returns the TLS key pair, or {@code null} if not configured.
     */
    @Nullable TlsKeyPair tlsKeyPair();

    /**
     * Returns the configured trusted certificates, or {@code null} if unspecified.
     */
    @Nullable List<X509Certificate> trustedCertificates();

    /**
     * Returns the configured TLS peer verifier factories, or {@code null} if unspecified.
     */
    @Nullable List<TlsPeerVerifierFactory> verifierFactories();

    /**
     * Returns the configured TLS engine type, or {@code null} if unspecified.
     */
    @Nullable TlsEngineType engineType();

    /**
     * Returns the configured TLS customizer, or {@code null} if unspecified.
     * This method is introduced for backwards compatibility and will be removed.
     * @deprecated will be removed
     */
    @Deprecated
    @Nullable Consumer<? super SslContextBuilder> tlsCustomizer();

    /**
     * Returns the key manager factory, or {@code null} if not configured.
     */
    @Nullable KeyManagerFactory keyManagerFactory();

    /**
     * Returns the trust manager factory, or {@code null} if not configured.
     */
    @Nullable TrustManagerFactory trustManagerFactory();

    /**
     * Returns whether unsafe ciphers are allowed for this TLS configuration.
     */
    boolean allowsUnsafeCiphers();

    /**
     * Returns {@code true} if this is a server-side TLS specification, {@code false} otherwise.
     */
    boolean isServer();

    /**
     * Returns the configured prefix for TLS metrics, or {@code null} if unspecified.
     */
    @Nullable MeterIdPrefix meterIdPrefix();

    /**
     * Creates a new {@link SslContext} using this specification and the defaults for unspecified settings.
     * Explicit TLS spec settings override values set by the customizer.
     * The customizer can replace built-in trust settings that disable certificate verification.
     * The caller must release the context with {@link ReferenceCountUtil#release(Object)} when it is no
     * longer needed.
     */
    default SslContext toSslContext() {
        final TlsEngineType engineType = engineType();
        final SslProvider provider;
        if (engineType != null) {
            provider = engineType.sslProvider();
        } else {
            provider = Flags.tlsEngineType().sslProvider();
        }

        final Set<TlsVersion> tlsVersions = tlsVersions();
        final List<String> defaultTlsVersions = SslContextUtil.supportedTlsVersions(provider)
                                                              .stream()
                                                              .map(TlsVersion::protocolName)
                                                              .collect(toImmutableList());
        final Consumer<? super SslContextBuilder> tlsCustomizer = tlsCustomizer();
        // A customizer can select a different JSSE provider even when the engine is set to JDK.
        final boolean providerFixed = tlsCustomizer == null || engineType == TlsEngineType.OPENSSL;
        if (tlsVersions != null && providerFixed) {
            SslContextUtil.checkVersionsSupported(tlsVersions, defaultTlsVersions, provider.name());
        }
        final Set<String> alpnProtocols = firstNonNull(alpnProtocols(), DEFAULT_ALPN_PROTOCOLS);
        final boolean server = isServer();
        final TlsKeyPair tlsKeyPair = tlsKeyPair();
        final KeyManagerFactory keyManagerFactory = keyManagerFactory();
        final List<TlsPeerVerifierFactory> verifierFactories =
                firstNonNull(verifierFactories(), ImmutableList.of());
        final TrustManagerFactory trustManagerFactory = trustManagerFactory();
        final List<X509Certificate> trustedCertificates =
                firstNonNull(trustedCertificates(), ImmutableList.of());
        final boolean allowsUnsafeCiphers = allowsUnsafeCiphers();

        final boolean noVerifyTrust = SslContextUtil.isNoVerifyTrust(
                verifierFactories, trustManagerFactory, trustedCertificates.isEmpty());

        return MinifiedBouncyCastleProvider.call(() -> {
            SslContext sslContext = null;
            try {
                final SslContextBuilder builder;
                if (server) {
                    if (tlsKeyPair != null) {
                        builder = SslContextBuilder.forServer(tlsKeyPair.privateKey(),
                                                              tlsKeyPair.certificateChain());
                    } else {
                        builder = SslContextBuilder.forServer(
                                requireNonNull(keyManagerFactory, "keyManagerFactory"));
                    }
                } else {
                    builder = SslContextBuilder.forClient();
                }

                // Apply the default TLS settings.
                builder.sslProvider(provider)
                       .ciphers(DEFAULT_CIPHERS, SupportedCipherSuiteFilter.INSTANCE)
                       .protocols(defaultTlsVersions);
                if (!server) {
                    builder.endpointIdentificationAlgorithm("HTTPS");
                }

                // A customizer can replace a built-in verification opt-out with its own trust manager.
                if (tlsCustomizer != null && !noVerifyTrust) {
                    tlsCustomizer.accept(builder);
                }

                if (!verifierFactories.isEmpty()) {
                    builder.trustManager(SslContextUtil.toTrustManager(
                            trustManagerFactory, trustedCertificates, verifierFactories, server));
                } else if (trustManagerFactory != null) {
                    builder.trustManager(trustManagerFactory);
                } else if (!trustedCertificates.isEmpty()) {
                    builder.trustManager(trustedCertificates);
                }

                if (tlsCustomizer != null && noVerifyTrust) {
                    tlsCustomizer.accept(builder);
                }

                // Apply the explicit TLS settings.
                configureSslContext(builder);

                builder.applicationProtocolConfig(new ApplicationProtocolConfig(
                        Protocol.ALPN,
                        // These failure behaviors are supported by both OpenSSL and JDK providers.
                        SelectorFailureBehavior.NO_ADVERTISE, SelectedListenerFailureBehavior.ACCEPT,
                        alpnProtocols));
                sslContext = builder.build();
                if (tlsVersions != null && !providerFixed) {
                    SslContextUtil.checkVersionsSupported(tlsVersions, sslContext);
                }

                // Validate the cipher suites enabled by Netty.
                final List<String> enabledCiphers = sslContext.cipherSuites();
                checkState(!enabledCiphers.isEmpty(),
                           "SSLContext has no cipher suites enabled. " +
                           "You must specify at least one cipher suite.");
                if (alpnProtocols.contains(ApplicationProtocolNames.HTTP_2)) {
                    SslContextUtil.validateRequiredHttp2Cipher(
                            enabledCiphers, allowsUnsafeCiphers, tlsVersions);
                    SslContextUtil.validateProhibitedHttp2Ciphers(enabledCiphers, allowsUnsafeCiphers);
                }
                return sslContext;
            } catch (Throwable cause) {
                ReferenceCountUtil.release(sslContext);
                return Exceptions.throwUnsafely(cause);
            }
        });
    }
}
