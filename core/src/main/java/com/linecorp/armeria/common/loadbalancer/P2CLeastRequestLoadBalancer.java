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
import java.util.function.ToIntFunction;

import com.google.common.base.MoreObjects;
import com.google.common.collect.ImmutableList;

import com.linecorp.armeria.common.annotation.Nullable;

final class P2CLeastRequestLoadBalancer<T, C> implements LoadBalancer<T, C> {

    private final List<T> candidates;
    private final ToIntFunction<? super T> numActiveRequest;

    P2CLeastRequestLoadBalancer(Iterable<? extends T> candidates, ToIntFunction<? super T> numActiveRequest) {
        this.candidates = ImmutableList.copyOf(candidates);
        this.numActiveRequest = numActiveRequest;
    }

    @Nullable
    @Override
    public T pick(C context) {
        final int chosen;
        if (candidates.isEmpty()) {
            return null;
        } else if (candidates.size() == 1) {
            chosen = 0;
        } else {
            final int index1 = ThreadLocalRandom.current().nextInt(candidates.size());
            int index2;
            do {
                index2 = ThreadLocalRandom.current().nextInt(candidates.size());
            } while (index1 == index2);

            final int numActiveRequest1 = numActiveRequest.applyAsInt(candidates.get(index1));
            final int numActiveRequest2 = numActiveRequest.applyAsInt(candidates.get(index2));

            if (numActiveRequest1 <= numActiveRequest2) {
                chosen = index1;
            } else {
                chosen = index2;
            }
        }

        return candidates.get(chosen);
    }

    @Override
    public String toString() {
        return MoreObjects.toStringHelper(this)
                .add("numActiveRequest", numActiveRequest)
                .add("candidates", candidates)
                .toString();
    }
}
