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

package com.linecorp.armeria.common;

import static java.util.Objects.requireNonNull;

import com.linecorp.armeria.common.annotation.UnstableApi;

import io.netty.handler.ssl.SslProtocols;

/**
 * A TLS protocol version supported by Armeria.
 */
@UnstableApi
public enum TlsVersion {
    /**
     * TLS 1.2.
     */
    TLS_1_2(SslProtocols.TLS_v1_2),
    /**
     * TLS 1.3.
     */
    TLS_1_3(SslProtocols.TLS_v1_3);

    /**
     * Returns the version for the specified JSSE protocol name, such as {@code "TLSv1.3"}.
     *
     * @throws IllegalArgumentException if Armeria does not support the protocol
     */
    public static TlsVersion parse(String protocolName) {
        requireNonNull(protocolName, "protocolName");
        for (TlsVersion version : values()) {
            if (version.protocolName.equals(protocolName)) {
                return version;
            }
        }
        throw new IllegalArgumentException("Unsupported TLS protocol: " + protocolName);
    }

    private final String protocolName;

    TlsVersion(String protocolName) {
        this.protocolName = protocolName;
    }

    /**
     * Returns the protocol name used by JSSE, such as {@code "TLSv1.3"}.
     */
    public String protocolName() {
        return protocolName;
    }
}
