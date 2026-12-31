/*
 * Copyright 2016 LINE Corporation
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

package com.linecorp.armeria.common.stream;

import static com.linecorp.armeria.common.util.Exceptions.throwIfFatal;
import static com.linecorp.armeria.internal.common.stream.InternalStreamMessageUtil.EMPTY_OPTIONS;
import static java.util.Objects.requireNonNull;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

import org.reactivestreams.Subscriber;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.linecorp.armeria.common.annotation.Nullable;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.internal.common.stream.AbortingSubscriber;
import com.linecorp.armeria.internal.common.stream.StreamMessageUtil;

import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.internal.PlatformDependent;

/**
 * A {@link StreamMessage} which buffers the elements to be signaled into a {@link Queue}.
 *
 * <p>This class implements the {@link StreamWriter} interface as well. A written element will be buffered
 * into the {@link Queue} until a {@link Subscriber} consumes it. Use {@link StreamWriter#whenConsumed()}
 * to control the rate of production so that the {@link Queue} does not grow up infinitely.
 *
 * <pre>{@code
 * void stream(DefaultStreamMessage<Integer> pub, int start, int end) {
 *     // Write 100 integers at most.
 *     int actualEnd = (int) Math.min(end, start + 100L);
 *     int i;
 *     for (i = start; i < actualEnd; i++) {
 *         pub.write(i);
 *     }
 *
 *     if (i == end) {
 *         // Wrote the last element.
 *         return;
 *     }
 *
 *     pub.whenConsumed().thenRun(() -> stream(pub, i, end));
 * }
 *
 * final DefaultStreamMessage<Integer> myPub = new DefaultStreamMessage<>();
 * stream(myPub, 0, Integer.MAX_VALUE);
 * }</pre>
 *
 * @param <T> the type of element signaled
 */
@UnstableApi
public class DefaultStreamMessage<T> extends AbstractStreamWriter<T> {

    private static final Logger logger = LoggerFactory.getLogger(DefaultStreamMessage.class);

    @SuppressWarnings("rawtypes")
    private static final AtomicReferenceFieldUpdater<DefaultStreamMessage, SubscriptionImpl>
            subscriptionUpdater = AtomicReferenceFieldUpdater.newUpdater(
            DefaultStreamMessage.class, SubscriptionImpl.class, "subscription");

    @SuppressWarnings("rawtypes")
    private static final AtomicReferenceFieldUpdater<DefaultStreamMessage, State> stateUpdater =
            AtomicReferenceFieldUpdater.newUpdater(DefaultStreamMessage.class, State.class, "state");

    private static final int INITIAL_CAPACITY = 32;

    private final Queue<Object> queue;

    @Nullable
    private Throwable cleanupCause;

    @Nullable
    @SuppressWarnings("unused")
    private volatile SubscriptionImpl subscription; // set only via subscriptionUpdater

    private long demand; // set only when in the subscriber thread

    @SuppressWarnings("FieldMayBeFinal")
    private volatile State state = State.OPEN;

    private volatile boolean wroteAny;

    private boolean inOnNext;
    private boolean invokedOnSubscribe;

    /**
     * Creates a new instance.
     *
     * @deprecated Use {@link StreamMessage#streaming()} instead.
     */
    @Deprecated
    public DefaultStreamMessage() {
        queue = PlatformDependent.newMpscQueue(INITIAL_CAPACITY, 1 << 30);
    }

    @Override
    public final boolean isOpen() {
        return state == State.OPEN;
    }

    @Override
    public final boolean isEmpty() {
        return !isOpen() && !wroteAny;
    }

    @Override
    SubscriptionImpl subscribe(SubscriptionImpl subscription) {
        if (!subscriptionUpdater.compareAndSet(this, null, subscription)) {
            final SubscriptionImpl oldSubscription = this.subscription;
            assert oldSubscription != null;
            return oldSubscription;
        }

        final Subscriber<Object> subscriber = subscription.subscriber();
        if (subscription.needsDirectInvocation()) {
            subscribe(subscription, subscriber);
        } else {
            subscription.executor().execute(() -> {
                subscribe(subscription, subscriber);
            });
        }

        return subscription;
    }

