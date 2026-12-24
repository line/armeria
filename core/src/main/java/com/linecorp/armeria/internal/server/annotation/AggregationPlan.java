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

package com.linecorp.armeria.internal.server.annotation;

import static com.linecorp.armeria.internal.server.annotation.AggregationPlan.AggregationRequirement.STREAMING_MULTIPART;
import static com.linecorp.armeria.internal.server.annotation.AggregationPlan.AggregationType.AGGREGATE;
import static com.linecorp.armeria.internal.server.annotation.AggregationPlan.AggregationType.MULTIPART;
import static com.linecorp.armeria.internal.server.annotation.AggregationPlan.AggregationType.NONE;
import static com.linecorp.armeria.internal.server.annotation.AggregationPlan.AggregationType.OPTIONAL_MULTIPART;
import static com.linecorp.armeria.internal.server.annotation.AggregationPlan.AggregationType.STREAM;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;

final class AggregationPlan {

    enum AggregationType {
        NONE,
        AGGREGATE,
        MULTIPART,
        OPTIONAL_MULTIPART,
        STREAM,
        CONFLICT;

        AggregationType merge(AggregationType other) {
            if (other == NONE) {
                return this;
            }
            if (this == NONE || this == OPTIONAL_MULTIPART) {
                return other;
            }
            if (other == OPTIONAL_MULTIPART || (this == other && this != STREAM)) {
                return this;
            }
            return CONFLICT;
        }
    }

    enum AggregationRequirement {
        RAW_BODY(headers -> true, AGGREGATE),
        FORM_DATA(headers -> hasContentType(headers, MediaType.FORM_DATA), AGGREGATE),
        MULTIPART_FORM(headers -> hasContentType(headers, MediaType.MULTIPART_FORM_DATA), MULTIPART),
        OPTIONAL_MULTIPART_FORM(headers -> hasContentType(headers, MediaType.MULTIPART_FORM_DATA),
                                OPTIONAL_MULTIPART),
        STREAMING_MULTIPART(headers -> hasContentType(headers, MediaType.MULTIPART_FORM_DATA), STREAM);

        private final Predicate<RequestHeaders> condition;
        private final AggregationType aggregationType;

        AggregationRequirement(Predicate<RequestHeaders> condition, AggregationType aggregationType) {
            this.condition = condition;
            this.aggregationType = aggregationType;
        }

        AggregationType evaluate(RequestHeaders headers) {
            return condition.test(headers) ? aggregationType : NONE;
        }

        private static boolean hasContentType(RequestHeaders headers, MediaType expected) {
            final MediaType contentType = headers.contentType();
            return contentType != null && contentType.belongsTo(expected);
        }
    }

    static AggregationPlan from(List<AnnotatedValueResolver> allResolvers) {
        final List<AggregationRequirement> requirements = new ArrayList<>();
        for (AnnotatedValueResolver resolver : allResolvers) {
            for (AggregationRequirement requirement : resolver.aggregationRequirements()) {
                if (requirement == STREAMING_MULTIPART || !requirements.contains(requirement)) {
                    requirements.add(requirement);
                }
            }
        }
        return new AggregationPlan(requirements);
    }

    private final List<AggregationRequirement> requirements;

    private AggregationPlan(List<AggregationRequirement> requirements) {
        this.requirements = requirements;
    }

    AggregationType aggregationType(RequestHeaders headers) {
        AggregationType type = NONE;
        for (int i = 0; i < requirements.size(); i++) {
            type = type.merge(requirements.get(i).evaluate(headers));
        }
        if (type == OPTIONAL_MULTIPART) {
            return MULTIPART;
        }
        return type == STREAM ? NONE : type;
    }
}
