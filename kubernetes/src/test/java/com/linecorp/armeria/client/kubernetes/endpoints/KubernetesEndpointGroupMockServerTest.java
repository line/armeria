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

package com.linecorp.armeria.client.kubernetes.endpoints;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import com.linecorp.armeria.client.Endpoint;
import com.linecorp.armeria.common.annotation.Nullable;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.ContainerPort;
import io.fabric8.kubernetes.api.model.ContainerPortBuilder;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.LabelSelectorBuilder;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeAddress;
import io.fabric8.kubernetes.api.model.NodeAddressBuilder;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeStatus;
import io.fabric8.kubernetes.api.model.NodeStatusBuilder;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodConditionBuilder;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.PodStatusBuilder;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.PodTemplateSpecBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.ServicePortBuilder;
import io.fabric8.kubernetes.api.model.ServiceSpec;
import io.fabric8.kubernetes.api.model.ServiceSpecBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentSpec;
import io.fabric8.kubernetes.api.model.apps.DeploymentSpecBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;

@EnableKubernetesMockClient(crud = true)
class KubernetesEndpointGroupMockServerTest {

    private static final String NON_DEFAULT_NAMESPACE = "non-default-namespace";

    private KubernetesClient client;

    @CsvSource({ "true", "false" })
    @ParameterizedTest
    void createEndpointsWithNodeIpAndPort(boolean useNamespace) throws InterruptedException {
        // Prepare Kubernetes resources
        final List<Node> nodes = ImmutableList.of(newNode("1.1.1.1"), newNode("2.2.2.2"), newNode("3.3.3.3"));
        final Deployment deployment = newDeployment("nginx", useNamespace);
        final int nodePort = 30000;
        final Service service = newService(nodePort, useNamespace);
        final List<Pod> pods = nodes.stream()
                                    .map(node -> node.getMetadata().getName())
                                    .map(nodeName -> newPod(deployment.getSpec().getTemplate(),
                                                            nodeName, useNamespace))
                                    .collect(toImmutableList());

        // Create Kubernetes resources
        for (Node node : nodes) {
            client.nodes().resource(node).create();
        }
        if (useNamespace) {
            client.pods().inNamespace(NON_DEFAULT_NAMESPACE).resource(pods.get(0)).create();
            client.pods().inNamespace(NON_DEFAULT_NAMESPACE).resource(pods.get(1)).create();
            client.apps().deployments().inNamespace(NON_DEFAULT_NAMESPACE).resource(deployment).create();
            client.services().inNamespace(NON_DEFAULT_NAMESPACE).resource(service).create();
        } else {
            client.pods().resource(pods.get(0)).create();
            client.pods().resource(pods.get(1)).create();
            client.apps().deployments().resource(deployment).create();
            client.services().resource(service).create();
        }
        final KubernetesEndpointGroupBuilder builder = KubernetesEndpointGroup.builder(client);
        if (useNamespace) {
            builder.namespace(NON_DEFAULT_NAMESPACE);
        }
        final KubernetesEndpointGroup endpointGroup = builder.serviceName("nginx-service").build();
        // Initial state
        final List<Endpoint> initialEndpoints = endpointGroup.whenReady().join();
        assertThat(initialEndpoints).containsExactlyInAnyOrder(
                Endpoint.of("1.1.1.1", nodePort),
                Endpoint.of("2.2.2.2", nodePort)
        );

        // Add a new pod
        client.pods().resource(pods.get(2)).create();
        await().untilAsserted(() -> {
            final List<Endpoint> endpoints = endpointGroup.endpoints();
            assertThat(endpoints).containsExactlyInAnyOrder(
                    Endpoint.of("1.1.1.1", nodePort),
                    Endpoint.of("2.2.2.2", nodePort),
                    Endpoint.of("3.3.3.3", nodePort)
            );
        });

        // Remove a pod
        client.pods().resource(pods.get(0)).delete();
        await().untilAsserted(() -> {
            final List<Endpoint> endpoints = endpointGroup.endpoints();
            assertThat(endpoints).containsExactlyInAnyOrder(
                    Endpoint.of("2.2.2.2", nodePort),
                    Endpoint.of("3.3.3.3", nodePort)
            );
        });

        // Add a new node and a new pod
        final Node node4 = newNode("4.4.4.4");
        client.nodes().resource(node4).create();
        final Pod pod4 = newPod(deployment.getSpec().getTemplate(), node4.getMetadata().getName(),
                                useNamespace);
        client.pods().resource(pod4).create();
        await().untilAsserted(() -> {
            final List<Endpoint> endpoints = endpointGroup.endpoints();
            assertThat(endpoints).containsExactlyInAnyOrder(
                    Endpoint.of("2.2.2.2", nodePort),
                    Endpoint.of("3.3.3.3", nodePort),
                    Endpoint.of("4.4.4.4", nodePort)
            );
        });

        // Add an empty node
        final Node node5 = newNode("5.5.5.5");
        client.nodes().resource(node5).create();
        Thread.sleep(1000);
        // A node where no pod is running should not be added to the EndpointGroup
        await().untilAsserted(() -> {
            final List<Endpoint> endpoints = endpointGroup.endpoints();
            assertThat(endpoints).containsExactlyInAnyOrder(
                    Endpoint.of("2.2.2.2", nodePort),
                    Endpoint.of("3.3.3.3", nodePort),
                    Endpoint.of("4.4.4.4", nodePort)
            );
        });
    }

