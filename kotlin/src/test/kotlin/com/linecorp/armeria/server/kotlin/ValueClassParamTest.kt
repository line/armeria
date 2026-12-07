/*
 * Copyright 2026 LY Corporation
 *
 * LY Corporation licenses this file to you under the Apache License,
 * version 2.0 (the "License"). You may not use this file except in compliance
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

package com.linecorp.armeria.server.kotlin

import com.linecorp.armeria.common.HttpStatus
import com.linecorp.armeria.common.QueryParams
import com.linecorp.armeria.server.ServerBuilder
import com.linecorp.armeria.server.annotation.Default
import com.linecorp.armeria.server.annotation.Get
import com.linecorp.armeria.server.annotation.Param
import com.linecorp.armeria.server.annotation.RequestObject
import com.linecorp.armeria.testing.junit5.server.ServerExtension
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

class ValueClassParamTest {
    @ParameterizedTest
    @CsvSource(
        "/suspend-query, missing",
        "/suspend-query?id=7, 7",
        "/suspend-query?id=, missing",
        "/query, missing",
        "/query?id=7, 7",
        "/path/7, 7",
        "/default, 8",
        "/default?id=7, 7",
        "/required?id=7, 7",
        "/list?id=7&id=8, 7|8",
    )
    fun shouldBindValueClassParams(
        path: String,
        expected: String,
    ) {
        val response = server.blockingWebClient().get(path)
        assertThat(response.status()).isEqualTo(HttpStatus.OK)
        assertThat(response.contentUtf8()).isEqualTo(expected)
    }

    @ParameterizedTest
    @ValueSource(strings = ["/multiple", "/bean"])
    fun shouldBindMultipleValueClassParams(path: String) {
        val client = server.blockingWebClient()
        val sequence = "4294967296"
        val requestId = "123e4567-e89b-12d3-a456-426614174000"

        val allParams = QueryParams.of("enabled", "true", "requestId", requestId, "sequence", sequence)
        with(client.get(path, allParams)) {
            assertThat(status()).isEqualTo(HttpStatus.OK)
            assertThat(contentUtf8()).isEqualTo("$sequence|$requestId|true")
        }

        val partialParams = QueryParams.of("sequence", sequence, "enabled", "false")
        with(client.get(path, partialParams)) {
            assertThat(status()).isEqualTo(HttpStatus.OK)
            assertThat(contentUtf8()).isEqualTo("$sequence|missing|false")
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/suspend-query?id=not-an-int",
            "/suspend-query?id=0",
            "/required",
            "/multiple?enabled=true&requestId=not-a-uuid&sequence=4294967296",
            "/bean?enabled=true&requestId=not-a-uuid&sequence=4294967296",
        ],
    )
    fun shouldRejectInvalidValueClassParams(path: String) {
        val response = server.blockingWebClient().get(path)
        assertThat(response.status()).isEqualTo(HttpStatus.BAD_REQUEST)
    }

    @JvmInline
    value class Id(
        val value: Int,
    ) {
        init {
            require(value > 0)
        }
    }

    @JvmInline
    value class SequenceNumber(
        val value: Long,
    )

    @JvmInline
    value class RequestId(
        val value: UUID?,
    )

    @JvmInline
    value class Enabled(
        val value: Boolean,
    )

    private class RequestBean {
        @field:Param("sequence")
        var sequence: SequenceNumber? = null

        @field:Param("requestId")
        var requestId: RequestId? = null

        var enabled: Enabled? = null
            private set

        fun bindEnabled(
            @Param("enabled") enabled: Enabled?,
        ) {
            this.enabled = enabled
        }
    }

    private class Service {
        @Get("/suspend-query")
        suspend fun suspendQuery(
            @Param("id") id: Id?,
        ) = id?.value?.toString() ?: "missing"

        @Get("/query")
        fun query(
            @Param("id") id: Id?,
        ) = id?.value?.toString() ?: "missing"

        @Get("/path/{id}")
        fun path(
            @Param("id") id: Id?,
        ) = id?.value?.toString() ?: "missing"

        @Get("/default")
        suspend fun defaultValue(
            @Param("id") @Default("8") id: Id?,
        ) = id?.value?.toString() ?: "missing"

        @Get("/required")
        suspend fun required(
            @Param("id") id: Id,
        ) = id.value.toString()

        @Get("/list")
        fun list(
            @Param("id") ids: List<Id>,
        ) = ids.joinToString("|") { it.value.toString() }

        @Get("/multiple")
        suspend fun multiple(
            @Param("sequence") sequence: SequenceNumber?,
            @Param("requestId") requestId: RequestId?,
            @Param("enabled") enabled: Enabled?,
        ) = formatParams(sequence, requestId, enabled)

        @Get("/bean")
        fun bean(
            @RequestObject bean: RequestBean,
        ) = formatParams(bean.sequence, bean.requestId, bean.enabled)

        private fun formatParams(
            sequence: SequenceNumber?,
            requestId: RequestId?,
            enabled: Enabled?,
        ): String {
            val requestIdValue = requestId?.let { it.value.toString() } ?: "missing"
            return "${sequence?.value}|$requestIdValue|${enabled?.value}"
        }
    }

    companion object {
        @RegisterExtension
        val server: ServerExtension =
            object : ServerExtension() {
                override fun configure(sb: ServerBuilder) {
                    sb.annotatedService(Service())
                }
            }
    }
}
