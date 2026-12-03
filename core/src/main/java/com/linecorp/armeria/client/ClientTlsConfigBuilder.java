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

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static java.util.Objects.requireNonNull;

import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;

import com.linecorp.armeria.common.AbstractTlsConfigBuilder;
import com.linecorp.armeria.common.TlsPeerVerifierFactory;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;

import io.netty.handler.ssl.util.InsecureTrustManagerFactory;

/**
 * A builder class for creating a {@link ClientTlsConfig}.
 */
@UnstableApi
public class ClientTlsConfigBuilder extends AbstractTlsConfigBuilder<ClientTlsConfigBuilder> {

    private boolean tlsNoVerifySet;
    @Nullable
    private ImmutableSet.Builder<String> insecureHosts;

    @Nullable
    private String endpointIdentificationAlgorithm;

    ClientTlsConfigBuilder() {}

    ClientTlsConfigBuilder(ClientTlsConfig config) {
        super(config);
        tlsNoVerifySet = config.tlsNoVerifySet();
        final Set<String> insecureHosts = config.insecureHosts();
        if (insecureHosts != null) {
            this.insecureHosts = ImmutableSet.<String>builder().addAll(insecureHosts);
        }
        endpointIdentificationAlgorithm = config.endpointIdentificationAlgorithm();
    }

    /**
     * Disables the verification of server's TLS certificate chain. If you want to disable verification for
     * only specific hosts, use {@link #tlsNoVerifyHosts(String...)}.
     * A trust manager set by the TLS customizer takes precedence over this setting.
     *
     * <p><strong>Note:</strong> You should never use this in production but only for a testing purpose.
     *
     * @see InsecureTrustManagerFactory
     * @see #tlsCustomizer(Consumer)
     */
    public ClientTlsConfigBuilder tlsNoVerify() {
        checkState(insecureHosts == null, "tlsNoVerify() and tlsNoVerifyHosts() are mutually exclusive.");
        tlsNoVerifySet = true;
        return this;
    }

    /**
     * Disables the verification of server's TLS certificate chain for specific hosts. If you want to disable
     * all verification, use {@link #tlsNoVerify()}.
     * A trust manager set by the TLS customizer takes precedence when both trusted certificates
     * and the trust manager factory are unspecified.
     *
     * <p><strong>Note:</strong> You should never use this in production but only for a testing purpose.
     *
     * @throws IllegalArgumentException if no hosts are specified
     * @see #tlsCustomizer(Consumer)
     */
    public ClientTlsConfigBuilder tlsNoVerifyHosts(String... insecureHosts) {
        requireNonNull(insecureHosts, "insecureHosts");
        return tlsNoVerifyHosts(ImmutableList.copyOf(insecureHosts));
    }

    /**
     * Disables the verification of server's TLS certificate chain for specific hosts. If you want to disable
     * all verification, use {@link #tlsNoVerify()}.
     * A trust manager set by the TLS customizer takes precedence when both trusted certificates
     * and the trust manager factory are unspecified.
     *
     * <p><strong>Note:</strong> You should never use this in production but only for a testing purpose.
     *
     * @throws IllegalArgumentException if no hosts are specified
     * @see #tlsCustomizer(Consumer)
     */
    public ClientTlsConfigBuilder tlsNoVerifyHosts(Iterable<String> insecureHosts) {
        requireNonNull(insecureHosts, "insecureHosts");
        checkState(!tlsNoVerifySet, "tlsNoVerify() and tlsNoVerifyHosts() are mutually exclusive.");
        final Iterator<String> iterator = insecureHosts.iterator();
        final Iterable<String> hosts = () -> iterator;
        checkArgument(!Iterables.isEmpty(hosts), "At least one insecure host must be specified.");
        if (this.insecureHosts == null) {
            this.insecureHosts = ImmutableSet.<String>builder().addAll(iterator);
        } else {
            this.insecureHosts.addAll(iterator);
        }
        return this;
    }

    /**
     * Sets the endpoint identification algorithm for JSSE hostname verification.
     * Use {@code "HTTPS"} for standard hostname verification, or {@code ""} to disable it.
     */
    public ClientTlsConfigBuilder endpointIdentificationAlgorithm(String algorithm) {
        endpointIdentificationAlgorithm = requireNonNull(algorithm, "algorithm");
        return this;
    }

    @Nullable
    final String endpointIdentificationAlgorithm() {
        return endpointIdentificationAlgorithm;
    }

    /**
     * Sets the peer verifier factories. This replaces any policy configured with
     * {@link #tlsNoVerify()} or {@link #tlsNoVerifyHosts(Iterable)}.
     */
    @Override
    public ClientTlsConfigBuilder verifierFactories(Iterable<TlsPeerVerifierFactory> verifierFactories) {
        super.verifierFactories(verifierFactories);
        tlsNoVerifySet = false;
        insecureHosts = null;
        return this;
    }

    final boolean tlsNoVerifySet() {
        return tlsNoVerifySet;
    }

    final @Nullable Set<String> insecureHosts() {
        return insecureHosts != null ? insecureHosts.build() : null;
    }

    final @Nullable List<TlsPeerVerifierFactory> buildVerifierFactories(@Nullable Set<String> insecureHosts) {
        if (tlsNoVerifySet) {
            return ImmutableList.of(TlsPeerVerifierFactory.noVerify());
        }
        if (insecureHosts != null) {
            return ImmutableList.of(TlsPeerVerifierFactory.insecureHosts(insecureHosts));
        }
        return verifierFactories();
    }

    /**
     * Returns a newly created {@link ClientTlsConfig} based on the properties of this builder.
     */
    public ClientTlsConfig build() {
        final Set<String> insecureHosts = insecureHosts();
        return new ClientTlsConfig(allowsUnsafeCiphers(), meterIdPrefix(), tlsCustomizer(),
                                   tlsVersions(), alpnProtocols(), ciphers(),
                                   trustedCertificates(), buildVerifierFactories(insecureHosts), engineType(),
                                   trustManagerFactory(), tlsNoVerifySet, insecureHosts,
                                   endpointIdentificationAlgorithm);
    }
}
