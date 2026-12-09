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
package com.linecorp.armeria.client.kubernetes;

import com.linecorp.armeria.client.websocket.WebSocketClientBuilder;

import io.fabric8.kubernetes.client.http.AbstractWebSocketSendReceiveTest;
import io.fabric8.kubernetes.client.http.HttpClient;

@SuppressWarnings("JUnitTestCaseWithNoTests")
class ArmeriaHttpWebSocketSendReceiveTest extends AbstractWebSocketSendReceiveTest {
    @Override
    protected HttpClient.Factory getHttpClientFactory() {
        return new ArmeriaHttpClientFactory() {
            @Override
            protected void additionalWebSocketConfig(WebSocketClientBuilder builder) {
                // The upstream tests send messages larger than the default WebSocket frame limit.
                builder.maxFramePayloadLength(1024 * 1024);
            }
        };
    }
}