    private void subscribe(SubscriptionImpl subscription, Subscriber<Object> subscriber) {
        try {
            subscribe0(subscription.executor(), subscription.options());
            // 'invokedOnSubscribe' should be set after 'subscribe0()' is completed.
            // 'onComplete()' could be invoked by a subclass which overrides 'subscribe0()' to subscribe
            // to other Publishers.
            maybeInvokeOnSubscribe(subscription, subscriber);
            if (!queue.isEmpty()) {
                notifySubscriber0();
            }
        } catch (Throwable t) {
            if (setState(State.OPEN, State.CLEANUP) || setState(State.CLOSED, State.CLEANUP)) {
                notifySubscriberOfCloseEvent(subscription, newCloseEvent(t));
                throwIfFatal(t);
            } else {
                throwIfFatal(t);
                logger.warn("Subscriber.onSubscribe() should not raise an exception. subscriber: {}",
                            subscriber, t);
            }
        }
    }

    private void maybeInvokeOnSubscribe(SubscriptionImpl subscription, Subscriber<Object> subscriber) {
        if (invokedOnSubscribe) {
            return;
        }
        invokedOnSubscribe = true;
        subscriber.onSubscribe(subscription);
    }

    /**
     * Invoked when a subscriber subscribes.
     */
    protected void subscribe0(EventExecutor executor, SubscriptionOption[] options) {}

    /**
     * Invoked whenever a new demand is requested.
     * @param n Newly requested demand
     */
    protected void onRequest(long n) {}

    @Override
    public final void abort() {
        abort0(null);
    }

    @Override
    public final void abort(Throwable cause) {
        requireNonNull(cause, "cause");
        abort0(cause);
    }

    private void abort0(@Nullable Throwable cause) {
        if (state == State.CLEANUP) {
            return;
        }

        if (cause == null) {
            cause = AbortedStreamException.get();
        }

        SubscriptionImpl subscription = this.subscription;
        if (subscription == null) {
            final SubscriptionImpl newSubscription = new SubscriptionImpl(
                    this, AbortingSubscriber.get(cause), ImmediateEventExecutor.INSTANCE, EMPTY_OPTIONS);
            if (subscriptionUpdater.compareAndSet(this, null, newSubscription)) {
                // We don't need to invoke onSubscribe() for AbortingSubscriber because it's just a placeholder.
                invokedOnSubscribe = true;
                subscription = newSubscription;
            } else {
                subscription = this.subscription;
            }
        }
        assert subscription != null;
        final SubscriptionImpl abortedSubscription = subscription;

        if (setState(State.OPEN, State.CLEANUP)) {
            notifySubscriberOfCloseEvent(abortedSubscription, newCloseEvent(cause));
            return;
        }

        if (setState(State.CLOSED, State.CLEANUP)) {
            // close() or close(cause) has been called before cancel() or abort() is called.
            if (abortedSubscription.needsDirectInvocation()) {
                abort0(cause, abortedSubscription);
            } else {
                final Throwable finalCause = cause;
                abortedSubscription.executor().execute(() -> abort0(finalCause, abortedSubscription));
            }
        }
    }

    private void abort0(Throwable cause, SubscriptionImpl subscription) {
        final Object o = queue.peek();
        // If there's no data pushed (i.e empty stream), notify subscriber with the event pushed by
        // close() or close(cause).
        if (!wroteAny && o instanceof CloseEvent) {
            notifySubscriberOfCloseEvent(subscription, (CloseEvent) queue.remove());
            return;
        }

        notifySubscriberOfCloseEvent(subscription, newCloseEvent(cause));
    }

