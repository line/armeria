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

package com.linecorp.armeria.internal.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;

class GracefulConnectionShutdownHandlerTest {

    @ParameterizedTest
    @ValueSource(longs = { 0, 100_000 })
    void drainEndsOnceWhenShortenedDuringDrainStart(long drainDurationMicros) {
        final EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            channel.freezeTime();
            final ChannelHandlerContext ctx = channel.pipeline().firstContext();
            final AtomicInteger drainStartCount = new AtomicInteger();
            final AtomicInteger drainEndCount = new AtomicInteger();
            final GracefulConnectionShutdownHandler handler =
                    new GracefulConnectionShutdownHandler(TimeUnit.SECONDS.toMicros(1)) {
                        @Override
                        protected void onDrainStart(ChannelHandlerContext ctx) {
                            if (drainStartCount.incrementAndGet() == 1) {
                                handleInitiateConnectionShutdown(
                                        ctx, InitiateConnectionShutdown.of(drainDurationMicros));
                            }
                        }

                        @Override
                        protected void onDrainEnd(ChannelHandlerContext ctx) {
                            drainEndCount.incrementAndGet();
                        }
                    };

            handler.start(ctx, ctx.newPromise());
            channel.advanceTimeBy(drainDurationMicros, TimeUnit.MICROSECONDS);
            channel.runPendingTasks();
            assertThat(drainEndCount).hasValue(1);
            assertThat(handler.isDrainEnded()).isTrue();

            channel.advanceTimeBy(1, TimeUnit.SECONDS);
            channel.runPendingTasks();
            assertThat(drainStartCount).hasValue(1);
            assertThat(drainEndCount).hasValue(1);
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
