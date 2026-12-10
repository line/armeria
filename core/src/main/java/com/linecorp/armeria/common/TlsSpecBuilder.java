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

import java.security.cert.X509Certificate;
import java.util.function.Consumer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.util.TlsEngineType;

import io.netty.handler.ssl.SslContextBuilder;

/**
 * A builder for a TLS configuration with a local identity.
 */
@UnstableApi
public interface TlsSpecBuilder<SELF extends TlsSpecBuilder<SELF, T>, T> {

    /**
     * Sets the enabled TLS protocol versions. See {@link #tlsVersion(Iterable)}.
     */
    SELF tlsVersion(TlsVersion... tlsVersions);

    /**
     * Sets the enabled TLS protocol versions.
     * By default, both versions are enabled where supported by the selected {@link TlsEngineType}.
     */
    SELF tlsVersion(Iterable<TlsVersion> tlsVersions);

    /**
     * Sets the cipher suites to use.
     */
    SELF ciphers(String... ciphers);

    /**
     * Sets the cipher suites to use.
     */
    SELF ciphers(Iterable<String> ciphers);

    /**
     * Sets the key pair that supplies the local TLS identity.
     */
    SELF tlsKeyPair(TlsKeyPair tlsKeyPair);

    /**
     * Sets the factory that supplies the local TLS identity. A key pair may also be supplied via
     * {@link #tlsKeyPair(TlsKeyPair)}. These two sources are mutually exclusive.
     */
    SELF keyManagerFactory(KeyManagerFactory keyManagerFactory);

    /**
     * Sets the factory used to verify peers and clears any previously configured
     * {@linkplain #trustedCertificates(Iterable) trusted certificates}.
     *
     * <p>If at least one {@linkplain #verifierFactories(Iterable) peer verifier factory} is configured,
     * this factory must provide an {@link X509ExtendedTrustManager} to create the SSL context.
     */
    SELF trustManagerFactory(TrustManagerFactory trustManagerFactory);

    /**
     * Sets the trusted certificates to use for peer verification. See {@link #trustedCertificates(Iterable)}.
     */
    SELF trustedCertificates(X509Certificate... trustedCertificates);

    /**
     * Sets the trusted certificates to use for peer verification and clears any previously configured
     * {@link #trustManagerFactory(TrustManagerFactory) trust manager factory}.
     * An empty list clears both settings.
     */
    SELF trustedCertificates(Iterable<X509Certificate> trustedCertificates);

    /**
     * Sets the TLS peer verifier factories that will be used to verify the peer.
     * Note that {@link TlsPeerVerifierFactory#create(TlsPeerVerifier)} will be applied in the
     * reverse order.
     * @see TlsPeerVerifierFactory
     */
    SELF verifierFactories(TlsPeerVerifierFactory... verifierFactories);

    /**
     * Sets the TLS peer verifier factories that will be used to verify the peer.
     * Note that {@link TlsPeerVerifierFactory#create(TlsPeerVerifier)} will be applied in the
     * reverse order.
     * @see TlsPeerVerifierFactory
     */
    SELF verifierFactories(Iterable<TlsPeerVerifierFactory> verifierFactories);

    /**
     * Sets the TLS engine type to use.
     */
    SELF engineType(TlsEngineType engineType);

    /**
     * Sets whether to allow unsafe ciphers.
     * @deprecated will be removed
     */
    @Deprecated
    SELF allowsUnsafeCiphers(boolean allowsUnsafeCiphers);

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
    SELF tlsCustomizer(Consumer<? super SslContextBuilder> tlsCustomizer);

    /**
     * Returns a newly created TLS specification with the properties set so far.
     */
    T build();
}
