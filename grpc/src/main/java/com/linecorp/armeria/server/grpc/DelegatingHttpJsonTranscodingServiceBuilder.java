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

package com.linecorp.armeria.server.grpc;

import static com.google.common.base.Preconditions.checkState;
import static java.util.Objects.requireNonNull;

import java.util.Set;
import java.util.function.Function;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;

import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.grpc.GrpcJsonMarshaller;
import com.linecorp.armeria.server.HttpService;

import io.grpc.ServiceDescriptor;

/**
 * Builds a {@link DelegatingHttpJsonTranscodingService} that transcodes HTTP/JSON requests to
 * gRPC and delegates them to the specified {@link HttpService}.
 *
 * <p>At least one {@link ServiceDescriptor} must be added. The descriptor should be backed by
 * Protobuf so that {@code google.api.http} annotations can be resolved. If no HTTP rules are
 * discovered (either via annotations or {@link HttpJsonTranscodingOptions#additionalHttpRules()}),
 * {@link #build()} throws.
 */
@UnstableApi
public final class DelegatingHttpJsonTranscodingServiceBuilder {

    private final ImmutableSet.Builder<ServiceDescriptor> serviceDescriptorsBuilder = ImmutableSet.builder();
    private final HttpService delegate;

    private static final HttpService DEFAULT_FALLBACK =
            (ctx, req) -> HttpResponse.of(HttpStatus.NOT_FOUND);

    private HttpJsonTranscodingOptions options = HttpJsonTranscodingOptions.of();
    private HttpService fallback = DEFAULT_FALLBACK;
    private boolean protoSerialization = true;
    @Nullable
    private Function<? super ServiceDescriptor, ? extends GrpcJsonMarshaller> jsonMarshallerFactory;

    /**
     * Creates a new builder for the specified delegate.
     */
    DelegatingHttpJsonTranscodingServiceBuilder(HttpService delegate) {
        this.delegate = requireNonNull(delegate, "delegate");
    }

    /**
     * Sets the fallback {@link HttpService} to invoke when no transcoding route matches.
     * Defaults to returning {@link com.linecorp.armeria.common.HttpStatus#NOT_FOUND}.
     */
    public DelegatingHttpJsonTranscodingServiceBuilder fallback(HttpService fallback) {
        this.fallback = requireNonNull(fallback, "fallback");
        return this;
    }

    /**
     * Sets the {@link HttpJsonTranscodingOptions} to customize rule discovery, conflict handling,
     * query parameter mapping, and error handling.
     */
    public DelegatingHttpJsonTranscodingServiceBuilder options(HttpJsonTranscodingOptions options) {
        this.options = requireNonNull(options, "options");
        return this;
    }

    /**
     * Sets whether to use Protocol Buffers serialization for transcoded gRPC requests sent to the delegate.
     * If {@code false}, JSON serialization is used instead. Defaults to {@code true}.
     */
    public DelegatingHttpJsonTranscodingServiceBuilder protoSerialization(boolean protoSerialization) {
        this.protoSerialization = protoSerialization;
        return this;
    }

    /**
     * Sets the factory that creates the {@link GrpcJsonMarshaller} used to convert between JSON and the
     * gRPC message, replacing the built-in one. Use this to customize the JSON handling, for example to
     * include fields with default values.
     *
     * <p>The custom factory takes effect only when the transcoder converts messages itself, so
     * {@link #protoSerialization(boolean)} must be enabled (the default). {@link #build()} throws an
     * {@link IllegalStateException} if a custom factory is set while {@code protoSerialization} is disabled.
     */
    public DelegatingHttpJsonTranscodingServiceBuilder jsonMarshallerFactory(
            Function<? super ServiceDescriptor, ? extends GrpcJsonMarshaller> jsonMarshallerFactory) {
        this.jsonMarshallerFactory = requireNonNull(jsonMarshallerFactory, "jsonMarshallerFactory");
        return this;
    }

    /**
     * Adds the {@link ServiceDescriptor}s that define HTTP/JSON mappings.
     */
    public DelegatingHttpJsonTranscodingServiceBuilder serviceDescriptors(
            ServiceDescriptor... serviceDescriptors) {
        requireNonNull(serviceDescriptors, "serviceDescriptors");
        serviceDescriptors(ImmutableList.copyOf(serviceDescriptors));
        return this;
    }

    /**
     * Adds the {@link ServiceDescriptor}s that define HTTP/JSON mappings.
     */
    public DelegatingHttpJsonTranscodingServiceBuilder serviceDescriptors(
            Iterable<ServiceDescriptor> serviceDescriptors) {
        requireNonNull(serviceDescriptors, "serviceDescriptors");
        for (ServiceDescriptor serviceDescriptor : serviceDescriptors) {
            serviceDescriptorsBuilder.add(serviceDescriptor);
        }
        return this;
    }

    /**
     * Builds a new {@link DelegatingHttpJsonTranscodingService}.
     *
     * @throws IllegalStateException if no HTTP rules are configured
     */
    public DelegatingHttpJsonTranscodingService build() {
        final Set<ServiceDescriptor> serviceDescriptors = serviceDescriptorsBuilder.build();
        checkState(!serviceDescriptors.isEmpty(), "serviceDescriptors must be set.");
        checkState(jsonMarshallerFactory == null || protoSerialization,
                   "A custom 'jsonMarshallerFactory' requires 'protoSerialization' to be enabled.");
        final HttpJsonTranscoderBuilder transcoderBuilder =
                new HttpJsonTranscoderBuilder()
                        .options(options)
                        .serviceDescriptors(serviceDescriptors);
        if (protoSerialization) {
            transcoderBuilder.enableProtoSerialization(jsonMarshallerFactory != null ? jsonMarshallerFactory
                                                                                     : GrpcJsonMarshaller::of);
        }
        final HttpJsonTranscoder transcoder = transcoderBuilder.build();
        if (transcoder == null) {
            throw new IllegalStateException("No HTTP rules are configured.");
        }
        return new DelegatingHttpJsonTranscodingService(delegate, transcoder, fallback);
    }
}