    @Test
    void clearOldEndpointsWhenServiceIsUpdated() throws InterruptedException {
        // Prepare Kubernetes resources
        final List<Node> nodes = ImmutableList.of(newNode("1.1.1.1"), newNode("2.2.2.2"), newNode("3.3.3.3"));
        final Deployment deployment = newDeployment();
        final int nodePort = 30000;
        final Service service = newService(nodePort);
        final List<Pod> pods = nodes.stream()
                                    .map(node -> node.getMetadata().getName())
                                    .map(nodeName -> newPod(deployment.getSpec().getTemplate(), nodeName))
                                    .collect(toImmutableList());

        // Create Kubernetes resources
        for (Node node : nodes) {
            client.nodes().resource(node).create();
        }
        client.pods().resource(pods.get(0)).create();
        client.pods().resource(pods.get(1)).create();
        client.apps().deployments().resource(deployment).create();
        client.services().resource(service).create();

        final KubernetesEndpointGroup endpointGroup = KubernetesEndpointGroup.of(client, "test",
                                                                                 "nginx-service");
        final List<Endpoint> endpoints = endpointGroup.whenReady().join();
        assertThat(endpoints).containsExactlyInAnyOrder(
                Endpoint.of("1.1.1.1", nodePort),
                Endpoint.of("2.2.2.2", nodePort)
        );

        // Update service and deployment with new selector
        final int newNodePort = 30001;
        final String newSelectorName = "nginx-updated";
        final Service updatedService = newService(newNodePort, newSelectorName, false);
        client.services().resource(updatedService).update();
        final Deployment updatedDeployment = newDeployment(newSelectorName);
        client.apps().deployments().resource(updatedDeployment).update();

        final List<Pod> updatedPods =
                nodes.stream()
                     .map(node -> node.getMetadata().getName())
                     .map(nodeName -> newPod(updatedDeployment.getSpec().getTemplate(), nodeName))
                     .collect(toImmutableList());
        client.pods().resource(updatedPods.get(2)).create();
        await().untilAsserted(() -> {
            final List<Endpoint> endpoints0 = endpointGroup.endpoints();
            assertThat(endpoints0).containsExactlyInAnyOrder(
                    Endpoint.of("3.3.3.3", newNodePort)
            );
        });
    }

