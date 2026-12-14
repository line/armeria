/*
 * Copyright 2020 LINE Corporation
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

package com.linecorp.armeria.internal.common;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Stopwatch;

import com.linecorp.armeria.common.ShuttingDownException;
import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.util.Exceptions;
import com.linecorp.armeria.common.util.UnmodifiableFuture;
import com.linecorp.armeria.internal.common.ConnectionEventListener.CloseHint;

import io.micrometer.core.instrument.Timer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;

/**
 * An {@link AbstractKeepAliveHandler} that writes a PING when neither read nor write was performed for
 * the specified {@code pingIntervalMillis}, and closes the connection
 * when neither read nor write was performed within the given {@code idleTimeoutMillis}.
 */
public abstract class AbstractKeepAliveHandler implements KeepAliveHandler {

    private static final Logger logger = LoggerFactory.getLogger(AbstractKeepAliveHandler.class);

    @Nullable
    private final Stopwatch stopwatch = logger.isDebugEnabled() ? Stopwatch.createUnstarted() : null;
    private final ChannelFutureListener pingWriteListener = new PingWriteListener();
    private final Runnable shutdownRunnable = this::closeChannelAndLog;

    private final Channel channel;
    private final String name;
    private final boolean isServer;
    private final Timer keepAliveTimer;

    private long maxNumRequestsPerConnection;
    private long currentNumRequests;

    @Nullable
    private ScheduledFuture<?> connectionIdleTimeout;
    private final long connectionIdleTimeNanos;
    private long lastConnectionIdleTime;
    private final boolean keepAliveOnPing;
    private final ConnectionEventListener listener;

    @Nullable
    private ScheduledFuture<?> pingIdleTimeout;
    private final long pingIdleTimeNanos;
    private long lastPingIdleTime;
    private boolean firstPingIdleEvent = true;

    @Nullable
    private ScheduledFuture<?> maxConnectionAgeFuture;
    private final long maxConnectionAgeNanos;

    private final boolean replacementEnabled;
    private boolean replacementInProgress;
    @Nullable
    private ChannelHandlerContext ctx;

    private boolean isInitialized;
    private boolean closed;
    private boolean disconnectWhenFinished;
    private PingState pingState = PingState.IDLE;

    @Nullable
    private ChannelFuture pingWriteFuture;
    @Nullable
    private Future<?> shutdownFuture;

    protected AbstractKeepAliveHandler(Channel channel, String name, Timer keepAliveTimer,
                                       long idleTimeoutMillis, long pingIntervalMillis,
                                       long maxConnectionAgeMillis, double maxConnectionAgeJitterRate,
                                       boolean replacementEnabled, long maxNumRequestsPerConnection,
                                       boolean keepAliveOnPing, ConnectionEventListener listener) {
        this.channel = channel;
        this.name = name;
        isServer = "server".equals(name);
        this.keepAliveTimer = keepAliveTimer;
        this.maxNumRequestsPerConnection = maxNumRequestsPerConnection;
        this.keepAliveOnPing = keepAliveOnPing;
        this.replacementEnabled = replacementEnabled;
        this.listener = listener;

        if (idleTimeoutMillis <= 0) {
            connectionIdleTimeNanos = 0;
        } else {
            connectionIdleTimeNanos = TimeUnit.MILLISECONDS.toNanos(idleTimeoutMillis);
        }

        if (pingIntervalMillis <= 0) {
            pingIdleTimeNanos = 0;
        } else {
            pingIdleTimeNanos = TimeUnit.MILLISECONDS.toNanos(pingIntervalMillis);
        }

        if (maxConnectionAgeMillis <= 0) {
            maxConnectionAgeNanos = 0;
        } else {
            maxConnectionAgeNanos = KeepAliveHandlerUtil.jitteredMaxConnectionAgeNanos(
                    TimeUnit.MILLISECONDS.toNanos(maxConnectionAgeMillis), maxConnectionAgeJitterRate);
        }
    }

