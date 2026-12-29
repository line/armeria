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

package com.linecorp.armeria.xds.client.endpoint;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.linecorp.armeria.xds.XdsTestResources.createStaticCluster;
import static com.linecorp.armeria.xds.XdsTestResources.endpoint;
import static com.linecorp.armeria.xds.XdsTestResources.localityLbEndpoints;
import static com.linecorp.armeria.xds.XdsTestResources.percent;
import static com.linecorp.armeria.xds.XdsTestResources.staticBootstrap;
import static com.linecorp.armeria.xds.XdsTestResources.staticResourceListener;
import static com.linecorp.armeria.xds.XdsTestUtil.pollLoadBalancer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.common.collect.ImmutableList;
import com.google.protobuf.UInt32Value;

import com.linecorp.armeria.client.ClientRequestContext;
import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.SessionProtocol;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;
import com.linecorp.armeria.xds.ListenerRoot;
import com.linecorp.armeria.xds.XdsBootstrap;
import com.linecorp.armeria.xds.client.endpoint.XdsRandom.RandomHint;

import io.envoyproxy.envoy.config.bootstrap.v3.Bootstrap;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.envoyproxy.envoy.config.cluster.v3.Cluster.CommonLbConfig;
import io.envoyproxy.envoy.config.cluster.v3.Cluster.LbPolicy;
import io.envoyproxy.envoy.config.core.v3.HealthStatus;
import io.envoyproxy.envoy.config.core.v3.Locality;
import io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment;
import io.envoyproxy.envoy.config.endpoint.v3.ClusterLoadAssignment.Policy;
import io.envoyproxy.envoy.config.endpoint.v3.LbEndpoint;
import io.envoyproxy.envoy.config.listener.v3.Listener;
import io.envoyproxy.envoy.type.v3.Percent;

class PriorityTest {

    private final CompletableFuture<Integer> busyPort = new CompletableFuture<>();
    private final CompletableFuture<HttpResponse> heldResponse = new CompletableFuture<>();