    @Override
    final void addObject(T obj) {
        wroteAny = true;
        addObjectOrEvent(obj);
    }

    @Override
    public final long demand() {
        return demand;
    }

    @Override
    final void request(long n) {
        final SubscriptionImpl subscription = this.subscription;
        // A user cannot access subscription without subscribing.
        assert subscription != null;

        if (subscription.needsDirectInvocation()) {
            doRequest(n);
        } else {
            subscription.executor().execute(() -> doRequest(n));
        }
    }

    private void doRequest(long n) {
        final long oldDemand = demand;
        if (oldDemand >= Long.MAX_VALUE - n) {
            demand = Long.MAX_VALUE;
        } else {
            demand = oldDemand + n;
        }

        // To make onNext know demand, we need to put this after demand updated.
        onRequest(n);

        if (oldDemand == 0 && !queue.isEmpty()) {
            notifySubscriber0();
        }
    }

    @Override
    final void cancel() {
        if (setState(State.OPEN, State.CLEANUP) || setState(State.CLOSED, State.CLEANUP)) {
            // It the state was CLOSED, close() or close(cause) has been called before cancel() or abort()
            // is called. We just ignore the previously pushed event and deal with cancelled close event.
            final SubscriptionImpl subscription = this.subscription;
            assert subscription != null;
            notifySubscriberOfCloseEvent(subscription, newCloseEvent(CancelledSubscriptionException.get()));
        }
    }

    private void notifySubscriberOfCloseEvent(SubscriptionImpl subscription, CloseEvent event) {
        if (subscription.needsDirectInvocation()) {
            notifySubscriberOfCloseEvent0(subscription, event);
        } else {
            subscription.executor().execute(() -> notifySubscriberOfCloseEvent0(subscription, event));
        }
    }

    private void notifySubscriberOfCloseEvent0(SubscriptionImpl subscription, CloseEvent event) {
        try {
            maybeInvokeOnSubscribe(subscription, subscription.subscriber());
            event.notifySubscriber(subscription, whenComplete());
        } finally {
            subscription.clearSubscriber();
            final Throwable cause = event.cause;
            if (state == State.CLEANUP) {
                cleanupCause = cause;
            }
            cleanupObjects(cause);
        }
    }

    @Override
    final void addObjectOrEvent(Object obj) {
        queue.add(obj);
        notifySubscriber();
    }

    final void notifySubscriber() {
        final SubscriptionImpl subscription = this.subscription;
        if (subscription == null) {
            return;
        }

        if (subscription.subscriber() instanceof AbortingSubscriber) {
            // The stream is being aborted.
            return;
        }

        if (queue.isEmpty()) {
            return;
        }

        if (subscription.needsDirectInvocation()) {
            notifySubscriber0();
        } else {
            subscription.executor().execute(this::notifySubscriber0);
        }
    }

    private void notifySubscriber0() {
        if (inOnNext) {
            // Do not let Subscriber.onNext() reenter, because it can lead to weird-looking event ordering
            // for a Subscriber implemented like the following:
            //
            //   public void onNext(Object e) {
            //       subscription.request(1);
            //       ... Handle 'e' ...
            //   }
            //
            // Note that we do not call this method again, because we are already in the notification loop
            // and it will consume the element we've just added in addObjectOrEvent() from the queue as
            // expected.
            //
            // We do not need to worry about synchronizing the access to 'inOnNext' because the subscriber
            // methods must be on the same thread, or synchronized, according to Reactive Streams spec.
            return;
        }

        final SubscriptionImpl subscription = this.subscription;
        if (!invokedOnSubscribe) {
            // Subscriber.onSubscribe() was not invoked yet.
            // The notification will be resumed after onSubscribe().
            return;
        }

        assert subscription != null;
        for (;;) {
            if (state == State.CLEANUP) {
                cleanupObjects(null);
                return;
            }

            final Object o = queue.peek();
            if (o == null) {
                break;
            }

            if (o instanceof CloseEvent) {
                handleCloseEvent(subscription, (CloseEvent) queue.remove());
                break;
            }

            if (o instanceof AwaitDemandFuture) {
                notifyAwaitDemandFuture();
                continue;
            }

            if (!notifySubscriberWithElements(subscription)) {
                // Not enough demand.
                break;
            }
        }
    }