    @Override
    public final void initialize(ChannelHandlerContext ctx) {
        // Avoid the case where destroy() is called before scheduling timeouts.
        // See: https://github.com/netty/netty/issues/143
        if (isInitialized) {
            return;
        }
        isInitialized = true;
        this.ctx = ctx;

        final long connectionStartTimeNanos = System.nanoTime();
        ctx.channel().closeFuture().addListener(unused -> {
            keepAliveTimer.record(System.nanoTime() - connectionStartTimeNanos, TimeUnit.NANOSECONDS);
            destroy();
        });

        lastConnectionIdleTime = lastPingIdleTime = connectionStartTimeNanos;
        if (connectionIdleTimeNanos > 0) {
            connectionIdleTimeout = executor().schedule(new ConnectionIdleTimeoutTask(ctx),
                                                        connectionIdleTimeNanos, TimeUnit.NANOSECONDS);
        }
        if (pingIdleTimeNanos > 0) {
            pingIdleTimeout = executor().schedule(new PingIdleTimeoutTask(ctx),
                                                  pingIdleTimeNanos, TimeUnit.NANOSECONDS);
        }
        if (maxConnectionAgeNanos > 0) {
            maxConnectionAgeFuture = executor().schedule(new MaxConnectionAgeExceededTask(ctx),
                                                         maxConnectionAgeNanos, TimeUnit.NANOSECONDS);
        }
    }

    @Override
    public final void destroy() {
        if (closed) {
            return;
        }

        closed = true;
        isInitialized = true;
        pingState = PingState.SHUTDOWN;
        cancelKeepAliveTimers();
    }

    private void cancelKeepAliveTimers() {
        cancelRetirementTimers();
        if (pingIdleTimeout != null) {
            pingIdleTimeout.cancel(false);
            pingIdleTimeout = null;
        }
        cancelFutures();
    }

    private void cancelRetirementTimers() {
        if (connectionIdleTimeout != null) {
            connectionIdleTimeout.cancel(false);
            connectionIdleTimeout = null;
        }
        if (maxConnectionAgeFuture != null) {
            maxConnectionAgeFuture.cancel(false);
            maxConnectionAgeFuture = null;
        }
    }

    @Override
    public final void onReadOrWrite() {
        if (pingState == PingState.SHUTDOWN) {
            return;
        }

        if (connectionIdleTimeNanos > 0) {
            lastConnectionIdleTime = System.nanoTime();
        }

        if (pingResetsPreviousPing()) {
            if (pingIdleTimeNanos > 0) {
                lastPingIdleTime = System.nanoTime();
                firstPingIdleEvent = true;
            }
            pingState = PingState.IDLE;
            cancelFutures();
        }
    }

    @Override
    public final void onPing() {
        if (pingState == PingState.SHUTDOWN) {
            return;
        }

        if (connectionIdleTimeNanos > 0 && keepAliveOnPing) {
            lastConnectionIdleTime = System.nanoTime();
        }

        if (pingIdleTimeNanos > 0) {
            firstPingIdleEvent = true;
            lastPingIdleTime = System.nanoTime();
        }
        pingState = PingState.IDLE;
        cancelFutures();
    }

    @Override
    public final boolean isClosing() {
        return pingState == PingState.SHUTDOWN;
    }

    @Override
    public void disconnectWhenFinished() {
        disconnectWhenFinished = true;
    }

    @Override
    public final boolean needsDisconnection() {
        return disconnectWhenFinished || pingState == PingState.SHUTDOWN;
    }

    @Override
    public final void increaseNumRequests() {
        ++currentNumRequests;
        if (maxNumRequestsPerConnection <= 0 || disconnectWhenFinished) {
            return;
        }
        if (currentNumRequests == maxNumRequestsPerConnection) {
            final ChannelHandlerContext ctx = this.ctx;
            assert ctx != null;
            new MaxNumRequestsExceededTask(ctx, maxNumRequestsPerConnection).run();
        }
    }

    private CompletableFuture<Void> startReplacement() {
        replacementInProgress = true;
        maxNumRequestsPerConnection = 0;
        cancelRetirementTimers();
        try {
            return connectReplacement();
        } catch (Exception cause) {
            return UnmodifiableFuture.exceptionallyCompletedFuture(cause);
        }
    }

    protected abstract ChannelFuture writePing(ChannelHandlerContext ctx);

    protected abstract boolean pingResetsPreviousPing();

    protected abstract boolean hasRequestsInProgress(ChannelHandlerContext ctx);

    /**
     * Returns whether this connection can stay open until its replacement is established when it retires.
     */
    protected boolean canBeReplaced() {
        return false;
    }

    /**
     * Opens a replacement for this connection. The returned future completes successfully when the
     * replacement is established, or exceptionally if it cannot be established.
     */
    protected CompletableFuture<Void> connectReplacement() {
        return UnmodifiableFuture.exceptionallyCompletedFuture(new UnsupportedOperationException());
    }

    @Nullable
    protected final Future<?> shutdownFuture() {
        return shutdownFuture;
    }

    protected final boolean isPendingPingAck() {
        return pingState == PingState.PENDING_PING_ACK;
    }

