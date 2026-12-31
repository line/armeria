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

package com.linecorp.armeria.spring.web.reactive;

import static org.assertj.core.api.Assertions.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.MAP;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.linecorp.armeria.client.BlockingWebClient;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.Server;
import com.linecorp.armeria.spring.web.reactive.ArmeriaSpringActuatorControllerEndpointTest.TestConfiguration;

import jakarta.inject.Inject;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, classes = TestConfiguration.class,
        properties = {
                "management.endpoints.web.exposure.include=health,custom",
                "management.server.port=0"
        })
@ActiveProfiles("test_actuator")
class ArmeriaSpringActuatorControllerEndpointManagementPortTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> JSON_MAP =
            new TypeReference<Map<String, Object>>() {};

    @LocalServerPort
    int port;

    @Inject
    Server server;

    @Test
    void controllerEndpointsOnManagementPort() throws Exception {
        final List<Integer> managementPorts =
                server.activePorts().values().stream()
                      .map(p -> p.localAddress().getPort())
                      .filter(p -> p != port)
                      .collect(Collectors.toList());
        assertThat(managementPorts).hasSize(1);

        final BlockingWebClient client = WebClient.of("http://127.0.0.1:" + managementPorts.get(0)).blocking();
        final AggregatedHttpResponse res = client.get("/internal/actuator");
        assertThat(res.status()).isEqualTo(HttpStatus.OK);
        final Map<String, Object> values = OBJECT_MAPPER.readValue(res.content().array(), JSON_MAP);
        assertThat(values).extractingByKey("_links", as(MAP)).containsKeys("health", "custom");

        final AggregatedHttpResponse custom = client.get("/internal/actuator/custom");
        assertThat(custom.status()).isEqualTo(HttpStatus.OK);
        assertThat(custom.contentUtf8()).isEqualTo("custom");

        // Not served on the main port.
        assertThat(WebClient.of("http://127.0.0.1:" + port).blocking()
                            .get("/internal/actuator/custom").status())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }
}
