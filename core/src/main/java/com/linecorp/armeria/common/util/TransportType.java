/*
 * Copyright 2017 LINE Corporation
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
package com.linecorp.armeria.common.util;

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.Objects.requireNonNull;

import java.util.concurrent.ThreadFactory;
import java.util.function.Function;

import com.google.common.base.Ascii;

import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.internal.common.util.TransportTypeProvider;

import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoEventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.unix.DomainSocketChannel;
import io.netty.channel.unix.ServerDomainSocketChannel;

/**
 * Native transport types.
 */
public enum TransportType {

    NIO(TransportTypeProvider.NIO),
    EPOLL(TransportTypeProvider.EPOLL),
    KQUEUE(TransportTypeProvider.KQUEUE),
    IO_URING(TransportTypeProvider.IO_URING);

    private final TransportTypeProvider provider;

    TransportType(TransportTypeProvider provider) {
        this.provider = provider;
    }

    /**
     * Returns the {@link ServerChannel} class that is compatible with the specified
     * {@link EventLoopGroup}.
     *
     * @throws IllegalStateException if the specified {@link EventLoopGroup} is not supported or
     *                               its {@link TransportType} is not currently available.
     */
    public static Class<? extends ServerChannel> serverChannelType(EventLoopGroup eventLoopGroup) {
        requireNonNull(eventLoopGroup, "eventLoopGroup");
        return find(eventLoopGroup).serverChannelType();
    }

    /**
     * Returns the {@link ServerChannel} class that is available for this transport type.
     *
     * @throws IllegalStateException if this {@link TransportType} is not currently available.
     */
    public Class<? extends ServerChannel> serverChannelType() {
        return provider.serverChannelType();
    }

    /**
     * Returns the available {@link SocketChannel} class that is compatible with the specified
     * {@link EventLoopGroup}.
     *
     * @throws IllegalStateException if the specified {@link EventLoopGroup} is not supported or
     *                               its {@link TransportType} is not currently available.
     */
    public static Class<? extends SocketChannel> socketChannelType(EventLoopGroup eventLoopGroup) {
        requireNonNull(eventLoopGroup, "eventLoopGroup");
        return find(eventLoopGroup).socketChannelType();
    }

    /**
     * Returns the {@link SocketChannel} class that is available for this transport type.
     *
     * @throws IllegalStateException if this {@link TransportType} is not currently available.
     */
    public Class<? extends SocketChannel> socketChannelType() {
        return provider.socketChannelType();
    }

    /**
     * Returns whether the specified {@link EventLoopGroup} supports Unix domain sockets or not.
     */
    public static boolean supportsDomainSockets(EventLoopGroup eventLoopGroup) {
        requireNonNull(eventLoopGroup, "eventLoopGroup");
        if (!(eventLoopGroup instanceof IoEventLoopGroup)) {
            return false;
        }
        final TransportType found = findOrNull((IoEventLoopGroup) eventLoopGroup);
        return found != null ? found.supportsDomainSockets() : false;
    }

    /**
     * Returns whether this {@link TransportType} supports Unix domain sockets or not.
     */
    public boolean supportsDomainSockets() {
        return provider.supportsDomainSockets();
    }

    /**
     * Returns the {@link ServerDomainSocketChannel} class that is compatible with the specified
     * {@link EventLoopGroup}.
     *
     * @throws IllegalStateException if the specified {@link EventLoopGroup} is not supported or
     *                               its {@link TransportType} is not currently available.
     */
    public static Class<? extends ServerDomainSocketChannel> domainServerChannelType(
            EventLoopGroup eventLoopGroup) {
        requireNonNull(eventLoopGroup, "eventLoopGroup");
        return find(eventLoopGroup).domainServerChannelType();
    }

    /**
     * Returns the {@link ServerDomainSocketChannel} class that is available for this transport type.
     *
     * @throws IllegalStateException if this {@link TransportType} is not currently available or
     *                               doesn't support Unix domain sockets.
     */
    public Class<? extends ServerDomainSocketChannel> domainServerChannelType() {
        return provider.domainServerChannelType();
    }

    /**
     * Returns the available {@link DomainSocketChannel} class that is compatible with the specified
     * {@link EventLoopGroup}.
     *
     * @throws IllegalStateException if the specified {@link EventLoopGroup} is not supported or
     *                               its {@link TransportType} is not currently available or
     *                               doesn't support Unix domain sockets.
     */
    public static Class<? extends DomainSocketChannel> domainSocketChannelType(EventLoopGroup eventLoopGroup) {
        requireNonNull(eventLoopGroup, "eventLoopGroup");
        return find(eventLoopGroup).domainSocketChannelType();
    }

    /**
     * Returns the {@link DomainSocketChannel} class that is available for this transport type.
     *
     * @throws IllegalStateException if this {@link TransportType} is not currently available.
     */
    public Class<? extends DomainSocketChannel> domainSocketChannelType() {
        return provider.domainSocketChannelType();
    }

