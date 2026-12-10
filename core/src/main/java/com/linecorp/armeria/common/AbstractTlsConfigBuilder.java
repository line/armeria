/*
 * Copyright 2023 LINE Corporation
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

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.Objects.requireNonNull;

import java.security.cert.X509Certificate;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;

import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.util.TlsEngineType;

import io.netty.handler.ssl.SslContextBuilder;

/**
 * A skeletal builder implementation for TLS configuration.
 */
@UnstableApi
public abstract class AbstractTlsConfigBuilder<SELF extends AbstractTlsConfigBuilder<SELF>> {

    private boolean allowsUnsafeCiphers;
    @Nullable
    private MeterIdPrefix meterIdPrefix;
    @Nullable
    private Consumer<SslContextBuilder> tlsCustomizer;
    @Nullable
    private Set<TlsVersion> tlsVersions;
    @Nullable
    private Set<String> alpnProtocols;
    @Nullable
    private Set<String> ciphers;
    @Nullable
    private TlsEngineType engineType;
    @Nullable
    private TrustManagerFactory trustManagerFactory;
    @Nullable
    private List<X509Certificate> trustedCertificates;
    @Nullable
    private List<TlsPeerVerifierFactory> verifierFactories;

    /**
     * Creates a new instance.
     */
    protected AbstractTlsConfigBuilder() {}

    /**
     * Creates a builder initialized with the specified TLS configuration.
     */
    protected AbstractTlsConfigBuilder(AbstractTlsConfig config) {
        allowsUnsafeCiphers = config.allowsUnsafeCiphers();
        meterIdPrefix = config.meterIdPrefix();
        tlsCustomizer = config.tlsCustomizer();
        tlsVersions = config.tlsVersions();
        alpnProtocols = config.alpnProtocols();
        ciphers = config.ciphers();
        engineType = config.engineType();
        trustManagerFactory = config.trustManagerFactory();
        trustedCertificates = config.trustedCertificates();
        verifierFactories = config.verifierFactories();
    }

    /**
     * Allows the bad cipher suites listed in
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#appendix-A">RFC7540</a> for TLS handshake.
     *
     * <p>Note that enabling this option increases the security risk of your connection.
     * Use it only when you must communicate with a legacy system that does not support
     * secure cipher suites.
     * See <a href="https://datatracker.ietf.org/doc/html/rfc7540#section-9.2.2">Section 9.2.2, RFC7540</a> for
     * more information. This option is disabled by default.
     *
     * @param allowsUnsafeCiphers Whether to allow the unsafe ciphers
     *
     * @deprecated It's not recommended to enable this option. Use it only when you have no other way to
     *             communicate with an insecure peer than this.
     */
    @Deprecated
    public SELF allowsUnsafeCiphers(boolean allowsUnsafeCiphers) {
        this.allowsUnsafeCiphers = allowsUnsafeCiphers;
        return self();
    }

    /**
     * Returns whether to allow the bad cipher suites listed in
     * <a href="https://datatracker.ietf.org/doc/html/rfc7540#appendix-A">RFC7540</a> for TLS handshake.
     */
    protected final boolean allowsUnsafeCiphers() {
        return allowsUnsafeCiphers;
    }

    /**
     * Adds a customizer for the underlying {@link SslContextBuilder}.
     * Customizers run in registration order after TLS settings are applied, but before Armeria sets ALPN.
     *
     * <p><strong>Warning:</strong> Use only for settings not exposed by the TLS configuration API.
     * Customizer settings may not be validated by Armeria and can weaken peer verification
     * or cause TLS handshake failures.
     *
     * <p><a href="https://github.com/line/armeria/issues/new/choose">Open a GitHub issue</a>
     * to propose a missing TLS setting.
     *
     * @deprecated Use explicit settings such as {@link #engineType(TlsEngineType)},
     *             {@link #tlsVersion(Iterable)}, and {@link #trustManagerFactory(TrustManagerFactory)} instead.
     */
    @Deprecated
    @SuppressWarnings("unchecked")
    public SELF tlsCustomizer(Consumer<? super SslContextBuilder> tlsCustomizer) {
        requireNonNull(tlsCustomizer, "tlsCustomizer");
        if (this.tlsCustomizer == null) {
            this.tlsCustomizer = (Consumer<SslContextBuilder>) tlsCustomizer;
        } else {
            this.tlsCustomizer = this.tlsCustomizer.andThen(tlsCustomizer);
        }
        return self();
    }

    /**
     * Returns the configured customizer, or {@code null} if unspecified.
     */
    protected final @Nullable Consumer<SslContextBuilder> tlsCustomizer() {
        return tlsCustomizer;
    }

    /**
     * Sets the {@link MeterIdPrefix} for the TLS metrics.
     */
    public SELF meterIdPrefix(MeterIdPrefix meterIdPrefix) {
        this.meterIdPrefix = requireNonNull(meterIdPrefix, "meterIdPrefix");
        return self();
    }

    /**
     * Returns the {@link MeterIdPrefix} for TLS metrics.
     */
    @Nullable
    protected final MeterIdPrefix meterIdPrefix() {
        return meterIdPrefix;
    }

    /**
     * Sets the enabled TLS protocol versions. See {@link #tlsVersion(Iterable)}.
     */
    public SELF tlsVersion(TlsVersion... tlsVersions) {
        requireNonNull(tlsVersions, "tlsVersions");
        return tlsVersion(ImmutableList.copyOf(tlsVersions));
    }