    @VisibleForTesting
    final PingState state() {
        return pingState;
    }

    private void cancelFutures() {
        if (shutdownFuture != null) {
            shutdownFuture.cancel(false);
            shutdownFuture = null;
        }
        if (pingWriteFuture != null) {
            pingWriteFuture.cancel(false);
            pingWriteFuture = null;
        }
    }

    private void closeChannelAndLog() {
        if (pingState == PingState.SHUTDOWN) {
            return;
        }
        logger.debug("{} Closing an idle channel", channel);
        pingState = PingState.SHUTDOWN;
        listener.closeHint(CloseHint.PING_TIMEOUT);
        channel.close().addListener(future -> {
            if (future.isSuccess()) {
                logger.debug("{} Closed an idle channel", channel);
            } else {
                logger.debug("{} Failed to close an idle channel", channel, future.cause());
            }
        });
    }

    private ScheduledExecutorService executor() {
        return channel.eventLoop();
    }

    protected final ConnectionEventListener listener() {
        return listener;
    }

    /**
     * State changes from IDLE -> PING_SCHEDULED -> PENDING_PING_ACK -> IDLE and so on. When the
     * channel is inactive then the state changes to SHUTDOWN.
     */
    @VisibleForTesting
    enum PingState {
        /* Nothing happening, but waiting for IdleStateEvent */
        IDLE,

        /* PING is scheduled */
        PING_SCHEDULED,

        /* PING is sent and is pending ACK */
        PENDING_PING_ACK,

        /* Not active anymore */
        SHUTDOWN
    }

    private class PingWriteListener implements ChannelFutureListener {

        @Override
        public void operationComplete(ChannelFuture future) throws Exception {
            if (pingIdleTimeout == null) {
                return;
            }
            if (future.isSuccess()) {
                logger.debug("{} PING write successful", channel);
                final EventLoop el = channel.eventLoop();
                shutdownFuture = el.schedule(shutdownRunnable, pingIdleTimeNanos, TimeUnit.NANOSECONDS);
                pingState = PingState.PENDING_PING_ACK;
                resetStopwatch();
            } else {
                // Mostly because the channel is already closed. So ignore and change state to IDLE.
                // If the channel is closed, we change state to SHUTDOWN on destroy.
                if (!future.isCancelled() && Exceptions.isExpected(future.cause())) {
                    logger.debug("{} PING write failed", channel, future.cause());
                }
                if (pingState != PingState.SHUTDOWN) {
                    pingState = PingState.IDLE;
                }
            }
        }

        private void resetStopwatch() {
            if (stopwatch != null) {
                stopwatch.reset().start();
            }
        }
    }

    private abstract class AbstractKeepAliveTask implements Runnable {

        private final ChannelHandlerContext ctx;

        AbstractKeepAliveTask(ChannelHandlerContext ctx) {
            this.ctx = ctx;
        }

        @Override
        public final void run() {
            if (closed || !ctx.channel().isOpen()) {
                return;
            }

            // Keep PING checks running while a replacement is in progress.
            if (!replacementEnabled || !isReplaceableTask()) {
                run(ctx);
                return;
            }

            if (replacementInProgress) {
                return;
            }

            // Skip unused connections to avoid repeated replacements without application traffic.
            if (currentNumRequests == 0 || disconnectWhenFinished || !canBeReplaced()) {
                run(ctx);
                return;
            }

            startReplacement().handle((unused, cause) -> {
                replacementInProgress = false;
                if (cause != null) {
                    final Throwable peeledCause = Exceptions.peel(cause);
                    if (!(peeledCause instanceof ShuttingDownException)) {
                        logger.warn("{} Failed to open a replacement connection", channel, peeledCause);
                    }
                }
                if (!closed && ctx.channel().isOpen()) {
                    run(ctx);
                }
                return null;
            });
        }

        protected abstract void run(ChannelHandlerContext ctx);

        protected abstract boolean isReplaceableTask();
    }

    private final class ConnectionIdleTimeoutTask extends AbstractKeepAliveTask {

        private boolean warn;

        ConnectionIdleTimeoutTask(ChannelHandlerContext ctx) {
            super(ctx);
        }

        @Override
        protected boolean isReplaceableTask() {
            return false;
        }

