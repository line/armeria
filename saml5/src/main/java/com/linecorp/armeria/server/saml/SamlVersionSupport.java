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

import org.opensaml.messaging.context.MessageContext;
import org.opensaml.saml.common.SAMLObject;
import org.opensaml.saml.saml2.core.Audience;
import org.opensaml.saml.saml2.core.AuthnContextClassRef;
import org.opensaml.saml.saml2.metadata.NameIDFormat;

final class SamlVersionSupport {

    static MessageContext newMessageContext(SAMLObject message) {
        final MessageContext context = new MessageContext();
        context.setMessage(message);
        return context;
    }

    static <T> T message(MessageContext context, Class<T> type) {
        return context.ensureMessage(type);
    }

    static Instant now() {
        return Instant.now();
    }

    static Instant toSamlTime(Instant instant) {
        return instant;
    }

    static long toEpochMilli(Instant time) {
        return time.toEpochMilli();
    }

    static boolean isAfter(Instant instant, Instant time) {
        return instant.isAfter(time);
    }

    static String audienceUri(Audience audience) {
        return audience.getURI();
    }

    static void setAudienceUri(Audience audience, String uri) {
        audience.setURI(uri);
    }

    static void setAuthnContextUri(AuthnContextClassRef authnContext, String uri) {
        authnContext.setURI(uri);
    }

    static void setNameIdFormatUri(NameIDFormat nameIdFormat, String uri) {
        nameIdFormat.setURI(uri);
    }

    private SamlVersionSupport() {}
}