    /**
     * Sets the enabled TLS protocol versions.
     * By default, both versions are enabled where supported by the selected {@link TlsEngineType}.
     */
    public SELF tlsVersion(Iterable<TlsVersion> tlsVersions) {
        final Iterator<TlsVersion> iterator = requireNonNull(tlsVersions, "tlsVersions").iterator();
        checkArgument(iterator.hasNext(), "At least one TLS version must be specified.");
        this.tlsVersions = ImmutableSet.copyOf(iterator);
        return self();
    }

    /**
     * Returns the explicitly configured TLS protocol versions, or {@code null} if unspecified.
     */
    protected final @Nullable Set<TlsVersion> tlsVersions() {
        return tlsVersions;
    }

    /**
     * Returns the configured ALPN protocols, or {@code null} if unspecified.
     */
    protected final @Nullable Set<String> alpnProtocols() {
        return alpnProtocols;
    }

    /**
     * Sets the already validated ALPN protocols.
     */
    protected final void setAlpnProtocols(Set<String> alpnProtocols) {
        this.alpnProtocols = alpnProtocols;
    }

    /**
     * Sets the cipher suites to use.
     */
    public SELF ciphers(String... ciphers) {
        requireNonNull(ciphers, "ciphers");
        return ciphers(ImmutableList.copyOf(ciphers));
    }

    /**
     * Sets the cipher suites to use.
     */
    public SELF ciphers(Iterable<String> ciphers) {
        final Iterator<String> iterator = requireNonNull(ciphers, "ciphers").iterator();
        checkArgument(iterator.hasNext(), "At least one cipher must be specified.");
        this.ciphers = ImmutableSet.copyOf(iterator);
        return self();
    }

    /**
     * Returns the configured cipher suites, or {@code null} if unspecified.
     */
    protected final @Nullable Set<String> ciphers() {
        return ciphers;
    }

    /**
     * Sets the factory used to verify peers and clears any previously configured
     * {@linkplain #trustedCertificates(Iterable) trusted certificates}.
     *
     * <p>If at least one {@linkplain #verifierFactories(Iterable) peer verifier factory} is configured,
     * this factory must provide an {@link X509ExtendedTrustManager} to create the SSL context.
     */
    public SELF trustManagerFactory(TrustManagerFactory trustManagerFactory) {
        this.trustManagerFactory = requireNonNull(trustManagerFactory, "trustManagerFactory");
        trustedCertificates = null;
        return self();
    }

    /** Returns the configured trust manager factory. */
    protected final @Nullable TrustManagerFactory trustManagerFactory() {
        return trustManagerFactory;
    }

    /**
     * Sets the trusted certificates to use for peer verification. See {@link #trustedCertificates(Iterable)}.
     */
    public SELF trustedCertificates(X509Certificate... trustedCertificates) {
        requireNonNull(trustedCertificates, "trustedCertificates");
        return trustedCertificates(ImmutableList.copyOf(trustedCertificates));
    }

    /**
     * Sets the trusted certificates to use for peer verification and clears any previously configured
     * {@link #trustManagerFactory(TrustManagerFactory) trust manager factory}.
     * An empty list clears both settings.
     */
    public SELF trustedCertificates(Iterable<X509Certificate> trustedCertificates) {
        requireNonNull(trustedCertificates, "trustedCertificates");
        final List<X509Certificate> certificates = ImmutableList.copyOf(trustedCertificates);
        this.trustedCertificates = certificates.isEmpty() ? null : certificates;
        trustManagerFactory = null;
        return self();
    }

    /**
     * Returns the configured trusted certificates, or {@code null} if unspecified.
     */
    protected final @Nullable List<X509Certificate> trustedCertificates() {
        return trustedCertificates;
    }

    /**
     * Sets the TLS peer verifier factories that will be used to verify the peer.
     * Note that {@link TlsPeerVerifierFactory#create(TlsPeerVerifier)} will be applied in the
     * reverse order.
     * @see TlsPeerVerifierFactory
     */
    public SELF verifierFactories(TlsPeerVerifierFactory... verifierFactories) {
        requireNonNull(verifierFactories, "verifierFactories");
        return verifierFactories(ImmutableList.copyOf(verifierFactories));
    }

    /**
     * Sets the TLS peer verifier factories that will be used to verify the peer.
     * Note that {@link TlsPeerVerifierFactory#create(TlsPeerVerifier)} will be applied in the
     * reverse order.
     * @see TlsPeerVerifierFactory
     */
    public SELF verifierFactories(Iterable<TlsPeerVerifierFactory> verifierFactories) {
        requireNonNull(verifierFactories, "verifierFactories");
        final List<TlsPeerVerifierFactory> factories = ImmutableList.copyOf(verifierFactories);
        this.verifierFactories = factories.isEmpty() ? null : factories;
        return self();
    }

    /**
     * Returns the configured TLS peer verifier factories, or {@code null} if unspecified.
     */
    protected final @Nullable List<TlsPeerVerifierFactory> verifierFactories() {
        return verifierFactories;
    }

    /**
     * Sets the TLS engine type to use.
     */
    public SELF engineType(TlsEngineType engineType) {
        this.engineType = requireNonNull(engineType, "engineType");
        return self();
    }

    /**
     * Returns the configured TLS engine type.
     */
    protected final @Nullable TlsEngineType engineType() {
        return engineType;
    }

    // TODO(ikhoon): Add the required SslContextBuilder options here.

    @SuppressWarnings("unchecked")
    private SELF self() {
        return (SELF) this;
    }
}