    @Test
    void shouldUsePortNameToGetNodePort() {
        final List<Node> nodes = ImmutableList.of(newNode("1.1.1.1"), newNode("2.2.2.2"), newNode("3.3.3.3"));
        final Deployment deployment = newDeployment();
        final int httpNodePort = 30000;
        final Service service = newService(httpNodePort);
        final List<Pod> pods = nodes.stream()
                                    .map(node -> node.getMetadata().getName())
                                    .map(nodeName -> newPod(deployment.getSpec().getTemplate(), nodeName))
                                    .collect(toImmutableList());

        final int httpsNodePort = httpNodePort + 1;
        final ServiceSpec serviceSpec =
                service.getSpec()
                       .toBuilder()
                       .withPorts(new ServicePortBuilder()
                                          .withPort(80)
                                          .withNodePort(httpNodePort)
                                          .withName("http")
                                          .build(),
                                  new ServicePortBuilder()
                                          .withPort(443)
                                          .withNodePort(httpsNodePort)
                                          .withName("https")
                                          .build())
                       .build();
        final Service service0 = service.toBuilder()
                                        .withSpec(serviceSpec)
                                        .build();
        for (Node node : nodes) {
            client.nodes().resource(node).create();
        }
        for (Pod pod : pods) {
            client.pods().resource(pod).create();
        }
        client.apps().deployments().resource(deployment).create();
        client.services().resource(service0).create();

        final String serviceName = service0.getMetadata().getName();
        try (KubernetesEndpointGroup endpointGroup = KubernetesEndpointGroup.builder(client, false)
                                                                            .serviceName(serviceName)
                                                                            .portName("https")
                                                                            .build()) {
            await().untilAsserted(() -> {
                assertThat(endpointGroup.whenReady()).isDone();
                assertThat(endpointGroup.endpoints()).containsExactlyInAnyOrder(
                        Endpoint.of("1.1.1.1", httpsNodePort),
                        Endpoint.of("2.2.2.2", httpsNodePort),
                        Endpoint.of("3.3.3.3", httpsNodePort));
            });
        }

        try (KubernetesEndpointGroup endpointGroup = KubernetesEndpointGroup.builder(client, false)
                                                                            .serviceName(serviceName)
                                                                            .portName("http")
                                                                            .build()) {
            await().untilAsserted(() -> {
                assertThat(endpointGroup.whenReady()).isDone();
                assertThat(endpointGroup.endpoints()).containsExactlyInAnyOrder(
                        Endpoint.of("1.1.1.1", httpNodePort),
                        Endpoint.of("2.2.2.2", httpNodePort),
                        Endpoint.of("3.3.3.3", httpNodePort));
            });
        }
    }

    @Test
    void createEndpointsWithNodeExternalIpAndPort() throws InterruptedException {
        final List<Node> nodes = ImmutableList.of(newNode("1.1.1.1"),
                                                  newNode("2.2.2.2", "ExternalIP"),
                                                  newNode("3.3.3.3", "ExternalIP"));
        final Deployment deployment = newDeployment();
        final int nodePort = 30000;
        final Service service = newService(nodePort);
        final List<Pod> pods = nodes.stream()
                                    .map(node -> node.getMetadata().getName())
                                    .map(nodeName -> newPod(deployment.getSpec().getTemplate(), nodeName))
                                    .collect(toImmutableList());

        // Create Kubernetes resources
        for (Node node : nodes) {
            client.nodes().resource(node).create();
        }
        client.pods().resource(pods.get(0)).create();
        client.pods().resource(pods.get(1)).create();
        client.pods().resource(pods.get(2)).create();
        client.apps().deployments().resource(deployment).create();
        client.services().resource(service).create();

        final KubernetesEndpointGroup endpointGroup =
                KubernetesEndpointGroup.builder(client)
                                       .namespace("test")
                                       .serviceName("nginx-service")
                                       .nodeAddressFilter(
                                               nodeAddress -> "ExternalIP".equals(nodeAddress.getType()))
                                       .build();
        endpointGroup.whenReady().join();

        await().untilAsserted(() -> {
            final List<Endpoint> endpoints = endpointGroup.endpoints();
            assertThat(endpoints).containsExactlyInAnyOrder(
                    Endpoint.of("2.2.2.2", nodePort),
                    Endpoint.of("3.3.3.3", nodePort)
            );
        });
        endpointGroup.close();
    }