        @Override
        protected void run(ChannelHandlerContext ctx) {
            if (pingState == PingState.SHUTDOWN) {
                return;
            }

            final long lastConnectionIdleTime = AbstractKeepAliveHandler.this.lastConnectionIdleTime;
            final long nextDelay;
            nextDelay = connectionIdleTimeNanos - (System.nanoTime() - lastConnectionIdleTime);
            if (nextDelay <= 0) {
                // Both reader and writer are idle - set a new timeout and
                // notify the callback.
                connectionIdleTimeout = executor().schedule(this, connectionIdleTimeNanos,
                                                            TimeUnit.NANOSECONDS);
                try {
                    if (!hasRequestsInProgress(ctx)) {
                        pingState = PingState.SHUTDOWN;
                        logger.debug("{} Closing an idle {} connection", ctx.channel(), name);
                        listener.closeHint(CloseHint.CONNECTION_IDLE);
                        ctx.channel().close();
                    }
                } catch (Exception e) {
                    if (!warn) {
                        logger.warn("An error occurred while notifying an all idle event", e);
                        warn = true;
                    }
                }
            } else {
                // Either read or write occurred before the connection idle timeout - set a new
                // timeout with shorter delay.
                connectionIdleTimeout = executor().schedule(this, nextDelay, TimeUnit.NANOSECONDS);
            }
        }
    }

    private final class PingIdleTimeoutTask extends AbstractKeepAliveTask {

        private boolean warn;

        PingIdleTimeoutTask(ChannelHandlerContext ctx) {
            super(ctx);
        }

        @Override
        protected boolean isReplaceableTask() {
            return false;
        }

        @Override
        protected void run(ChannelHandlerContext ctx) {

            final long lastPingIdleTime = AbstractKeepAliveHandler.this.lastPingIdleTime;
            final long nextDelay;
            nextDelay = pingIdleTimeNanos - (System.nanoTime() - lastPingIdleTime);
            if (nextDelay <= 0) {
                // PING is idle - set a new timeout and notify the callback.
                pingIdleTimeout = executor().schedule(this, pingIdleTimeNanos, TimeUnit.NANOSECONDS);

                final boolean isFirst = firstPingIdleEvent;
                firstPingIdleEvent = false;
                try {
                    if (pingIdleTimeNanos > 0 && isFirst) {
                        pingState = PingState.PING_SCHEDULED;
                        writePing(ctx).addListener(pingWriteListener);
                    }
                } catch (Exception e) {
                    if (!warn) {
                        logger.warn("An error occurred while notifying a ping idle event", e);
                        warn = true;
                    }
                }
            } else {
                // A PING was sent or received within the ping timeout
                // - set a new timeout with shorter delay.
                pingIdleTimeout = executor().schedule(this, nextDelay, TimeUnit.NANOSECONDS);
            }
        }
    }

    private final class MaxConnectionAgeExceededTask extends AbstractKeepAliveTask {

        MaxConnectionAgeExceededTask(ChannelHandlerContext ctx) {
            super(ctx);
        }

        @Override
        protected boolean isReplaceableTask() {
            return true;
        }

        @Override
        protected void run(ChannelHandlerContext ctx) {
            disconnectWhenFinished();
            try {
                // A connection exceeding the max age will be closed with:
                // - HTTP/2 server: Sending GOAWAY frame after writing headers
                // - HTTP/1 server: Sending 'Connection: close' header when writing headers
                // - HTTP/2 client
                //   - Sending GOAWAY frame after receiving the end of a stream
                //   - Or closed by this task if the connection is idle
                // - HTTP/1 client
                //   - Close the connection after fully receiving a response
                //   - Or closed by this task if the connection is idle

                if (!isServer && !hasRequestsInProgress(ctx)) {
                    logger.debug("{} Closing a {} connection exceeding the max age: {}ns",
                                 ctx.channel(), name, maxConnectionAgeNanos);
                    listener.closeHint(CloseHint.MAX_CONNECTION_AGE);
                    ctx.channel().close();
                }
            } catch (Exception e) {
                logger.warn("Unexpected error occurred while closing a connection exceeding the max age", e);
            }
        }
    }

    private final class MaxNumRequestsExceededTask extends AbstractKeepAliveTask {

        private final long maxNumRequests;

        MaxNumRequestsExceededTask(ChannelHandlerContext ctx, long maxNumRequests) {
            super(ctx);
            this.maxNumRequests = maxNumRequests;
        }

        @Override
        protected boolean isReplaceableTask() {
            return true;
        }

        @Override
        protected void run(ChannelHandlerContext ctx) {
            disconnectWhenFinished();
            // An idle client has no response to close the connection.
            if (!isServer && !hasRequestsInProgress(ctx)) {
                logger.debug("{} Closing a {} connection that reached the max number of requests: {}",
                             ctx.channel(), name, maxNumRequests);
                ctx.channel().close();
            }
        }
    }
}
