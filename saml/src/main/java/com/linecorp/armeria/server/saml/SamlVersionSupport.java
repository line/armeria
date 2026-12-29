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

package com.linecorp.armeria.server.saml;

import java.time.Instant;

import org.joda.time.DateTime;
import org.joda.time.DateTimeUtils;
import org.opensaml.messaging.context.MessageContext;
import org.opensaml.saml.common.SAMLObject;
import org.opensaml.saml.saml2.core.Audience;
import org.opensaml.saml.saml2.core.AuthnContextClassRef;
import org.opensaml.saml.saml2.metadata.NameIDFormat;

import com.linecorp.armeria.common.annotation.Nullable;

final class SamlVersionSupport {

    @SuppressWarnings("unchecked")
    static <T extends SAMLObject> MessageContext<T> newMessageContext(SAMLObject message) {
        final MessageContext<T> context = new MessageContext<>();
        context.setMessage((T) message);
        return context;
    }

    static <T> T message(MessageContext<T> context, Class<T> type) {
        return context.getMessage();
    }

    static Instant now() {
        return Instant.ofEpochMilli(DateTimeUtils.currentTimeMillis());
    }

    static DateTime toSamlTime(Instant instant) {
        return new DateTime(instant.toEpochMilli());
    }

    static long toEpochMilli(DateTime time) {
        return time.getMillis();
    }

    static boolean isAfter(Instant instant, @Nullable DateTime time) {
        return toSamlTime(instant).isAfter(time);
    }

    static String audienceUri(Audience audience) {
        return audience.getAudienceURI();
    }

    static void setAudienceUri(Audience audience, String uri) {
        audience.setAudienceURI(uri);
    }

    static void setAuthnContextUri(AuthnContextClassRef authnContext, String uri) {
        authnContext.setAuthnContextClassRef(uri);
    }

    static void setNameIdFormatUri(NameIDFormat nameIdFormat, String uri) {
        nameIdFormat.setFormat(uri);
    }

    private SamlVersionSupport() {}
}
