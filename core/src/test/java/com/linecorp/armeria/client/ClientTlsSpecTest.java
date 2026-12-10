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
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;

import com.linecorp.armeria.common.TlsKeyPair;
import com.linecorp.armeria.common.TlsPeerVerifierFactory;
import com.linecorp.armeria.common.TlsVersion;
import com.linecorp.armeria.common.util.TlsEngineType;
import com.linecorp.armeria.testing.junit5.server.SelfSignedCertificateExtension;

import io.netty.handler.ssl.SslContextBuilder;

class ClientTlsSpecTest {

    @RegisterExtension
    static final SelfSignedCertificateExtension clientCert = new SelfSignedCertificateExtension();

    @Test
    void insecureHostsAreNullableAndSurviveCopies() {
        assertThat(ClientTlsConfig.builder().build().insecureHosts()).isNull();
        assertThat(ClientTlsSpec.of().toBuilder().build().insecureHosts()).isNull();

        final ClientTlsConfig config = ClientTlsConfig.builder()
                                                      .tlsNoVerifyHosts(Stream.of("example.com")::iterator)
                                                      .build();
        final ClientTlsSpec spec = ClientTlsSpec.builder(config).build();
        assertThat(spec.toBuilder().build().insecureHosts()).containsExactly("example.com");
    }

