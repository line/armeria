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

import static java.util.Objects.requireNonNull;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;

import com.google.common.base.MoreObjects;
import com.google.common.base.Objects;

import com.linecorp.armeria.common.TlsKeyPair;
import com.linecorp.armeria.common.TlsPeerVerifierFactory;
import com.linecorp.armeria.common.TlsSpec;
import com.linecorp.armeria.common.TlsVersion;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.common.util.TlsEngineType;

import io.netty.handler.ssl.SslContextBuilder;

/**
 * Specifies TLS configuration for client connections.
 *
 * <p>Use {@link ClientFactoryBuilder#tls(ClientTlsSpec)} to configure a client factory's default TLS settings.
 * This example restricts the factory to TLS 1.3.
 * <pre>{@code
 * ClientTlsSpec tlsSpec = ClientTlsSpec.builder()
 *                                      .tlsVersion(TlsVersion.TLS_1_3)
 *                                      .build();
 * ClientFactory factory = ClientFactory.builder()
 *                                      .tls(tlsSpec)
 *                                      .build();
 * }</pre>
 *
 * <p>For mutual TLS with a private server CA, provide the client key pair and the server CA certificate.
 * <pre>{@code
 * TlsKeyPair clientKeyPair = TlsKeyPair.of(new File("client.key"), new File("client.crt"));
 * ClientTlsSpec mtlsSpec = ClientTlsSpec.builder()
 *                                       .tlsKeyPair(clientKeyPair)
 *                                       .trustedCertificates(serverCaCertificate)
 *                                       .build();
 * }</pre>
 */
@UnstableApi
public final class ClientTlsSpec extends ClientTlsConfig implements TlsSpec {

    private static final ClientTlsSpec EMPTY = builder().build();

    /**
     * Returns a {@link ClientTlsSpec} with no explicitly configured settings.
     */
    public static ClientTlsSpec of() {
        return EMPTY;
    }

    /**
     * Returns a new {@link ClientTlsSpecBuilder}.
     */
    public static ClientTlsSpecBuilder builder() {
        return new ClientTlsSpecBuilder();
    }

    /**
     * Creates a builder initialized with the specified TLS policy.
     */
    public static ClientTlsSpecBuilder builder(ClientTlsConfig tlsConfig) {
        return new ClientTlsSpecBuilder(requireNonNull(tlsConfig, "tlsConfig"));
    }

    /**
     * Creates a builder initialized with the properties and local identity of the specified spec.
     */
    public static ClientTlsSpecBuilder builder(ClientTlsSpec tlsSpec) {
        return new ClientTlsSpecBuilder(requireNonNull(tlsSpec, "tlsSpec"));
    }

    @Nullable
    private final TlsKeyPair tlsKeyPair;
    @Nullable
    private final KeyManagerFactory keyManagerFactory;

    ClientTlsSpec(boolean allowsUnsafeCiphers, @Nullable MeterIdPrefix meterIdPrefix,
                  @Nullable Consumer<SslContextBuilder> tlsCustomizer,
                  @Nullable Set<TlsVersion> tlsVersions, @Nullable Set<String> alpnProtocols,
                  @Nullable Set<String> ciphers, @Nullable List<X509Certificate> trustedCertificates,
                  @Nullable List<TlsPeerVerifierFactory> verifierFactories, @Nullable TlsEngineType engineType,
                  @Nullable TrustManagerFactory trustManagerFactory, boolean tlsNoVerifySet,
                  @Nullable Set<String> insecureHosts, @Nullable String endpointIdentificationAlgorithm,
                  @Nullable TlsKeyPair tlsKeyPair, @Nullable KeyManagerFactory keyManagerFactory) {
        super(allowsUnsafeCiphers, meterIdPrefix, tlsCustomizer,
              tlsVersions, alpnProtocols, ciphers, trustedCertificates, verifierFactories,
              engineType, trustManagerFactory, tlsNoVerifySet, insecureHosts, endpointIdentificationAlgorithm);
        this.tlsKeyPair = tlsKeyPair;
        this.keyManagerFactory = keyManagerFactory;
    }

    @Override
    public @Nullable TlsKeyPair tlsKeyPair() {
        return tlsKeyPair;
    }

    @Override
    public @Nullable KeyManagerFactory keyManagerFactory() {
        return keyManagerFactory;
    }

    /**
     * Returns a new {@link ClientTlsSpecBuilder} initialized with the properties of this
     * {@link ClientTlsSpec}.
     */
    public ClientTlsSpecBuilder toBuilder() {
        return builder(this);
    }

    @Override
    public boolean isServer() {
        return false;
    }

    @Override
    public void configureSslContext(SslContextBuilder builder) {
        TlsSpec.super.configureSslContext(builder);
        if (tlsKeyPair != null) {
            builder.keyManager(tlsKeyPair.privateKey(), tlsKeyPair.certificateChain());
        } else if (keyManagerFactory != null) {
            builder.keyManager(keyManagerFactory);
        }
        final String algorithm = endpointIdentificationAlgorithm();
        if (algorithm != null) {
            builder.endpointIdentificationAlgorithm(algorithm);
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
        if (!super.equals(o)) {
            return false;
        }
        final ClientTlsSpec that = (ClientTlsSpec) o;
        return Objects.equal(tlsKeyPair, that.tlsKeyPair) &&
               Objects.equal(keyManagerFactory, that.keyManagerFactory);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(super.hashCode(), tlsKeyPair, keyManagerFactory);
    }

    @Override
    public String toString() {
        return MoreObjects.toStringHelper(this)
                          .add("tlsVersions", tlsVersions())
                          .add("alpnProtocols", alpnProtocols())
                          .add("ciphers", ciphers())
                          .add("tlsKeyPair", tlsKeyPair())
                          .add("trustedCertificates", trustedCertificates())
                          .add("verifierFactories", verifierFactories())
                          .add("engineType", engineType())
                          .add("tlsCustomizer", tlsCustomizer())
                          .add("keyManagerFactory", keyManagerFactory())
                          .add("trustManagerFactory", trustManagerFactory())
                          .add("endpointIdentificationAlgorithm", endpointIdentificationAlgorithm())
                          .add("allowsUnsafeCiphers", allowsUnsafeCiphers())
                          .add("meterIdPrefix", meterIdPrefix())
                          .toString();
    }
}
