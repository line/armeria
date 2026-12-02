/*
 * Copyright 2021 LINE Corporation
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

package com.linecorp.armeria.internal.logging;

import static com.linecorp.armeria.internal.logging.ContentPreviewingUtil.setUpRequestContentPreviewer;
import static com.linecorp.armeria.internal.logging.ContentPreviewingUtil.setUpResponseContentPreviewer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import com.linecorp.armeria.common.AggregatedHttpRequest;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpRequestWriter;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.logging.ContentPreviewer;
import com.linecorp.armeria.common.logging.ContentPreviewerFactory;
import com.linecorp.armeria.common.logging.RequestLog;
import com.linecorp.armeria.common.logging.RequestLogProperty;
import com.linecorp.armeria.common.util.Functions;
import com.linecorp.armeria.server.ServiceRequestContext;

class ContentPreviewingUtilTest {

    private final ContentPreviewer requestPreviewer = mock(ContentPreviewer.class);
    private final ContentPreviewer responsePreviewer = mock(ContentPreviewer.class);

    private static void assertStoppedBeforeCollecting(ContentPreviewer previewer) {
        // The previewer was enabled at setup and checked again before collecting data.
        verify(previewer, atLeast(2)).isDisabled();
        verify(previewer, never()).onData(any());
        verify(previewer, never()).produce();
    }

    private static void assertBodiesUnchanged(ContentPreviewerFactory factory) {
        final HttpRequest req = HttpRequest.of(RequestHeaders.of(HttpMethod.POST, "/"),
                                               HttpData.ofUtf8("request"));
        final ServiceRequestContext ctx = ServiceRequestContext.of(req);
        final HttpRequest previewingReq = setUpRequestContentPreviewer(ctx, req, factory, Functions.second());
        final AggregatedHttpRequest aggregatedReq = previewingReq.aggregate().join();
        final HttpResponse previewingRes = setUpResponseContentPreviewer(factory, ctx,
                                                                         HttpResponse.of("response"),
                                                                         Functions.second());
        final AggregatedHttpResponse aggregatedRes = previewingRes.aggregate().join();
        ctx.logBuilder().endRequest();
        ctx.logBuilder().endResponse();

        assertThat(aggregatedReq.contentUtf8()).isEqualTo("request");
        assertThat(aggregatedRes.contentUtf8()).isEqualTo("response");
        final RequestLog log = ctx.log().whenComplete().join();
        assertThat(log.requestContentPreview()).isNull();
        assertThat(log.responseContentPreview()).isNull();
    }

    @Test
    void abortedRequestShouldAlsoBeCompleted() {
        final HttpRequestWriter req = HttpRequest.streaming(RequestHeaders.builder(HttpMethod.POST, "/")
                                                                          .contentType(MediaType.PLAIN_TEXT)
                                                                          .build());
        req.write(HttpData.ofUtf8("Armeria"));
        req.abort(new RuntimeException());
        final ServiceRequestContext ctx = ServiceRequestContext.of(req);

        final HttpRequest filteredReq = setUpRequestContentPreviewer(ctx, req,
                                                                     ContentPreviewerFactory.text(1024),
                                                                     Functions.second());
        assertThat(ctx.logBuilder().isDeferred(RequestLogProperty.REQUEST_CONTENT_PREVIEW)).isTrue();

        try {
            filteredReq.aggregate().join();
            fail("aborted request should fail aggregate().join()");
        } catch (Exception e) {
            // ignored
        }

        ctx.logBuilder().endRequest();
        ctx.logBuilder().endResponse();

        final RequestLog log = ctx.log().whenComplete().join();
        assertThat(log.requestContentPreview()).isEmpty();
    }

    @Test
    void factoryFailureDoesNotAffectContent() {
        final ContentPreviewerFactory factory = mock(ContentPreviewerFactory.class);
        final IllegalStateException cause = new IllegalStateException("factory failed");
        when(factory.requestContentPreviewer(any(), any())).thenThrow(cause);
        when(factory.responseContentPreviewer(any(), any())).thenThrow(cause);

        assertBodiesUnchanged(factory);
    }

    @Test
    void previewerBecomesDisabled() {
        when(requestPreviewer.isDisabled()).thenReturn(false, true);
        when(responsePreviewer.isDisabled()).thenReturn(false, true);

        assertBodiesUnchanged(previewerFactory());

        assertStoppedBeforeCollecting(requestPreviewer);
        assertStoppedBeforeCollecting(responsePreviewer);
    }

    @Test
    void checkingDisabledFails() {
        final IllegalStateException cause = new IllegalStateException("isDisabled failed");
        when(requestPreviewer.isDisabled()).thenReturn(false).thenThrow(cause);
        when(responsePreviewer.isDisabled()).thenReturn(false).thenThrow(cause);

        assertBodiesUnchanged(previewerFactory());

        assertStoppedBeforeCollecting(requestPreviewer);
        assertStoppedBeforeCollecting(responsePreviewer);
    }

    @Test
    void collectingDataFails() {
        final IllegalStateException cause = new IllegalStateException("onData failed");
        doThrow(cause).when(requestPreviewer).onData(any());
        doThrow(cause).when(responsePreviewer).onData(any());

        assertBodiesUnchanged(previewerFactory());

        verify(requestPreviewer, never()).produce();
        verify(responsePreviewer, never()).produce();
    }

    @Test
    void producingPreviewFails() {
        final IllegalStateException cause = new IllegalStateException("produce failed");
        when(requestPreviewer.produce()).thenThrow(cause);
        when(responsePreviewer.produce()).thenThrow(cause);

        assertBodiesUnchanged(previewerFactory());
    }

    private ContentPreviewerFactory previewerFactory() {
        final ContentPreviewerFactory factory = mock(ContentPreviewerFactory.class);
        when(factory.requestContentPreviewer(any(), any())).thenReturn(requestPreviewer);
        when(factory.responseContentPreviewer(any(), any())).thenReturn(responsePreviewer);
        return factory;
    }
}