    @Test
    void shouldUseAnnotationsToGetNodeIp() {
        // Create nodes with annotations containing custom IPs different from InternalIP
        final String annotationKey = "custom-ip";
        final Node node1 = newNode("1.1.1.1");
        node1.getMetadata().setAnnotations(ImmutableMap.of(annotationKey, "10.0.0.1"));
        final Node node2 = newNode("2.2.2.2");
        node2.getMetadata().setAnnotations(ImmutableMap.of(annotationKey, "10.0.0.2"));
        final Node node3 = newNode("3.3.3.3");
        node3.getMetadata().setAnnotations(ImmutableMap.of(annotationKey, "10.0.0.3"));
        final List<Node> nodes = ImmutableList.of(node1, node2, node3);

        final Deployment deployment = newDeployment();
        final int nodePort = 30000;
        final Service service = newService(nodePort);
        final List<Pod> pods = nodes.stream()
                                    .map(node -> node.getMetadata().getName())
                                    .map(nodeName -> newPod(deployment.getSpec().getTemplate(), nodeName))
                                    .collect(toImmutableList());

        // Create Kubernetes resources
        for (Node node : nodes) {
            client.nodes().resource(node).create();
        }
        for (Pod pod : pods) {
            client.pods().resource(pod).create();
        }
        client.apps().deployments().resource(deployment).create();
        client.services().resource(service).create();

        // Use nodeIpExtractor to extract the IP from annotations
        try (KubernetesEndpointGroup endpointGroup =
                     KubernetesEndpointGroup.builder(client, false)
                                            .serviceName("nginx-service")
                                            .nodeIpExtractor(node -> {
                                                final Map<String, String> annotations =
                                                        node.getMetadata().getAnnotations();
                                                if (annotations == null) {
                                                    return null;
                                                }
                                                return annotations.get(annotationKey);
                                            })
                                            .build()) {
            await().untilAsserted(() -> {
                assertThat(endpointGroup.whenReady()).isDone();
                // Endpoints should use the annotation IPs, not the InternalIP addresses
                assertThat(endpointGroup.endpoints()).containsExactlyInAnyOrder(
                        Endpoint.of("10.0.0.1", nodePort),
                        Endpoint.of("10.0.0.2", nodePort),
                        Endpoint.of("10.0.0.3", nodePort));
            });
        }
    }

    @Test
    void podModeBasic() {
        // In POD mode, endpoints are podIP:containerPort (no nodes needed).
        final Deployment deployment = newDeployment();
        final Service service = newService(null, "nginx", false);
        // Set ClusterIP type since NodePort is not required in POD mode.
        service.getSpec().setType("ClusterIP");

        final Pod pod1 = newPodWithIp(deployment.getSpec().getTemplate(), "pod-1", "10.0.0.1");
        final Pod pod2 = newPodWithIp(deployment.getSpec().getTemplate(), "pod-2", "10.0.0.2");

        client.pods().resource(pod1).create();
        client.pods().resource(pod2).create();
        client.apps().deployments().resource(deployment).create();
        client.services().resource(service).create();

        try (KubernetesEndpointGroup endpointGroup =
                     KubernetesEndpointGroup.builder(client, false)
                                            .serviceName("nginx-service")
                                            .mode(KubernetesEndpointMode.POD)
                                            .build()) {
            endpointGroup.whenReady().join();
            await().untilAsserted(() -> {
                assertThat(endpointGroup.endpoints()).containsExactlyInAnyOrder(
                        Endpoint.of("10.0.0.1", 8080),
                        Endpoint.of("10.0.0.2", 8080));
            });

            // Add a new pod
            final Pod pod3 = newPodWithIp(deployment.getSpec().getTemplate(), "pod-3", "10.0.0.3");
            client.pods().resource(pod3).create();
            await().untilAsserted(() -> {
                assertThat(endpointGroup.endpoints()).containsExactlyInAnyOrder(
                        Endpoint.of("10.0.0.1", 8080),
                        Endpoint.of("10.0.0.2", 8080),
                        Endpoint.of("10.0.0.3", 8080));
            });

            // Remove a pod
            client.pods().resource(pod1).delete();
            await().untilAsserted(() -> {
                assertThat(endpointGroup.endpoints()).containsExactlyInAnyOrder(
                        Endpoint.of("10.0.0.2", 8080),
                        Endpoint.of("10.0.0.3", 8080));
            });
        }
    }

