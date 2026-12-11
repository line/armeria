/*
 * Copyright 2026 LINE Corporation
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

package com.linecorp.armeria.common.loadbalancer;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.ToIntBiFunction;

import com.google.common.base.MoreObjects;
import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.common.annotation.Nullable;

final class P2CLeastRequestLoadBalancer<T, C> implements LoadBalancer<T, C> {

    private final List<T> candidates;
    private final ToIntBiFunction<? super C, ? super T> numActiveRequest;

    P2CLeastRequestLoadBalancer(Iterable<? extends T> candidates,
                                ToIntBiFunction<? super C, ? super T> numActiveRequest) {
        this.candidates = ImmutableList.copyOf(candidates);
        this.numActiveRequest = numActiveRequest;
    }

    @Nullable
    @Override
    public T pick(C context) {
        final int size = candidates.size();
        if (size == 0) {
            return null;
        }
        if (size == 1) {
            return candidates.get(0);
        }

        final int index1 = ThreadLocalRandom.current().nextInt(size);
        int index2;
        do {
            index2 = ThreadLocalRandom.current().nextInt(size);
        } while (index1 == index2);

        final T candidate1 = candidates.get(index1);
        final T candidate2 = candidates.get(index2);
        final int numActiveRequest1 = numActiveRequest.applyAsInt(context, candidate1);
        final int numActiveRequest2 = numActiveRequest.applyAsInt(context, candidate2);
        return numActiveRequest1 <= numActiveRequest2 ? candidate1 : candidate2;
    }

    @Override
    public String toString() {
        return MoreObjects.toStringHelper(this)
                .add("numActiveRequest", numActiveRequest)
                .add("candidates", candidates)
                .toString();
    }
}
