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

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.linecorp.armeria.common.AggregatedHttpRequest;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.AggregationOptions;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpHeaders;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.ResponseHeaders;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;

/**
 * The aggregated content must not carry the END_STREAM flag of the frame it arrived in. See
 * {@link HttpMessageAggregator} for why.
 */
class HttpMessageAggregatorEndOfStreamTest {

    private static final RequestHeaders POST = RequestHeaders.of(HttpMethod.POST, "/");

    @Test
    void singleDataFrameRequest() {
        final AggregatedHttpRequest agg =
                HttpRequest.of(POST, HttpData.ofUtf8("payload").withEndOfStream()).aggregate().join();
        assertThat(agg.content().isEndOfStream()).isFalse();
        assertThat(agg.contentUtf8()).isEqualTo("payload");
    }

    @Test
    void dataAndTrailersRequest() {
        final AggregatedHttpRequest agg =
                HttpRequest.of(POST, HttpData.ofUtf8("payload").withEndOfStream(),
                               HttpHeaders.of("trailer", "t")).aggregate().join();
        assertThat(agg.content().isEndOfStream()).isFalse();
        assertThat(agg.trailers().get("trailer")).isEqualTo("t");
    }

    @Test
    void dataAndEmptyEndOfStreamRequest() {
        final AggregatedHttpRequest agg =
                HttpRequest.of(POST, HttpData.ofUtf8("payload"), HttpData.empty().withEndOfStream())
                           .aggregate().join();
        assertThat(agg.content().isEndOfStream()).isFalse();
        assertThat(agg.contentUtf8()).isEqualTo("payload");
    }

    @Test
    void emptyThenEndOfStreamDataRequest() {
        final AggregatedHttpRequest agg =
                HttpRequest.of(POST, HttpData.empty(), HttpData.ofUtf8("payload").withEndOfStream())
                           .aggregate().join();
        assertThat(agg.content().isEndOfStream()).isFalse();
        assertThat(agg.contentUtf8()).isEqualTo("payload");
    }

    @Test
    void singleDataFrameResponse() {
        final AggregatedHttpResponse agg =
                HttpResponse.of(ResponseHeaders.of(HttpStatus.OK),
                                HttpData.ofUtf8("body").withEndOfStream()).aggregate().join();
        assertThat(agg.content().isEndOfStream()).isFalse();
        assertThat(agg.contentUtf8()).isEqualTo("body");
    }

    @Test
    void endOfStreamDataAndTrailersResponse() {
        final AggregatedHttpResponse agg =
                HttpResponse.of(ResponseHeaders.of(HttpStatus.OK),
                                HttpData.ofUtf8("body").withEndOfStream(),
                                HttpHeaders.of("trailer", "t")).aggregate().join();
        assertThat(agg.content().isEndOfStream()).isFalse();
        assertThat(agg.contentUtf8()).isEqualTo("body");
        assertThat(agg.trailers().get("trailer")).isEqualTo("t");
    }

    @Test
    void pooledSingleDataFrameRequest() {
        final ByteBuf buf = ByteBufAllocator.DEFAULT.buffer();
        buf.writeCharSequence("payload", StandardCharsets.US_ASCII);
        final AggregatedHttpRequest agg =
                HttpRequest.of(POST, HttpData.wrap(buf).withEndOfStream())
                           .aggregate(AggregationOptions.usePooledObjects(ByteBufAllocator.DEFAULT))
                           .join();
        final HttpData content = agg.content();
        assertThat(content.isEndOfStream()).isFalse();
        assertThat(content.isPooled()).isTrue();
        content.close();
        assertThat(buf.refCnt()).isZero();
    }

    @Test
    void contentWithoutEndOfStreamIsReturnedAsIs() {
        final HttpData data = HttpData.ofUtf8("payload");
        assertThat(HttpRequest.of(POST, data).aggregate().join().content()).isSameAs(data);
    }
}
