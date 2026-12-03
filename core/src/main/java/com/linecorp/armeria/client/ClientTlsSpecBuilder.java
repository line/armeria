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

package com.linecorp.armeria.client;

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.Objects.requireNonNull;

import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.Set;
import java.util.function.Consumer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;

import com.google.common.collect.ImmutableSet;

import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.TlsKeyPair;
import com.linecorp.armeria.common.TlsPeerVerifierFactory;
import com.linecorp.armeria.common.TlsSpecBuilder;
import com.linecorp.armeria.common.TlsVersion;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.util.TlsEngineType;
import com.linecorp.armeria.internal.common.util.SslContextUtil;

import io.netty.handler.ssl.SslContextBuilder;

/**
 * Builds a {@link ClientTlsSpec}.
 */
@UnstableApi
public final class ClientTlsSpecBuilder extends ClientTlsConfigBuilder
        implements TlsSpecBuilder<ClientTlsSpecBuilder, ClientTlsSpec> {

    @Nullable
    private TlsKeyPair tlsKeyPair;
    @Nullable
    private KeyManagerFactory keyManagerFactory;

    ClientTlsSpecBuilder() {}

    ClientTlsSpecBuilder(ClientTlsConfig config) {
        super(config);
    }

    ClientTlsSpecBuilder(ClientTlsSpec spec) {
        super(spec);
        tlsKeyPair = spec.tlsKeyPair();
        keyManagerFactory = spec.keyManagerFactory();
    }

    @Override
    public ClientTlsSpecBuilder endpointIdentificationAlgorithm(String algorithm) {
        super.endpointIdentificationAlgorithm(algorithm);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder tlsVersion(TlsVersion... tlsVersions) {
        super.tlsVersion(tlsVersions);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder tlsVersion(Iterable<TlsVersion> tlsVersions) {
        super.tlsVersion(tlsVersions);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder ciphers(String... ciphers) {
        super.ciphers(ciphers);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder ciphers(Iterable<String> ciphers) {
        super.ciphers(ciphers);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder trustManagerFactory(TrustManagerFactory trustManagerFactory) {
        super.trustManagerFactory(trustManagerFactory);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder trustedCertificates(X509Certificate... trustedCertificates) {
        super.trustedCertificates(trustedCertificates);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder trustedCertificates(Iterable<X509Certificate> trustedCertificates) {
        super.trustedCertificates(trustedCertificates);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder verifierFactories(TlsPeerVerifierFactory... verifierFactories) {
        super.verifierFactories(verifierFactories);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder verifierFactories(Iterable<TlsPeerVerifierFactory> verifierFactories) {
        super.verifierFactories(verifierFactories);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder engineType(TlsEngineType engineType) {
        super.engineType(engineType);
        return this;
    }

    @Deprecated
    @Override
    public ClientTlsSpecBuilder allowUnsafeCiphers(boolean allowUnsafeCiphers) {
        super.allowUnsafeCiphers(allowUnsafeCiphers);
        return this;
    }

    @Deprecated
    @Override
    public ClientTlsSpecBuilder allowsUnsafeCiphers(boolean allowsUnsafeCiphers) {
        super.allowsUnsafeCiphers(allowsUnsafeCiphers);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder meterIdPrefix(MeterIdPrefix meterIdPrefix) {
        super.meterIdPrefix(meterIdPrefix);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder tlsNoVerify() {
        super.tlsNoVerify();
        return this;
    }

    @Override
    public ClientTlsSpecBuilder tlsNoVerifyHosts(String... insecureHosts) {
        super.tlsNoVerifyHosts(insecureHosts);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder tlsNoVerifyHosts(Iterable<String> insecureHosts) {
        super.tlsNoVerifyHosts(insecureHosts);
        return this;
    }

    @Override
    public ClientTlsSpecBuilder tlsKeyPair(TlsKeyPair tlsKeyPair) {
        this.tlsKeyPair = requireNonNull(tlsKeyPair, "tlsKeyPair");
        return this;
    }

    @Override
    public ClientTlsSpecBuilder keyManagerFactory(KeyManagerFactory keyManagerFactory) {
        this.keyManagerFactory = requireNonNull(keyManagerFactory, "keyManagerFactory");
        return this;
    }

    /**
     * Sets the ALPN protocol names based on the specified {@link SessionProtocol}.
     * If the protocol is an explicit HTTP/1 variant, only {@code "http/1.1"} is used.
     * Otherwise, both {@code "h2"} and {@code "http/1.1"} are used.
     */
    public ClientTlsSpecBuilder alpnProtocols(SessionProtocol sessionProtocol) {
        requireNonNull(sessionProtocol, "sessionProtocol");
        checkArgument(SessionProtocol.httpAndHttpsValues().contains(sessionProtocol),
                      "sessionProtocol: %s (expected: one of %s)",
                      sessionProtocol, SessionProtocol.httpAndHttpsValues());
        if (sessionProtocol.isExplicitHttp1()) {
            setAlpnProtocols(SslContextUtil.DEFAULT_HTTP1_ALPN_PROTOCOLS);
        } else {
            setAlpnProtocols(SslContextUtil.DEFAULT_ALPN_PROTOCOLS);
        }
        return this;
    }

    /**
     * Sets the ALPN protocol names for TLS negotiation. If unspecified, the ALPN protocols
     * are automatically derived from the {@link SessionProtocol} at connection time.
     *
     * <p>The client factory uses {@code "http/1.1"} for explicit HTTP/1 connections when it derives
     * the TLS spec from its static settings or a {@link ClientTlsConfig}.
     */
    public ClientTlsSpecBuilder alpnProtocols(Collection<String> alpnProtocols) {
        requireNonNull(alpnProtocols, "alpnProtocols");
        checkArgument(!alpnProtocols.isEmpty(), "alpnProtocols must not be empty");
        setAlpnProtocols(ImmutableSet.copyOf(alpnProtocols));
        return this;
    }

    @Override
    public ClientTlsSpecBuilder tlsCustomizer(Consumer<? super SslContextBuilder> tlsCustomizer) {
        super.tlsCustomizer(tlsCustomizer);
        return this;
    }

    /**
     * Returns a newly created {@link ClientTlsSpec} with the properties set so far.
     */
    @Override
    public ClientTlsSpec build() {
        checkArgument(tlsKeyPair == null || keyManagerFactory == null,
                      "'tlsKeyPair' and 'keyManagerFactory' cannot both be set");
        final Set<String> insecureHosts = insecureHosts();
        return new ClientTlsSpec(allowsUnsafeCiphers(), meterIdPrefix(), tlsCustomizer(),
                                 tlsVersions(), alpnProtocols(), ciphers(),
                                 trustedCertificates(), buildVerifierFactories(insecureHosts), engineType(),
                                 trustManagerFactory(), tlsNoVerifySet(), insecureHosts,
                                 endpointIdentificationAlgorithm(), tlsKeyPair, keyManagerFactory);
    }
}