    /**
     * Returns the available {@link DatagramChannel} class that is compatible with the specified
     * {@link EventLoopGroup}.
     *
     * @throws IllegalStateException if the specified {@link EventLoopGroup} is not supported or
     *                               its {@link TransportType} is not currently available.
     */
    public static Class<? extends DatagramChannel> datagramChannelType(EventLoopGroup eventLoopGroup) {
        requireNonNull(eventLoopGroup, "eventLoopGroup");
        return find(eventLoopGroup).datagramChannelType();
    }

    /**
     * Returns the {@link DatagramChannel} class that is available for this transport type.
     *
     * @throws IllegalStateException if this {@link TransportType} is not currently available.
     */
    public Class<? extends DatagramChannel> datagramChannelType() {
        return provider.datagramChannelType();
    }

    /**
     * Returns whether the specified {@link EventLoopGroup} is supported by any of the currently available
     * {@link TransportType}s.
     */
    public static boolean isSupported(EventLoopGroup eventLoopGroup) {
        requireNonNull(eventLoopGroup, "eventLoopGroup");
        if (eventLoopGroup instanceof EventLoop) {
            eventLoopGroup = ((EventLoop) eventLoopGroup).parent();
            if (eventLoopGroup == null) {
                return false;
            }
        }

        if (!(eventLoopGroup instanceof IoEventLoopGroup)) {
            return false;
        }
        final TransportType found = findOrNull((IoEventLoopGroup) eventLoopGroup);
        return found != null && found.isAvailable();
    }

    private static TransportType find(EventLoopGroup eventLoopGroup) {
        if (!(eventLoopGroup instanceof IoEventLoopGroup)) {
            throw unsupportedEventLoopType(eventLoopGroup);
        }

        final TransportType found = findOrNull((IoEventLoopGroup) eventLoopGroup);
        if (found == null) {
            throw unsupportedEventLoopType(eventLoopGroup);
        }
        return found;
    }

    @Nullable
    private static TransportType findOrNull(IoEventLoopGroup eventLoopGroup) {
        for (TransportType type : values()) {
            if (type.isAvailable() && eventLoopGroup.isCompatible(type.provider.ioHandleType())) {
                return type;
            }
        }
        return null;
    }

    /**
     * Returns lowercase name of {@link TransportType}.
     * This method is a shortcut for:
     * <pre>{@code
     * Ascii.toLowerCase(name());
     * }</pre>
     */
    public String lowerCasedName() {
        return Ascii.toLowerCase(name());
    }

    /**
     * Returns whether this {@link TransportType} is currently available.
     *
     * @see #unavailabilityCause()
     */
    public boolean isAvailable() {
        return unavailabilityCause() == null;
    }

    /**
     * Returns why this {@link TransportType} is not available.
     *
     * @return why this {@link TransportType} is not available, or {@code null} if this {@link TransportType}
     *         is currently available.
     *
     * @see #isAvailable()
     */
    @Nullable
    public Throwable unavailabilityCause() {
        return provider.unavailabilityCause();
    }

    /**
     * Creates the available {@link EventLoopGroup}.
     *
     * @deprecated Use {@link #newIoEventLoopGroup(int, Function)}.
     */
    @Deprecated
    public EventLoopGroup newEventLoopGroup(int nThreads,
                                            Function<TransportType, ThreadFactory> threadFactoryFactory) {
        return newIoEventLoopGroup(nThreads, threadFactoryFactory);
    }

    /**
     * Creates the available {@link IoEventLoopGroup}.
     */
    @UnstableApi
    public IoEventLoopGroup newIoEventLoopGroup(int nThreads,
                                                Function<TransportType, ThreadFactory> threadFactoryFactory) {
        final ThreadFactory threadFactory = threadFactoryFactory.apply(this);
        return provider.eventLoopGroupFactory().create(nThreads, threadFactory, -1, -1);
    }

    IoEventLoopGroup newIoEventLoopGroup(int nThreads,
                                         Function<TransportType, ThreadFactory> threadFactoryFactory,
                                         long shutdownQuietPeriodMillis,
                                         long shutdownTimeoutMillis) {
        checkArgument(shutdownQuietPeriodMillis >= 0,
                      "shutdownQuietPeriodMillis: %s (expected: >= 0)", shutdownQuietPeriodMillis);
        checkArgument(shutdownTimeoutMillis >= shutdownQuietPeriodMillis,
                      "shutdownTimeoutMillis: %s (expected: >= shutdownQuietPeriodMillis)",
                      shutdownTimeoutMillis);
        final ThreadFactory threadFactory = threadFactoryFactory.apply(this);
        return provider.eventLoopGroupFactory().create(
                nThreads, threadFactory, shutdownQuietPeriodMillis, shutdownTimeoutMillis);
    }

    private static IllegalStateException unsupportedEventLoopType(EventLoopGroup eventLoopGroup) {
        return new IllegalStateException("unsupported event loop type: " +
                                         eventLoopGroup.getClass().getName());
    }
}
