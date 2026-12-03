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

import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.metric.MeterIdPrefix;
import com.linecorp.armeria.internal.common.SslContextFactory;

import io.netty.handler.ssl.SslContext;

final class BootstrapSslContexts {

    private final ClientTlsSpec http1OnlyTlsSpec;
    private final ClientTlsSpec defaultTlsSpec;
    private final SslContextFactory sslContextFactory;
    private final SslContext http1OnlySslCtx;
    private final SslContext sslCtx;

    BootstrapSslContexts(ClientTlsSpec baseClientTlsSpec, ClientFactoryOptions options) {
        http1OnlyTlsSpec = baseClientTlsSpec.toBuilder()
                                            .alpnProtocols(SessionProtocol.H1)
                                            .build();
        if (baseClientTlsSpec.alpnProtocols() == null) {
            defaultTlsSpec = baseClientTlsSpec.toBuilder()
                                              .alpnProtocols(SessionProtocol.H2)
                                              .build();
        } else {
            defaultTlsSpec = baseClientTlsSpec;
        }

        @Nullable
        MeterIdPrefix meterIdPrefix = null;
        if (options.tlsConfig() != ClientTlsConfig.NOOP) {
            meterIdPrefix = options.tlsConfig().meterIdPrefix();
        }
        sslContextFactory = new SslContextFactory(meterIdPrefix, options.meterRegistry());

        final SslContext http1OnlySslCtx = sslContextFactory.getOrCreate(http1OnlyTlsSpec);
        // The constructor owns the HTTP/1 context until both acquisitions succeed.
        try {
            sslCtx = sslContextFactory.getOrCreate(defaultTlsSpec);
        } catch (Throwable cause) {
            sslContextFactory.release(http1OnlySslCtx);
            throw cause;
        }
        this.http1OnlySslCtx = http1OnlySslCtx;
    }

    SslContextFactory sslContextFactory() {
        return sslContextFactory;
    }

    ClientTlsSpec getClientTlsSpec(SessionProtocol sessionProtocol) {
        return sessionProtocol.isExplicitHttp1() ? http1OnlyTlsSpec : defaultTlsSpec;
    }

    SslContext getSslContext(HttpPreference httpPreference) {
        return httpPreference == HttpPreference.HTTP1_REQUIRED ? http1OnlySslCtx : sslCtx;
    }

    void release() {
        sslContextFactory.release(http1OnlySslCtx);
        sslContextFactory.release(sslCtx);
    }
}
