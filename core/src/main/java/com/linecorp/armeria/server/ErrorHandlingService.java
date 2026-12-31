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

import static com.linecorp.armeria.server.ErrorHandlerUtil.failedResponse;
import static com.linecorp.armeria.server.ErrorHandlerUtil.handleException;
import static com.linecorp.armeria.server.ErrorHandlerUtil.renderStatus;

import java.util.function.Function;

import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.annotation.UnstableApi;
import com.linecorp.armeria.common.util.Exceptions;

/**
 * Decorates an {@link HttpService} to convert failures into {@link HttpResponse}s using the error
 * handlers configured for the selected service. Outer decorators can then process the error responses.
 * For example, to preview error responses before compression:
 * <pre>{@code
 * service.decorate(ErrorHandlingService.newDecorator())
 *        .decorate(ContentPreviewingService.newDecorator(1024))
 *        .decorate(EncodingService.newDecorator());
 * }</pre>
 *
 * <p>Failures outside this decorator or after the response headers have been sent are still handled
 * by the server. Responses with an error status pass through unchanged.
 *
 * @see ServiceErrorHandler
 * @see ServerErrorHandler
 */
@UnstableApi
public final class ErrorHandlingService extends SimpleDecoratingHttpService {

    /**
     * Returns a decorator that applies the error handlers configured for the selected service.
     */
    public static Function<? super HttpService, ErrorHandlingService> newDecorator() {
        return ErrorHandlingService::new;
    }

    private ErrorHandlingService(HttpService delegate) {
        super(delegate);
    }

    private static HttpResponse recover(ServiceRequestContext ctx, Throwable cause) {
        // The default error handler propagates HttpStatusException and HttpResponseException as failed
        // responses, and custom error handlers may do the same. Recover them here so that outer decorators can
        // process the error responses before they reach the transport layer.
        return handleException(ctx, cause).recover(failure -> {
            final Throwable peeled = Exceptions.peel(failure);
            if (peeled instanceof HttpResponseException) {
                ctx.logBuilder().responseCause(peeled);
                return ((HttpResponseException) peeled).httpResponse();
            }
            if (peeled instanceof HttpStatusException) {
                ctx.logBuilder().responseCause(peeled);
                return renderStatus(ctx, ctx.request().headers(),
                                    (HttpStatusException) peeled).toHttpResponse();
            }
            return HttpResponse.ofFailure(failure);
        });
    }

    @Override
    public HttpResponse serve(ServiceRequestContext ctx, HttpRequest req) {
        HttpResponse res;
        try {
            res = unwrap().serve(ctx, req);
        } catch (Throwable cause) {
            res = failedResponse(req, cause);
        }
        return res.recover(cause -> recover(ctx, cause));
    }
}
