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

package com.linecorp.armeria.server;

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.Objects.requireNonNull;

import java.security.cert.X509Certificate;
import java.util.function.Consumer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;

import com.linecorp.armeria.common.TlsKeyPair;
import com.linecorp.armeria.common.TlsPeerVerifierFactory;
import com.linecorp.armeria.common.TlsSpecBuilder;
import com.linecorp.armeria.common.TlsVersion;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.util.TlsEngineType;

import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContextBuilder;

/**
 * A builder for {@link ServerTlsSpec}.
 */
@UnstableApi
public final class ServerTlsSpecBuilder extends ServerTlsConfigBuilder
        implements TlsSpecBuilder<ServerTlsSpecBuilder, ServerTlsSpec> {

    @Nullable
    private TlsKeyPair tlsKeyPair;
    @Nullable
    private KeyManagerFactory keyManagerFactory;
    private boolean generatedKeyPair;
    private String hostnamePattern = "UNKNOWN";

    /**
     * Creates a new {@link ServerTlsSpecBuilder}.
     */
    public ServerTlsSpecBuilder() {}

    ServerTlsSpecBuilder(ServerTlsConfig config) {
        super(config);
    }

    ServerTlsSpecBuilder(ServerTlsSpec spec) {
        super(spec);
        tlsKeyPair = spec.tlsKeyPair();
        keyManagerFactory = spec.keyManagerFactory();
        generatedKeyPair = spec.hasGeneratedKeyPair();
        hostnamePattern = spec.hostnamePattern();
    }

    @Override
    public ServerTlsSpecBuilder clientAuth(ClientAuth clientAuth) {
        super.clientAuth(clientAuth);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder tlsVersion(TlsVersion... tlsVersions) {
        super.tlsVersion(tlsVersions);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder tlsVersion(Iterable<TlsVersion> tlsVersions) {
        super.tlsVersion(tlsVersions);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder ciphers(String... ciphers) {
        super.ciphers(ciphers);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder ciphers(Iterable<String> ciphers) {
        super.ciphers(ciphers);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder trustManagerFactory(TrustManagerFactory trustManagerFactory) {
        super.trustManagerFactory(trustManagerFactory);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder trustedCertificates(X509Certificate... trustedCertificates) {
        super.trustedCertificates(trustedCertificates);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder trustedCertificates(Iterable<X509Certificate> trustedCertificates) {
        super.trustedCertificates(trustedCertificates);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder verifierFactories(TlsPeerVerifierFactory... verifierFactories) {
        super.verifierFactories(verifierFactories);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder verifierFactories(Iterable<TlsPeerVerifierFactory> verifierFactories) {
        super.verifierFactories(verifierFactories);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder engineType(TlsEngineType engineType) {
        super.engineType(engineType);
        return this;
    }

    @Deprecated
    @Override
    public ServerTlsSpecBuilder allowUnsafeCiphers(boolean allowUnsafeCiphers) {
        super.allowUnsafeCiphers(allowUnsafeCiphers);
        return this;
    }

    @Deprecated
    @Override
    public ServerTlsSpecBuilder allowsUnsafeCiphers(boolean allowsUnsafeCiphers) {
        super.allowsUnsafeCiphers(allowsUnsafeCiphers);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder meterIdPrefix(MeterIdPrefix meterIdPrefix) {
        super.meterIdPrefix(meterIdPrefix);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder tlsEngineType(TlsEngineType tlsEngineType) {
        super.tlsEngineType(tlsEngineType);
        return this;
    }

    @Override
    public ServerTlsSpecBuilder tlsKeyPair(TlsKeyPair tlsKeyPair) {
        return tlsKeyPair(tlsKeyPair, false);
    }

    ServerTlsSpecBuilder tlsKeyPair(TlsKeyPair tlsKeyPair, boolean generatedKeyPair) {
        this.tlsKeyPair = requireNonNull(tlsKeyPair, "tlsKeyPair");
        this.generatedKeyPair = generatedKeyPair;
        return this;
    }

    @Override
    public ServerTlsSpecBuilder keyManagerFactory(KeyManagerFactory keyManagerFactory) {
        this.keyManagerFactory = requireNonNull(keyManagerFactory, "keyManagerFactory");
        return this;
    }

    ServerTlsSpecBuilder hostnamePattern(String hostnamePattern) {
        this.hostnamePattern = requireNonNull(hostnamePattern, "hostnamePattern");
        return this;
    }

    @Override
    public ServerTlsSpecBuilder tlsCustomizer(Consumer<? super SslContextBuilder> tlsCustomizer) {
        super.tlsCustomizer(tlsCustomizer);
        return this;
    }

    @Override
    public ServerTlsSpec build() {
        checkArgument(tlsKeyPair != null ^ keyManagerFactory != null,
                      "Exactly one of 'tlsKeyPair' or 'keyManagerFactory' must be set, but not both");
        return new ServerTlsSpec(allowsUnsafeCiphers(), meterIdPrefix(), tlsCustomizer(),
                                 tlsVersions(), alpnProtocols(), ciphers(),
                                 trustedCertificates(), verifierFactories(), engineType(),
                                 trustManagerFactory(), clientAuth(), tlsKeyPair, keyManagerFactory,
                                 generatedKeyPair, hostnamePattern);
    }
}