    @RegisterExtension
    final ServerExtension server = new ServerExtension(false) {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.http(0);
            sb.http(0);
            sb.service("/hold", (ctx, req) -> {
                busyPort.complete(ctx.localAddress().getPort());
                return HttpResponse.of(heldResponse);
            });
            sb.service("/", (ctx, req) -> HttpResponse.of(Integer.toString(ctx.localAddress().getPort())));
        }
    };

    @Test
    void leastRequestAvoidsBusyEndpoint() throws Exception {
        server.start();
        final List<LbEndpoint> lbEndpoints = server.server().activePorts().keySet().stream()
                                                   .map(address -> endpoint(address, 1))
                                                   .collect(toImmutableList());
        final ClusterLoadAssignment loadAssignment =
                ClusterLoadAssignment.newBuilder()
                                     .setClusterName("cluster")
                                     .addEndpoints(localityLbEndpoints(
                                             Locality.getDefaultInstance(), lbEndpoints))
                                     .build();
        final Cluster cluster = createStaticCluster("cluster", loadAssignment).toBuilder()
                .setLbPolicy(LbPolicy.LEAST_REQUEST)
                .build();
        final Bootstrap bootstrap = staticBootstrap(staticResourceListener(), cluster);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             XdsEndpointGroup group = XdsEndpointGroup.of("listener", xdsBootstrap)) {
            final List<Endpoint> endpoints = group.whenReady().get(10, TimeUnit.SECONDS);
            assertThat(endpoints).hasSize(2);
            final WebClient client = WebClient.builder(SessionProtocol.HTTP, group)
                                              .responseTimeoutMillis(0)
                                              .build();
            final CompletableFuture<AggregatedHttpResponse> pendingResponse = client.get("/hold").aggregate();
            final int port = busyPort.get(10, TimeUnit.SECONDS);
            final Endpoint idle = endpoints.get(0).port() == port ? endpoints.get(1) : endpoints.get(0);
            for (int attempt = 0; attempt < 32; attempt++) {
                await().until(() -> group.selectionStats().numActiveSelections(idle) == 0);
                assertThat(client.get("/").aggregate().get(10, TimeUnit.SECONDS).contentUtf8())
                        .isEqualTo(Integer.toString(idle.port()));
            }
            heldResponse.complete(HttpResponse.of("done"));
            assertThat(pendingResponse.get(10, TimeUnit.SECONDS).contentUtf8()).isEqualTo("done");
        } finally {
            heldResponse.complete(HttpResponse.of("done"));
        }
    }

    @Test
    void basicCase() {
        final Listener listener = staticResourceListener();

        final List<LbEndpoint> lbEndpoints =
                ImmutableList.of(endpoint("127.0.0.1", 8080),
                                 endpoint("127.0.0.1", 8081),
                                 endpoint("127.0.0.1", 8082));
        final ClusterLoadAssignment loadAssignment =
                ClusterLoadAssignment.newBuilder()
                                     .setClusterName("cluster")
                                     .addEndpoints(localityLbEndpoints(
                                             Locality.getDefaultInstance(), lbEndpoints))
                                     .build();
        final Cluster cluster = createStaticCluster("cluster", loadAssignment);

        final Bootstrap bootstrap = staticBootstrap(listener, cluster);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             ListenerRoot root = xdsBootstrap.listenerRoot("listener")) {
            final XdsLoadBalancer loadBalancer = pollLoadBalancer(root, "cluster", cluster);
            final ClientRequestContext ctx = ClientRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8080));
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8081));
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8082));
        }
    }

    @Test
    void differentWeights() {
        final Listener listener = staticResourceListener();

        final List<LbEndpoint> lbEndpoints =
                ImmutableList.of(endpoint("127.0.0.1", 8080, 1),
                                 endpoint("127.0.0.1", 8081, 1),
                                 endpoint("127.0.0.1", 8082, 2));
        final ClusterLoadAssignment loadAssignment =
                ClusterLoadAssignment.newBuilder()
                                     .setClusterName("cluster")
                                     .addEndpoints(localityLbEndpoints(
                                             Locality.getDefaultInstance(), lbEndpoints))
                                     .build();
        final Cluster cluster = createStaticCluster("cluster", loadAssignment);

        final Bootstrap bootstrap = staticBootstrap(listener, cluster);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             ListenerRoot root = xdsBootstrap.listenerRoot("listener")) {

            final XdsLoadBalancer loadBalancer = pollLoadBalancer(root, "cluster", cluster);
            final ClientRequestContext ctx = ClientRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8080));
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8081));
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8082));
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8082));
        }
    }

    @Test
    void differentPriorities() {
        final Listener listener = staticResourceListener();

        final List<LbEndpoint> lbEndpoints0 =
                ImmutableList.of(endpoint("127.0.0.1", 8080, HealthStatus.HEALTHY),
                                 endpoint("127.0.0.1", 8081, HealthStatus.DEGRADED));
        final List<LbEndpoint> lbEndpoints1 =
                ImmutableList.of(endpoint("127.0.0.1", 8082, HealthStatus.HEALTHY),
                                 endpoint("127.0.0.1", 8083, HealthStatus.DEGRADED));
        final ClusterLoadAssignment loadAssignment =
                ClusterLoadAssignment
                        .newBuilder()
                        .setClusterName("cluster")
                        .addEndpoints(localityLbEndpoints(Locality.getDefaultInstance(), lbEndpoints0, 0))
                        .addEndpoints(localityLbEndpoints(Locality.getDefaultInstance(), lbEndpoints1, 1))
                        .build();
        final Cluster cluster = createStaticCluster("cluster", loadAssignment);

        final Bootstrap bootstrap = staticBootstrap(listener, cluster);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             ListenerRoot root = xdsBootstrap.listenerRoot("listener")) {
            final XdsLoadBalancer loadBalancer = pollLoadBalancer(root, "cluster", cluster);
            final ClientRequestContext ctx =
                    ClientRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
            final SettableXdsRandom random = new SettableXdsRandom();
            ctx.setAttr(XdsAttributeKeys.XDS_RANDOM, random);

            // default overprovisioning factor (140) * 0.5 = 70 will be routed
            // to healthy endpoints for priority 0
            random.fixNextInt(RandomHint.SELECT_PRIORITY, 0);
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8080));
            random.fixNextInt(RandomHint.SELECT_PRIORITY, 68);
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8080));

            // 100 - 70 (priority 0) = 30 will be routed to healthy endpoints for priority 1
            random.fixNextInt(RandomHint.SELECT_PRIORITY, 70);
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8082));
            random.fixNextInt(RandomHint.SELECT_PRIORITY, 99);
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8082));
        }
    }

    @Test
    void degradedEndpoints() {
        final Listener listener = staticResourceListener();

        final List<LbEndpoint> lbEndpoints0 =
                ImmutableList.of(endpoint("127.0.0.1", 8080, HealthStatus.HEALTHY, 1),
                                 endpoint("127.0.0.1", 8081, HealthStatus.UNHEALTHY, 9));
        final List<LbEndpoint> lbEndpoints1 =
                ImmutableList.of(endpoint("127.0.0.1", 8082, HealthStatus.HEALTHY, 1),
                                 endpoint("127.0.0.1", 8083, HealthStatus.DEGRADED, 9));
        final ClusterLoadAssignment loadAssignment =
                ClusterLoadAssignment
                        .newBuilder()
                        .setClusterName("cluster")
                        .addEndpoints(localityLbEndpoints(Locality.getDefaultInstance(), lbEndpoints0, 0))
                        .addEndpoints(localityLbEndpoints(Locality.getDefaultInstance(), lbEndpoints1, 1))
                        // set overprovisioning factor to 100 for simpler calculation
                        .setPolicy(Policy.newBuilder()
                                         .setOverprovisioningFactor(UInt32Value.of(100))
                                         .setWeightedPriorityHealth(true))
                        .build();
        final Cluster cluster = createStaticCluster("cluster", loadAssignment)
                .toBuilder()
                .setCommonLbConfig(CommonLbConfig.newBuilder()
                                                 .setHealthyPanicThreshold(Percent.newBuilder()
                                                                                  .setValue(0)))
                .build();

        final Bootstrap bootstrap = staticBootstrap(listener, cluster);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             ListenerRoot root = xdsBootstrap.listenerRoot("listener")) {
            final XdsLoadBalancer loadBalancer = pollLoadBalancer(root, "cluster", cluster);
            final ClientRequestContext ctx =
                    ClientRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
            final SettableXdsRandom random = new SettableXdsRandom();
            ctx.setAttr(XdsAttributeKeys.XDS_RANDOM, random);

            // 0 ~ 9 for priority 0 HEALTHY
            random.fixNextInt(RandomHint.SELECT_PRIORITY, 0);
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8080));

            // 10 ~ 19 for priority 1 HEALTHY
            random.fixNextInt(RandomHint.SELECT_PRIORITY, 10);
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8082));

            // 20 ~ 99 for priority 1 DEGRADED
            random.fixNextInt(RandomHint.SELECT_PRIORITY, 20);
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8083));
        }
    }

    @Test
    void noHosts() {
        final Listener listener = staticResourceListener();
        final List<LbEndpoint> lbEndpoints0 = ImmutableList.of();
        final ClusterLoadAssignment loadAssignment =
                ClusterLoadAssignment
                        .newBuilder()
                        .setClusterName("cluster")
                        .addEndpoints(localityLbEndpoints(Locality.getDefaultInstance(), lbEndpoints0, 0))
                        .build();
        final Cluster cluster = createStaticCluster("cluster", loadAssignment)
                .toBuilder()
                .setCommonLbConfig(CommonLbConfig.newBuilder()
                                                 .setHealthyPanicThreshold(Percent.newBuilder()
                                                                                  .setValue(50)))
                .build();

        final Bootstrap bootstrap = staticBootstrap(listener, cluster);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             ListenerRoot root = xdsBootstrap.listenerRoot("listener")) {
            final XdsLoadBalancer loadBalancer = pollLoadBalancer(root, "cluster", cluster);

            final ClientRequestContext ctx =
                    ClientRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
            await().pollDelay(3, TimeUnit.SECONDS)
                   .untilAsserted(() -> assertThat(loadBalancer.selectNow(ctx)).isNull());
        }
    }

    @Test
    void partialPanic() {
        final Listener listener = staticResourceListener();

        // there are no healthy endpoints in priority0
        final List<LbEndpoint> lbEndpoints0 =
                ImmutableList.of(endpoint("127.0.0.1", 8080, HealthStatus.UNHEALTHY),
                                 endpoint("127.0.0.1", 8081, HealthStatus.UNHEALTHY),
                                 endpoint("127.0.0.1", 8082, HealthStatus.UNHEALTHY));
        final List<LbEndpoint> lbEndpoints1 =
                ImmutableList.of(endpoint("127.0.0.1", 8083, HealthStatus.HEALTHY));
        final ClusterLoadAssignment loadAssignment =
                ClusterLoadAssignment
                        .newBuilder()
                        .setClusterName("cluster")
                        .addEndpoints(localityLbEndpoints(Locality.getDefaultInstance(), lbEndpoints0, 0))
                        .addEndpoints(localityLbEndpoints(Locality.getDefaultInstance(), lbEndpoints1, 1))
                        .build();
        final Cluster cluster = createStaticCluster("cluster", loadAssignment)
                .toBuilder().setCommonLbConfig(CommonLbConfig.newBuilder()
                                                             .setHealthyPanicThreshold(Percent.newBuilder()
                                                                                              .setValue(50)))
                .build();

        final Bootstrap bootstrap = staticBootstrap(listener, cluster);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             ListenerRoot root = xdsBootstrap.listenerRoot("listener")) {
            final XdsLoadBalancer loadBalancer = pollLoadBalancer(root, "cluster", cluster);

            final ClientRequestContext ctx =
                    ClientRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
            final SettableXdsRandom random = new SettableXdsRandom();
            ctx.setAttr(XdsAttributeKeys.XDS_RANDOM, random);

            random.fixNextInt(RandomHint.SELECT_PRIORITY, 0);
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8083));
            random.fixNextInt(RandomHint.SELECT_PRIORITY, 99);
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8083));
        }
    }

    @Test
    void totalPanic() {
        final Listener listener = staticResourceListener();

        // 0.33 (healthy) * 140 (overprovisioning factor) < 50 (healthyPanicThreshold)
        final List<LbEndpoint> lbEndpoints0 =
                ImmutableList.of(endpoint("127.0.0.1", 8080, HealthStatus.HEALTHY),
                                 endpoint("127.0.0.1", 8081, HealthStatus.UNHEALTHY),
                                 endpoint("127.0.0.1", 8082, HealthStatus.UNHEALTHY));
        final ClusterLoadAssignment loadAssignment =
                ClusterLoadAssignment
                        .newBuilder()
                        .setClusterName("cluster")
                        .addEndpoints(localityLbEndpoints(Locality.getDefaultInstance(), lbEndpoints0, 0))
                        .build();
        final Cluster cluster = createStaticCluster("cluster", loadAssignment)
                .toBuilder().setCommonLbConfig(CommonLbConfig.newBuilder()
                                                             .setHealthyPanicThreshold(Percent.newBuilder()
                                                                                              .setValue(50)))
                .build();

        final Bootstrap bootstrap = staticBootstrap(listener, cluster);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             ListenerRoot root = xdsBootstrap.listenerRoot("listener")) {
            // When in panic mode, all endpoints are selected regardless of health status
            final XdsLoadBalancer loadBalancer = pollLoadBalancer(root, "cluster", cluster);
            final ClientRequestContext ctx = ClientRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8080));
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8081));
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(Endpoint.of("127.0.0.1", 8082));
        }
    }

    @Test
    void onlyUnhealthyPanicDisabled() {
        final Listener listener = staticResourceListener();

        final List<LbEndpoint> lbEndpoints0 =
                ImmutableList.of(endpoint("127.0.0.1", 8080, HealthStatus.UNHEALTHY),
                                 endpoint("127.0.0.1", 8081, HealthStatus.UNHEALTHY),
                                 endpoint("127.0.0.1", 8082, HealthStatus.UNHEALTHY));
        final ClusterLoadAssignment loadAssignment =
                ClusterLoadAssignment
                        .newBuilder()
                        .setClusterName("cluster")
                        .addEndpoints(localityLbEndpoints(Locality.getDefaultInstance(), lbEndpoints0))
                        .build();
        final Cluster cluster = createStaticCluster("cluster", loadAssignment)
                .toBuilder()
                .setCommonLbConfig(CommonLbConfig.newBuilder().setHealthyPanicThreshold(percent(0)))
                .build();

        final Bootstrap bootstrap = staticBootstrap(listener, cluster);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             ListenerRoot root = xdsBootstrap.listenerRoot("listener")) {
            // When in panic mode, all endpoints are selected regardless of health status
            final XdsLoadBalancer loadBalancer = pollLoadBalancer(root, "cluster", cluster);
            final ClientRequestContext ctx = ClientRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
            assertThat(loadBalancer.selectNow(ctx)).isNull();
            assertThat(loadBalancer.selectNow(ctx)).isNull();
            assertThat(loadBalancer.selectNow(ctx)).isNull();
        }
    }

    private static Stream<Arguments> healthyLoadZeroArgs() {
        return Stream.of(
                // panic mode routes traffic to all endpoints
                Arguments.of(51, Endpoint.of("127.0.0.1", 8080), Endpoint.of("127.0.0.1", 8081)),
                // non-panic mode doesn't route traffic
                Arguments.of(49, null, null)
        );
    }

    @ParameterizedTest
    @MethodSource("healthyLoadZeroArgs")
    void healthyLoadZero(int healthyPanicThreshold, @Nullable Endpoint endpoint1,
                         @Nullable Endpoint endpoint2) {
        final Listener listener = staticResourceListener();
        final List<LbEndpoint> lbEndpoints0 =
                ImmutableList.of(endpoint("127.0.0.1", 8080, HealthStatus.HEALTHY, 1),
                                 endpoint("127.0.0.1", 8081, HealthStatus.UNHEALTHY, 10000));

        final ClusterLoadAssignment loadAssignment =
                ClusterLoadAssignment
                        .newBuilder()
                        .setClusterName("cluster")
                        .addEndpoints(localityLbEndpoints(Locality.getDefaultInstance(), lbEndpoints0))
                        .setPolicy(Policy.newBuilder()
                                         .setWeightedPriorityHealth(true))
                        .build();
        final Cluster cluster = createStaticCluster("cluster", loadAssignment)
                .toBuilder()
                .setCommonLbConfig(CommonLbConfig.newBuilder()
                                                 .setHealthyPanicThreshold(percent(healthyPanicThreshold)))
                .build();

        final Bootstrap bootstrap = staticBootstrap(listener, cluster);
        try (XdsBootstrap xdsBootstrap = XdsBootstrap.of(bootstrap);
             ListenerRoot root = xdsBootstrap.listenerRoot("listener")) {
            // When in panic mode, all endpoints are selected regardless of health status
            final XdsLoadBalancer loadBalancer = pollLoadBalancer(root, "cluster", cluster);
            final ClientRequestContext ctx = ClientRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(endpoint1);
            assertThat(loadBalancer.selectNow(ctx)).isEqualTo(endpoint2);
        }
    }
}
