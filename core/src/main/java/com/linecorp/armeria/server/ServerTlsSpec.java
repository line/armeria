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

package com.linecorp.armeria.server;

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

import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContextBuilder;

/**
 * Specifies TLS configuration for server connections.
 *
 * <p>Use {@link ServerBuilder#tls(ServerTlsSpec)} for static TLS or return a spec from a
 * {@link ServerTlsProvider} to select TLS settings per connection.
 * When both are configured, a provider can complete its future with {@code null} to use the static spec.
 *
 * <p>For server authentication, configure the server's key pair.
 * <pre>{@code
 * TlsKeyPair serverKeyPair = TlsKeyPair.of(new File("server.key"), new File("server.crt"));
 * ServerTlsSpec tlsSpec = ServerTlsSpec.builder()
 *                                      .tlsKeyPair(serverKeyPair)
 *                                      .build();
 * }</pre>
 *
 * <p>For mutual TLS, require a client certificate and configure the CA that verifies it.
 * A {@link TlsPeerVerifierFactory} can add application-specific checks.
 * The example also chooses the TLS engine, protocol versions, cipher suites, and session cache size.
 * <pre>{@code
 * ServerTlsSpec mtlsSpec = ServerTlsSpec.builder()
 *                                       .tlsKeyPair(serverKeyPair)
 *                                       .clientAuth(ClientAuth.REQUIRE)
 *                                       .trustedCertificates(clientCaCertificate)
 *                                       .verifierFactories(clientIdentityVerifierFactory)
 *                                       .engineType(TlsEngineType.JDK)
 *                                       .tlsVersion(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
 *                                       .ciphers("TLS_AES_128_GCM_SHA256",
 *                                                "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
 *                                                "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256")
 *                                       .tlsCustomizer(builder -> builder.sessionCacheSize(256))
 *                                       .build();
 * }</pre>
 *
 * <p>A customizer supplied through {@link ServerTlsSpecBuilder#tlsCustomizer(Consumer)} runs before
 * the explicit settings in the spec.
 *
 * <p>When using manager factories, supply the server's key manager factory and the trust manager factory
 * for client certificates.
 * <pre>{@code
 * ServerTlsSpec managedSpec = ServerTlsSpec.builder()
 *                                          .keyManagerFactory(serverKeyManagerFactory)
 *                                          .clientAuth(ClientAuth.REQUIRE)
 *                                          .trustManagerFactory(clientTrustManagerFactory)
 *                                          .build();
 * }</pre>
 *
 * <p>Choose either a key pair or a key manager factory for the server identity.
 * For client trust, choose either trusted certificates or a trust manager factory.
 *
 * <p>Use {@link #toBuilder()} to derive another spec. {@link #validate()} checks the declared
 * HTTP/2 cipher suites when only TLS 1.2 is configured.
 * {@link #toSslContext()} creates a Netty SSL context from the spec.
 */
@UnstableApi
public final class ServerTlsSpec extends ServerTlsConfig implements TlsSpec {

    /**
     * Returns a new {@link ServerTlsSpecBuilder}.
     */
    @UnstableApi
    public static ServerTlsSpecBuilder builder() {
        return new ServerTlsSpecBuilder();
    }

    /**
     * Creates a builder initialized with the specified TLS policy. Supply the local TLS identity
     * using {@link ServerTlsSpecBuilder#tlsKeyPair(TlsKeyPair)} or
     * {@link ServerTlsSpecBuilder#keyManagerFactory(KeyManagerFactory)}.
     */
    public static ServerTlsSpecBuilder builder(ServerTlsConfig tlsConfig) {
        return new ServerTlsSpecBuilder(requireNonNull(tlsConfig, "tlsConfig"));
    }

    @Nullable
    private final TlsKeyPair tlsKeyPair;
    @Nullable
    private final KeyManagerFactory keyManagerFactory;
    private final boolean generatedKeyPair;
    private final String hostnamePattern;

    ServerTlsSpec(boolean allowsUnsafeCiphers, @Nullable MeterIdPrefix meterIdPrefix,
                  @Nullable Consumer<SslContextBuilder> tlsCustomizer,
                  @Nullable Set<TlsVersion> tlsVersions, @Nullable Set<String> alpnProtocols,
                  @Nullable Set<String> ciphers, @Nullable List<X509Certificate> trustedCertificates,
                  @Nullable List<TlsPeerVerifierFactory> verifierFactories, @Nullable TlsEngineType engineType,
                  @Nullable TrustManagerFactory trustManagerFactory, @Nullable ClientAuth clientAuth,
                  @Nullable TlsKeyPair tlsKeyPair, @Nullable KeyManagerFactory keyManagerFactory,
                  boolean generatedKeyPair, String hostnamePattern) {
        super(allowsUnsafeCiphers, meterIdPrefix, tlsCustomizer,
              tlsVersions, alpnProtocols, ciphers, trustedCertificates, verifierFactories,
              engineType, trustManagerFactory, clientAuth);
        this.tlsKeyPair = tlsKeyPair;
        this.keyManagerFactory = keyManagerFactory;
        this.generatedKeyPair = generatedKeyPair;
        this.hostnamePattern = hostnamePattern;
    }

    @Override
    public @Nullable TlsKeyPair tlsKeyPair() {
        return tlsKeyPair;
    }

    @Override
    public @Nullable KeyManagerFactory keyManagerFactory() {
        return keyManagerFactory;
    }

    boolean hasGeneratedKeyPair() {
        return generatedKeyPair;
    }

    @Override
    public boolean isServer() {
        return true;
    }

    @Override
    public void configureSslContext(SslContextBuilder builder) {
        TlsSpec.super.configureSslContext(builder);
        // The generated key pair is a fallback for legacy tlsSelfSigned() settings.
        if (tlsKeyPair != null && !generatedKeyPair) {
            builder.keyManager(tlsKeyPair.privateKey(), tlsKeyPair.certificateChain());
        } else if (keyManagerFactory != null) {
            builder.keyManager(keyManagerFactory);
        }
        final ClientAuth clientAuth = clientAuth();
        if (clientAuth != null) {
            builder.clientAuth(clientAuth);
        }
    }

    /**
     * Returns the hostname pattern for this TLS configuration.
     * @deprecated will be removed
     */
    @Deprecated
    public String hostnamePattern() {
        return hostnamePattern;
    }

    /**
     * Returns a new {@link ServerTlsSpecBuilder} initialized with the properties of this
     * {@link ServerTlsSpec}.
     */
    public ServerTlsSpecBuilder toBuilder() {
        return new ServerTlsSpecBuilder(this);
    }

    @Override
    public boolean equals(@Nullable Object o) {
        if (!super.equals(o)) {
            return false;
        }
        if (!(o instanceof ServerTlsSpec)) {
            return false;
        }
        final ServerTlsSpec that = (ServerTlsSpec) o;
        return Objects.equal(tlsKeyPair, that.tlsKeyPair) &&
               Objects.equal(keyManagerFactory, that.keyManagerFactory) &&
               generatedKeyPair == that.generatedKeyPair &&
               hostnamePattern.equals(that.hostnamePattern);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(super.hashCode(), tlsKeyPair, keyManagerFactory, generatedKeyPair,
                                hostnamePattern);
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
                          .add("clientAuth", clientAuth())
                          .add("hostnamePattern", hostnamePattern)
                          .add("allowsUnsafeCiphers", allowsUnsafeCiphers())
                          .add("meterIdPrefix", meterIdPrefix())
                          .toString();
    }
}