    private boolean notifySubscriberWithElements(SubscriptionImpl subscription) {
        final Subscriber<Object> subscriber = subscription.subscriber();
        if (demand == 0) {
            return false;
        }

        if (demand != Long.MAX_VALUE) {
            demand--;
        }

        @SuppressWarnings("unchecked")
        T o = (T) queue.remove();
        inOnNext = true;
        try {
            o = prepareObjectForNotification(o, subscription.withPooledObjects());
            subscriber.onNext(o);
        } catch (Throwable t) {
            if (setState(State.OPEN, State.CLEANUP) || setState(State.CLOSED, State.CLEANUP)) {
                notifySubscriberOfCloseEvent(subscription, newCloseEvent(t));
                throwIfFatal(t);
            } else {
                throwIfFatal(t);
                logger.warn("Subscriber.onNext({}) should not raise an exception. subscriber: {}",
                            o, subscriber, t);
            }

            return false;
        } finally {
            inOnNext = false;
        }
        return true;
    }

    private void notifyAwaitDemandFuture() {
        @SuppressWarnings("unchecked")
        final CompletableFuture<Void> f = (CompletableFuture<Void>) queue.remove();
        f.complete(null);
    }

    private void handleCloseEvent(SubscriptionImpl subscription, CloseEvent o) {
        if (setState(State.CLOSED, State.CLEANUP)) {
            notifySubscriberOfCloseEvent(subscription, o);
        }
    }

    @Override
    public void close() {
        tryClose();
    }

    @Override
    public final void close(Throwable cause) {
        requireNonNull(cause, "cause");

        tryClose(cause);
    }

    /**
     * Tries to close the stream.
     *
     * @return {@code true} if the stream has been closed by this method call.
     *         {@code false} if the stream has been closed already by another party.
     */
    @UnstableApi
    public final boolean tryClose() {
        if (setState(State.OPEN, State.CLOSED)) {
            addObjectOrEvent(SUCCESSFUL_CLOSE);
            return true;
        }
        return false;
    }

    /**
     * Tries to close the stream with the specified {@code cause}.
     *
     * @return {@code true} if the stream has been closed by this method call.
     *         {@code false} if the stream has been closed already by another party.
     */
    public final boolean tryClose(Throwable cause) {
        if (cause instanceof CancelledSubscriptionException) {
            throw new IllegalArgumentException("cause: " + cause + " (must use Subscription.cancel())");
        }
        if (setState(State.OPEN, State.CLOSED)) {
            addObjectOrEvent(new CloseEvent(cause));
            return true;
        }
        return false;
    }

    private boolean setState(State oldState, State newState) {
        assert newState != State.OPEN : "oldState: " + oldState + ", newState: " + newState;
        return stateUpdater.compareAndSet(this, oldState, newState);
    }

    private void cleanupObjects(@Nullable Throwable cause) {
        for (;;) {
            final Object e = queue.poll();
            if (e == null) {
                break;
            }

            if (e instanceof CloseEvent) {
                continue;
            }

            if (e instanceof AwaitDemandFuture) {
                if (cause == null) {
                    cause = ClosedStreamException.get();
                }
                ((CompletableFuture<?>) e).completeExceptionally(cause);
                continue;
            }

            try {
                @SuppressWarnings("unchecked")
                final T obj = (T) e;
                onRemoval(obj);
            } finally {
                StreamMessageUtil.closeOrAbort(e, cleanupCause);
            }
        }
    }
}