    @Test
    void tlsNoVerifyHostsRejectsEmptyInput() {
        assertThatThrownBy(() -> ClientTlsConfig.builder().tlsNoVerifyHosts())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("At least one insecure host must be specified.");
        assertThatThrownBy(() -> ClientTlsSpec.builder().tlsNoVerifyHosts(Collections.emptyList()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("At least one insecure host must be specified.");
    }

    @Test
    void specBuilderCopiesClientTlsPolicy() {
        final ClientTlsConfig config = ClientTlsConfig.builder()
                                                      .tlsNoVerify()
                                                      .tlsVersion(TlsVersion.TLS_1_2)
                                                      .build();
        final ClientTlsSpec spec = ClientTlsSpec.builder(config)
                                                .endpointIdentificationAlgorithm("")
                                                .tlsKeyPair(clientCert.tlsKeyPair())
                                                .build();

        final ClientTlsConfig specConfig = spec;
        assertThat(specConfig.tlsNoVerifySet()).isTrue();
        assertThat(specConfig.tlsVersions()).containsExactly(TlsVersion.TLS_1_2);
        assertThat(spec.verifierFactories()).containsExactly(TlsPeerVerifierFactory.noVerify());
        assertThat(spec.toBuilder().build()).isEqualTo(spec);

        final ClientTlsSpec policyCopy = ClientTlsSpec.builder(specConfig).build();
        assertThat(policyCopy.tlsVersions()).isEqualTo(spec.tlsVersions());
        assertThat(policyCopy.verifierFactories()).isEqualTo(spec.verifierFactories());
        assertThat(policyCopy.tlsKeyPair()).isNull();
    }

    @Test
    void configureSslContextRejectsNullBuilder() {
        assertThatThrownBy(() -> ClientTlsSpec.of().configureSslContext(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("builder");
    }

    @Test
    void tlsCustomizerIsNullable() {
        assertThat(ClientTlsConfig.builder().build().tlsCustomizer()).isNull();
        assertThat(ClientTlsSpec.of().toBuilder().build().tlsCustomizer()).isNull();
    }

    @Test
    void tlsCustomizersRunInRegistrationOrder() {
        final List<String> calls = new ArrayList<>();
        final ClientTlsConfig config = ClientTlsConfig.builder()
                                                      .tlsCustomizer(unused -> calls.add("config"))
                                                      .build();
        final ClientTlsSpec spec = ClientTlsSpec.builder(config)
                                                .tlsCustomizer(unused -> calls.add("first"))
                                                .tlsCustomizer(unused -> calls.add("second"))
                                                .build();

        requireNonNull(spec.tlsCustomizer()).accept(SslContextBuilder.forClient());

        assertThat(calls).containsExactly("config", "first", "second");
    }

    @Test
    void endpointIdentificationAlgorithmPreservesUnsetAndEmptyValues() {
        assertThat(ClientTlsSpec.of().endpointIdentificationAlgorithm()).isNull();
        assertThat(ClientTlsSpec.of().toBuilder().build().endpointIdentificationAlgorithm()).isNull();
        final ClientTlsSpec explicit = ClientTlsSpec.builder().endpointIdentificationAlgorithm("").build();
        assertThat(explicit.toBuilder().build().endpointIdentificationAlgorithm()).isEmpty();
    }

    @Test
    void trustSettingsReplaceEachOther() throws Exception {
        final TrustManagerFactory trustManagerFactory =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        final ClientTlsConfig config = ClientTlsConfig.builder()
                                                      .trustManagerFactory(trustManagerFactory)
                                                      .build();
        final X509Certificate certificate = clientCert.certificate();
        final ClientTlsSpec withCertificates = ClientTlsSpec.builder(config)
                                                           .trustedCertificates(certificate)
                                                           .build();
        assertThat(withCertificates.trustManagerFactory()).isNull();
        assertThat(withCertificates.trustedCertificates()).containsExactly(certificate);

        final ClientTlsSpec withFactory = withCertificates.toBuilder()
                                                          .trustManagerFactory(trustManagerFactory)
                                                          .build();
        assertThat(withFactory.trustManagerFactory()).isSameAs(trustManagerFactory);
        assertThat(withFactory.trustedCertificates()).isNull();

        final ClientTlsSpec withoutTrustSettings = withFactory.toBuilder()
                                                              .trustedCertificates(Collections.emptyList())
                                                              .build();
        assertThat(withoutTrustSettings.trustManagerFactory()).isNull();
        assertThat(withoutTrustSettings.trustedCertificates()).isNull();
    }

    @Test
    void tlsVersionValidation() {
        assertThatThrownBy(() -> ClientTlsSpec.builder().tlsVersion())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ClientTlsSpec.builder().tlsVersion(TlsVersion.TLS_1_2, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void tlsVersionsPreserveExplicitAndDefaultSettings() {
        final ClientTlsSpec implicit = ClientTlsSpec.of();
        assertThat(implicit.tlsVersions()).isNull();
        assertThat(implicit.toBuilder().build().tlsVersions()).isNull();
        final ClientTlsSpec explicit = implicit.toBuilder().tlsVersion(TlsVersion.TLS_1_2).build();
        assertThat(explicit.tlsVersions()).containsExactly(TlsVersion.TLS_1_2);
        assertThat(explicit).isNotEqualTo(implicit);
        assertThat(explicit.toBuilder().build()).isEqualTo(explicit);
    }

    @Test
    void ciphersValidation() throws Exception {
        assertThat(ClientTlsSpec.of().ciphers()).isNull();
        assertThat(ClientTlsSpec.of().toBuilder().build().ciphers()).isNull();

        assertThatThrownBy(() -> ClientTlsSpec.builder().ciphers().build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("At least one cipher must be specified.");
        assertThatThrownBy(() -> ClientTlsSpec.builder().ciphers((Iterable<String>) null)
                                              .build())
                .isInstanceOf(NullPointerException.class);

        final Set<String> customCiphers =
                ImmutableSet.of("TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256");
        assertThat(ClientTlsSpec.builder().ciphers(customCiphers.stream()::iterator).build().ciphers())
                .containsExactlyInAnyOrderElementsOf(customCiphers);
    }

    @Test
    void keyPairValidation() throws Exception {
        final TlsKeyPair keyPair = clientCert.tlsKeyPair();
        final KeyManagerFactory keyManagerFactory =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        assertThatThrownBy(() -> ClientTlsSpec.builder()
                                              .tlsKeyPair(keyPair)
                                              .keyManagerFactory(keyManagerFactory)
                                              .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'tlsKeyPair' and 'keyManagerFactory' cannot both be set");
    }

    @Test
    void tlsKeyPairProperty() {
        final TlsKeyPair keyPair = clientCert.tlsKeyPair();
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .tlsKeyPair(keyPair)
                                                .build();
        assertThat(spec.tlsKeyPair()).isEqualTo(keyPair);
        assertThat(spec.keyManagerFactory()).isNull();
        assertThat(ClientTlsSpec.builder(spec).build()).isEqualTo(spec);
    }

    @Test
    void keyManagerFactoryProperty() throws Exception {
        final KeyManagerFactory keyManagerFactory =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .keyManagerFactory(keyManagerFactory)
                                                .build();

        assertThat(spec.keyManagerFactory()).isEqualTo(keyManagerFactory);
        assertThat(spec.tlsKeyPair()).isNull();
        assertThat(ClientTlsSpec.builder(spec).build()).isEqualTo(spec);
        assertThat(ClientTlsSpec.builder((ClientTlsConfig) spec).build().keyManagerFactory()).isNull();
    }

    @Test
    void trustedCertificatesProperty() {
        final X509Certificate cert = clientCert.certificate();

        // Test with certificates
        ClientTlsSpec spec = ClientTlsSpec.builder()
                                          .trustedCertificates(cert)
                                          .build();
        assertThat(spec.trustedCertificates()).containsExactly(cert);

        // Test with iterable
        final List<X509Certificate> certs = ImmutableList.of(cert);
        spec = ClientTlsSpec.builder()
                            .trustedCertificates(certs)
                            .build();
        assertThat(spec.trustedCertificates()).containsExactlyElementsOf(certs);

        // Test validation - null certificates not allowed
        assertThatThrownBy(() -> ClientTlsSpec.builder()
                                              .trustedCertificates((List<X509Certificate>) null)
                                              .build())
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void verifierFactoriesProperty() {
        final TlsPeerVerifierFactory factory = TlsPeerVerifierFactory.noVerify();
        assertThat(ClientTlsSpec.of().verifierFactories()).isNull();

        // Test with factory
        ClientTlsSpec spec = ClientTlsSpec.builder()
                                          .verifierFactories(factory)
                                          .build();
        assertThat(spec.verifierFactories()).containsExactly(factory);

        // Test with iterable
        final List<TlsPeerVerifierFactory> factories = ImmutableList.of(factory);
        spec = ClientTlsSpec.builder()
                            .verifierFactories(factories)
                            .build();
        assertThat(spec.verifierFactories()).containsExactlyElementsOf(factories);
        assertThat(spec.toBuilder().verifierFactories(Collections.emptyList()).build().verifierFactories())
                .isNull();

        assertThatThrownBy(() -> ClientTlsSpec.builder()
                                              .verifierFactories((List<TlsPeerVerifierFactory>) null)
                                              .build())
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void engineTypeProperty() {
        assertThat(ClientTlsSpec.of().engineType()).isNull();
        assertThat(ClientTlsSpec.of().toBuilder().build().engineType()).isNull();

        final ClientTlsSpec spec = ClientTlsSpec.builder()
                                                .engineType(TlsEngineType.OPENSSL)
                                                .build();
        assertThat(spec.engineType()).isEqualTo(TlsEngineType.OPENSSL);
    }

    @Test
    void isServerProperty() {
        final ClientTlsSpec spec = ClientTlsSpec.builder().build();
        assertThat(spec.isServer()).isFalse();
    }

    @Test
    void toBuilderPreservesProperties() {
        final TlsKeyPair keyPair = clientCert.tlsKeyPair();
        final X509Certificate cert = clientCert.certificate();
        final TlsPeerVerifierFactory factory = TlsPeerVerifierFactory.noVerify();
        final Set<String> customCiphers = ImmutableSet.of("TLS_AES_256_GCM_SHA384");

        final ClientTlsSpec original = ClientTlsSpec.builder()
                                                    .tlsVersion(TlsVersion.TLS_1_2)
                                                    .tlsKeyPair(keyPair)
                                                    .trustedCertificates(cert)
                                                    .verifierFactories(factory)
                                                    .engineType(TlsEngineType.OPENSSL)
                                                    .ciphers(customCiphers)
                                                    .build();

        final ClientTlsSpec rebuilt = original.toBuilder().build();

        assertThat(rebuilt.tlsKeyPair()).isEqualTo(original.tlsKeyPair());
        assertThat(rebuilt.trustedCertificates()).isEqualTo(original.trustedCertificates());
        assertThat(rebuilt.verifierFactories()).isEqualTo(original.verifierFactories());
        assertThat(rebuilt.engineType()).isEqualTo(original.engineType());
        assertThat(rebuilt.ciphers()).isEqualTo(original.ciphers());
        assertThat(rebuilt.tlsVersions()).containsExactly(TlsVersion.TLS_1_2);
        assertThat(rebuilt.alpnProtocols()).isEqualTo(original.alpnProtocols());
    }

    @Test
    void emptyAlpnProtocolsThrows() {
        assertThatThrownBy(() -> ClientTlsSpec.builder()
                                              .alpnProtocols(Collections.emptyList()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("alpnProtocols must not be empty");
    }

    @Test
    void defaultAlpnProtocolsAreUnset() {
        final ClientTlsSpec spec = ClientTlsSpec.builder().build();
        assertThat(spec.alpnProtocols()).isNull();
    }
}