    @Test
    void podModePublishesUnreadyPodWhenRequestedByService() throws Exception {
        final Service service = newService(null);
        service.getSpec().setType("ClusterIP");
        service.getSpec().setPublishNotReadyAddresses(true);
        client.services().resource(service).create();

        final Pod pod = withPodReadiness(newPodWithIp(newPodTemplate("nginx"), "initially-unready", "10.0.0.1"),
                                         "False");
        client.pods().resource(pod).create();

        try (KubernetesEndpointGroup endpointGroup =
                     KubernetesEndpointGroup.builder(client, false)
                                            .serviceName("nginx-service")
                                            .mode(KubernetesEndpointMode.POD)
                                            .build()) {
            final Endpoint endpoint = Endpoint.of("10.0.0.1", 8080);
            assertThat(endpointGroup.whenReady().get(10, TimeUnit.SECONDS)).containsExactly(endpoint);

            final Pod updatedPod = client.pods().resource(pod).editStatus(p -> withPodReadiness(p, "Unknown"));
            await().untilAsserted(() -> {
                assertThat(endpointGroup.endpoints()).containsExactly(endpoint);
                assertThat(KubernetesResourceAccess.pod(endpointGroup.endpoints().get(0)))
                        .isEqualTo(updatedPod);
            });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void podModeTracksPodReadiness(boolean allowEmptyEndpoints) throws Exception {
        final Service service = newService(null);
        service.getSpec().setType("ClusterIP");
        client.services().resource(service).create();

        final PodTemplateSpec template = newPodTemplate("nginx");
        final Pod readyPod = newPodWithIp(template, "initially-ready", "10.0.0.1");
        final Pod unreadyPod = withPodReadiness(newPodWithIp(template, "initially-unready", "10.0.0.2"),
                                                "False");
        final Pod podWithoutReadiness = newPodWithIp(template, "without-readiness", "10.0.0.3");
        podWithoutReadiness.getStatus().getConditions().clear();
        client.pods().resource(readyPod).create();
        client.pods().resource(unreadyPod).create();
        client.pods().resource(podWithoutReadiness).create();
        final Resource<Pod> readyPodResource = client.pods().withName(readyPod.getMetadata().getName());
        final Resource<Pod> unreadyPodResource = client.pods().withName(unreadyPod.getMetadata().getName());

        try (KubernetesEndpointGroup endpointGroup =
                     KubernetesEndpointGroup.builder(client, false)
                                            .serviceName("nginx-service")
                                            .mode(KubernetesEndpointMode.POD)
                                            .allowEmptyEndpoints(allowEmptyEndpoints)
                                            .build()) {
            final Endpoint initiallyReadyEndpoint = Endpoint.of("10.0.0.1", 8080);
            final Endpoint initiallyUnreadyEndpoint = Endpoint.of("10.0.0.2", 8080);
            assertThat(endpointGroup.whenReady().get(10, TimeUnit.SECONDS))
                    .containsExactly(initiallyReadyEndpoint);

            // Confirm the Pod watch is receiving updates before changing readiness.
            final Pod updatedReadyPod = readyPodResource.edit(pod -> pod.toBuilder()
                                                                       .editMetadata()
                                                                       .addToAnnotations("watch-ready", "true")
                                                                       .endMetadata()
                                                                       .build());
            await().untilAsserted(() -> {
                final Endpoint endpoint = endpointGroup.endpoints().get(0);
                assertThat(KubernetesResourceAccess.pod(endpoint)).isEqualTo(updatedReadyPod);
            });

            unreadyPodResource.editStatus(pod -> withPodReadiness(pod, "True"));
            await().untilAsserted(() -> assertThat(endpointGroup.endpoints())
                    .containsExactlyInAnyOrder(initiallyReadyEndpoint, initiallyUnreadyEndpoint));

            unreadyPodResource.editStatus(pod -> withPodReadiness(pod, "False"));
            await().untilAsserted(() -> assertThat(endpointGroup.endpoints())
                    .containsExactly(initiallyReadyEndpoint));

            final AtomicBoolean publishedEmpty = new AtomicBoolean();
            endpointGroup.addListener(endpoints -> {
                if (endpoints.isEmpty()) {
                    publishedEmpty.set(true);
                }
            });
            readyPodResource.editStatus(pod -> withPodReadiness(pod, "False"));
            // Use the next watch event to observe whether the group published an empty list.
            unreadyPodResource.editStatus(pod -> withPodReadiness(pod, "True"));

            await().untilAsserted(() -> assertThat(endpointGroup.endpoints())
                    .containsExactly(initiallyUnreadyEndpoint));
            assertThat(publishedEmpty.get()).isEqualTo(allowEmptyEndpoints);
        }
    }

    @Test
    void podModeWithPortName() {
        // In POD mode, portName matches ContainerPort.name.
        final PodTemplateSpec template = newPodTemplateWithNamedPorts("nginx");
        final Deployment deployment = newDeployment();
        // Replace the template with one that has named ports.
        deployment.getSpec().setTemplate(template);

        final Service service = newService(null, "nginx", false);
        service.getSpec().setType("ClusterIP");

        final Pod pod1 = newPodWithIpAndNamedPorts("pod-1", "10.0.0.1", "nginx");
        client.pods().resource(pod1).create();
        client.apps().deployments().resource(deployment).create();
        client.services().resource(service).create();

        // Select the "https" port
        try (KubernetesEndpointGroup endpointGroup =
                     KubernetesEndpointGroup.builder(client, false)
                                            .serviceName("nginx-service")
                                            .mode(KubernetesEndpointMode.POD)
                                            .portName("https")
                                            .build()) {
            endpointGroup.whenReady().join();
            await().untilAsserted(() -> {
                assertThat(endpointGroup.endpoints()).containsExactlyInAnyOrder(
                        Endpoint.of("10.0.0.1", 8443));
            });
        }

        // Select the "http" port
        try (KubernetesEndpointGroup endpointGroup =
                     KubernetesEndpointGroup.builder(client, false)
                                            .serviceName("nginx-service")
                                            .mode(KubernetesEndpointMode.POD)
                                            .portName("http")
                                            .build()) {
            endpointGroup.whenReady().join();
            await().untilAsserted(() -> {
                assertThat(endpointGroup.endpoints()).containsExactlyInAnyOrder(
                        Endpoint.of("10.0.0.1", 8080));
            });
        }
    }

    @Test
    void podModeSkipsPodWithNullPodIp() {
        // A pending pod without a podIP should be excluded.
        final Deployment deployment = newDeployment();
        final Service service = newService(null, "nginx", false);
        service.getSpec().setType("ClusterIP");

        final Pod podWithIp = newPodWithIp(deployment.getSpec().getTemplate(), "pod-ready", "10.0.0.1");
        // Pod without podIP (pending state)
        final Pod podWithoutIp = newPodWithIp(deployment.getSpec().getTemplate(), "pod-without-ip", null);

        client.pods().resource(podWithIp).create();
        client.pods().resource(podWithoutIp).create();
        client.apps().deployments().resource(deployment).create();
        client.services().resource(service).create();

        try (KubernetesEndpointGroup endpointGroup =
                     KubernetesEndpointGroup.builder(client, false)
                                            .serviceName("nginx-service")
                                            .mode(KubernetesEndpointMode.POD)
                                            .build()) {
            endpointGroup.whenReady().join();
            await().untilAsserted(() -> {
                assertThat(endpointGroup.endpoints()).containsExactlyInAnyOrder(
                        Endpoint.of("10.0.0.1", 8080));
            });
        }
    }

    @Test
    void nodePortModeAttachesPodAndNode() {
        // In NODE_PORT mode, each endpoint should carry both the Pod and the Node it was derived from.
        final List<Node> nodes = ImmutableList.of(newNode("1.1.1.1"), newNode("2.2.2.2"));
        final Deployment deployment = newDeployment();
        final int nodePort = 30000;
        final Service service = newService(nodePort);
        final List<Pod> pods = nodes.stream()
                                    .map(node -> node.getMetadata().getName())
                                    .map(nodeName -> newPod(deployment.getSpec().getTemplate(), nodeName))
                                    .collect(toImmutableList());

        for (Node node : nodes) {
            client.nodes().resource(node).create();
        }
        for (Pod pod : pods) {
            client.pods().resource(pod).create();
        }
        client.apps().deployments().resource(deployment).create();
        client.services().resource(service).create();

        try (KubernetesEndpointGroup endpointGroup =
                     KubernetesEndpointGroup.builder(client, false)
                                            .serviceName("nginx-service")
                                            .build()) {
            final List<Endpoint> endpoints = endpointGroup.whenReady().join();
            assertThat(endpoints).containsExactlyInAnyOrder(
                    Endpoint.of("1.1.1.1", nodePort),
                    Endpoint.of("2.2.2.2", nodePort));

            for (Endpoint endpoint : endpoints) {
                // newNode(ip) names the node "node-<ip>", and the endpoint host is the node IP.
                final String nodeName = "node-" + endpoint.host();

                final Node node = KubernetesResourceAccess.node(endpoint);
                assertThat(node).isNotNull();
                assertThat(node.getMetadata().getName()).isEqualTo(nodeName);

                // The attached pod must be the one scheduled on the node behind this endpoint.
                final Pod pod = KubernetesResourceAccess.pod(endpoint);
                assertThat(pod).isNotNull();
                assertThat(pod.getSpec().getNodeName()).isEqualTo(nodeName);
            }
        }
    }

    @Test
    void podModeAttachesPodButNotNode() {
        // In POD mode, each endpoint should carry the Pod, but no Node is involved.
        final Deployment deployment = newDeployment();
        final Service service = newService(null, "nginx", false);
        service.getSpec().setType("ClusterIP");

        final Pod pod1 = newPodWithIp(deployment.getSpec().getTemplate(), "pod-1", "10.0.0.1");
        final Pod pod2 = newPodWithIp(deployment.getSpec().getTemplate(), "pod-2", "10.0.0.2");

        client.pods().resource(pod1).create();
        client.pods().resource(pod2).create();
        client.apps().deployments().resource(deployment).create();
        client.services().resource(service).create();

        try (KubernetesEndpointGroup endpointGroup =
                     KubernetesEndpointGroup.builder(client, false)
                                            .serviceName("nginx-service")
                                            .mode(KubernetesEndpointMode.POD)
                                            .build()) {
            final List<Endpoint> endpoints = endpointGroup.whenReady().join();
            assertThat(endpoints).containsExactlyInAnyOrder(
                    Endpoint.of("10.0.0.1", 8080),
                    Endpoint.of("10.0.0.2", 8080));

            for (Endpoint endpoint : endpoints) {
                // The attached pod must be the one whose podIP backs this endpoint.
                final Pod pod = KubernetesResourceAccess.pod(endpoint);
                assertThat(pod).isNotNull();
                assertThat(pod.getStatus().getPodIP()).isEqualTo(endpoint.host());

                // No Node is attached in POD mode.
                assertThat(KubernetesResourceAccess.node(endpoint)).isNull();
            }
        }
    }

    @Test
    void returnsNullWhenEndpointHasNoAttachedResource() {
        // An endpoint that did not originate from a KubernetesEndpointGroup has no attached resources.
        final Endpoint endpoint = Endpoint.of("1.1.1.1", 8080);
        assertThat(KubernetesResourceAccess.pod(endpoint)).isNull();
        assertThat(KubernetesResourceAccess.node(endpoint)).isNull();
    }

    private static Pod newPodWithIp(PodTemplateSpec template, String podName, @Nullable String podIp) {
        final PodSpec spec = template.getSpec()
                                     .toBuilder()
                                     .withNodeName("dummy-node")
                                     .build();
        final ObjectMeta metadata = template.getMetadata()
                                            .toBuilder()
                                            .withName(podName)
                                            .build();
        final PodStatus status = new PodStatusBuilder()
                .withPodIP(podIp)
                .build();
        return withPodReadiness(new PodBuilder()
                .withMetadata(metadata)
                .withSpec(spec)
                .withStatus(status)
                .build(), "True");
    }

    private static Pod withPodReadiness(Pod pod, String readinessStatus) {
        final PodConditionBuilder condition = new PodConditionBuilder().withType("Ready")
                                                                      .withStatus(readinessStatus);
        return pod.toBuilder()
                  .editStatus()
                  .withConditions(condition.build())
                  .endStatus()
                  .build();
    }

    private static PodTemplateSpec newPodTemplateWithNamedPorts(String selectorName) {
        final ObjectMeta metadata = new ObjectMetaBuilder()
                .withLabels(ImmutableMap.of("app", selectorName))
                .build();
        final ContainerPort httpPort = new ContainerPortBuilder()
                .withName("http")
                .withContainerPort(8080)
                .build();
        final ContainerPort httpsPort = new ContainerPortBuilder()
                .withName("https")
                .withContainerPort(8443)
                .build();
        final Container container = new ContainerBuilder()
                .withName("nginx")
                .withImage("nginx:1.14.2")
                .withPorts(httpPort, httpsPort)
                .build();
        final PodSpec spec = new PodSpecBuilder()
                .withContainers(container)
                .build();
        return new PodTemplateSpecBuilder()
                .withMetadata(metadata)
                .withSpec(spec)
                .build();
    }

    private static Pod newPodWithIpAndNamedPorts(String podName, String podIp, String selectorName) {
        return newPodWithIp(newPodTemplateWithNamedPorts(selectorName), podName, podIp);
    }

    private static Node newNode(String ip, String type) {
        final NodeAddress nodeAddress = new NodeAddressBuilder()
                .withType(type)
                .withAddress(ip)
                .build();
        final NodeStatus nodeStatus = new NodeStatusBuilder()
                .withAddresses(nodeAddress)
                .build();
        final ObjectMeta metadata = new ObjectMetaBuilder()
                .withName("node-" + ip)
                .build();
        return new NodeBuilder()
                .withMetadata(metadata)
                .withStatus(nodeStatus)
                .build();
    }

    static Node newNode(String ip) {
        return newNode(ip, "InternalIP");
    }

    static Service newService(@Nullable Integer nodePort) {
        return newService(nodePort, false);
    }

    private static Service newService(@Nullable Integer nodePort, boolean useNamespace) {
        return newService(nodePort, "nginx", useNamespace);
    }

    static Service newService(@Nullable Integer nodePort, String selectorName, boolean useNamespace) {
        final ObjectMetaBuilder objectMetaBuilder = new ObjectMetaBuilder().withName("nginx-service");
        if (useNamespace) {
            objectMetaBuilder.withNamespace(NON_DEFAULT_NAMESPACE);
        }
        final ObjectMeta metadata = objectMetaBuilder.build();
        final ServicePort servicePort = new ServicePortBuilder()
                .withPort(80)
                .withNodePort(nodePort)
                .build();
        final ServiceSpec serviceSpec = new ServiceSpecBuilder()
                .withPorts(servicePort)
                .withSelector(ImmutableMap.of("app", selectorName))
                .withType("NodePort")
                .build();
        return new ServiceBuilder()
                .withMetadata(metadata)
                .withSpec(serviceSpec)
                .build();
    }

    static Deployment newDeployment() {
        return newDeployment("nginx");
    }

    static Deployment newDeployment(String selectorName) {
        return newDeployment(selectorName, false);
    }

    private static Deployment newDeployment(String selectorName, boolean useNamespace) {
        final ObjectMetaBuilder objectMetaBuilder = new ObjectMetaBuilder().withName("nginx-deployment");
        if (useNamespace) {
            objectMetaBuilder.withNamespace(NON_DEFAULT_NAMESPACE);
        }
        final ObjectMeta metadata = objectMetaBuilder
                .build();
        final LabelSelector selector = new LabelSelectorBuilder()
                .withMatchLabels(ImmutableMap.of("app", selectorName))
                .build();
        final DeploymentSpec deploymentSpec = new DeploymentSpecBuilder()
                .withReplicas(4)
                .withSelector(selector)
                .withTemplate(newPodTemplate(selectorName))
                .build();
        return new DeploymentBuilder()
                .withMetadata(metadata)
                .withSpec(deploymentSpec)
                .build();
    }

    private static PodTemplateSpec newPodTemplate(String selectorName) {
        final ObjectMeta metadata = new ObjectMetaBuilder()
                .withLabels(ImmutableMap.of("app", selectorName))
                .build();
        final Container container = new ContainerBuilder()
                .withName("nginx")
                .withImage("nginx:1.14.2")
                .withPorts(new ContainerPortBuilder()
                                   .withContainerPort(8080)
                                   .build())
                .build();
        final PodSpec spec = new PodSpecBuilder()
                .withContainers(container)
                .build();
        return new PodTemplateSpecBuilder()
                .withMetadata(metadata)
                .withSpec(spec)
                .build();
    }

    static Pod newPod(PodTemplateSpec template, String newNodeName) {
        return newPod(template, newNodeName, false);
    }

    private static Pod newPod(PodTemplateSpec template, String newNodeName, boolean useNamespace) {
        final PodSpec spec = template.getSpec()
                                     .toBuilder()
                                     .withNodeName(newNodeName)
                                     .build();
        final ObjectMetaBuilder objectMetaBuilder = template.getMetadata()
                                                            .toBuilder()
                                                            .withName("nginx-pod-" + newNodeName);
        if (useNamespace) {
            objectMetaBuilder.withNamespace(NON_DEFAULT_NAMESPACE);
        }
        final ObjectMeta metadata = objectMetaBuilder.build();
        return new PodBuilder()
                .withMetadata(metadata)
                .withSpec(spec)
                .build();
    }
}
