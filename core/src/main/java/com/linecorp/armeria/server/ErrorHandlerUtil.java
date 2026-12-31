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

package com.linecorp.armeria.server;

import static com.google.common.base.MoreObjects.firstNonNull;

import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.ResponseCompleteException;
import com.linecorp.armeria.common.util.SafeCloseable;

final class ErrorHandlerUtil {

    private ErrorHandlerUtil() {}

    static HttpResponse failedResponse(HttpRequest req, Throwable cause) {
        // No need to consume further since the response is ready.
        if (cause instanceof HttpResponseException || cause instanceof HttpStatusException) {
            req.abort(ResponseCompleteException.get());
        } else {
            req.abort(cause);
        }
        return HttpResponse.ofFailure(cause);
    }

    static HttpResponse handleException(ServiceRequestContext ctx, Throwable cause) {
        ctx.logBuilder().responseCause(cause);
        try (SafeCloseable ignored = ctx.push()) {
            final HttpResponse res = ctx.config().errorHandler().onServiceException(ctx, cause);
            assert res != null;
            return res;
        }
    }

    static AggregatedHttpResponse renderStatus(ServiceRequestContext ctx,
                                               RequestHeaders headers,
                                               HttpStatusException cause) {
        final HttpStatus status = cause.httpStatus();
        final Throwable cause0 = firstNonNull(cause.getCause(), cause);
        final AggregatedHttpResponse res = ctx.config()
                                              .errorHandler()
                                              .renderStatus(ctx, headers, status, null, cause0);
        assert res != null;
        return res;
    }
}
