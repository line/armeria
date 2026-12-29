/*
 * Copyright 2020 LINE Corporation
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

package com.linecorp.armeria.client.cookie;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.linecorp.armeria.common.Cookie;
import com.linecorp.armeria.common.CookieBuilder;
import com.linecorp.armeria.common.Cookies;

class DefaultCookieJarTest {

    @Test
    void ensureDomainAndPath() {
        final DefaultCookieJar cookieJar = new DefaultCookieJar();
        final Cookie cookie = Cookie.ofSecure("name", "value");
        final CookieBuilder builder = Cookie.secureBuilder("name", "value");

        assertThat(cookieJar.ensureDomainAndPath(cookie, URI.create("http://foo.com")))
                .isEqualTo(builder.domain("foo.com").path("/").build());

        assertThat(cookieJar.ensureDomainAndPath(cookie, URI.create("http://bar.foo.com/")))
                .isEqualTo(builder.domain("bar.foo.com").path("/").build());

        assertThat(cookieJar.ensureDomainAndPath(cookie, URI.create("http://bar.foo.com/a/b")))
                .isEqualTo(builder.domain("bar.foo.com").path("/a").build());

        assertThat(cookieJar.ensureDomainAndPath(cookie, URI.create("http://foo.com/a/b/")))
                .isEqualTo(builder.domain("foo.com").path("/a/b").build());

        // domain and path are unchanged if already set
        assertThat(cookieJar.ensureDomainAndPath(builder.domain("foo.com").path("/a").build(),
                                                 URI.create("http://bar.foo.com/a/b/")))
                .isEqualTo(builder.domain("foo.com").path("/a").build());

        assertThat(cookieJar.ensureDomainAndPath(cookie, URI.create("http://foo.com")).isHostOnly()).isTrue();

        assertThat(cookieJar.ensureDomainAndPath(builder.domain("foo.com").build(),
                                                 URI.create("http://foo.com")).isHostOnly()).isFalse();
    }

    @Test
    void simple() {
        final CookieJar cookieJar = new DefaultCookieJar();
        final URI foo = URI.create("https://foo.com");
        final URI bar = URI.create("https://bar.com");

        cookieJar.set(foo, Cookies.of(Cookie.ofSecure("name1", "value1"), Cookie.ofSecure("name2", "value2")));

        assertThat(cookieJar.get(bar)).isEmpty();
        assertThat(cookieJar.get(foo)).hasSize(2);

        cookieJar.set(bar, Cookies.of(Cookie.ofSecure("name4", "value4"), Cookie.ofSecure("name5", "value5")));

        assertThat(cookieJar.get(bar)).hasSize(2);
        assertThat(cookieJar.get(foo)).hasSize(2).doesNotContainAnyElementsOf(Cookies.of(
                Cookie.secureBuilder("name4", "value4").domain("bar.com").path("/").build(),
                Cookie.secureBuilder("name5", "value5").domain("bar.com").path("/").build()));
    }

    @Test
    void publicSuffix() {
        final DefaultCookieJar cookieJar = new DefaultCookieJar();
        final CookieBuilder builder = Cookie.secureBuilder("name", "value");

        URI uri = URI.create("https://google.com");
        cookieJar.set(uri, Cookies.of(builder.domain("com").build()));
        assertThat(cookieJar.get(uri)).isEmpty();

        uri = URI.create("https://foo.kawasaki.jp");
        cookieJar.set(uri, Cookies.of(builder.domain("kawasaki.jp").build()));
        assertThat(cookieJar.get(uri)).isEmpty();

        uri = URI.create("https://foo.city.kawasaki.jp");
        cookieJar.set(uri, Cookies.of(builder.domain("city.kawasaki.jp").build()));
        assertThat(cookieJar.get(uri)).hasSize(1);

        uri = URI.create("https://xn--12c1fe0br.xn--o3cw4h");
        cookieJar.set(uri, Cookies.of(builder.domain("xn--12c1fe0br.xn--o3cw4h").build()));
        assertThat(cookieJar.get(uri)).isEmpty();
    }

    @Test
    void secure() {
        final CookieJar cookieJar = new DefaultCookieJar();
        final URI fooHttp = URI.create("http://foo.com");
        final URI fooHttps = URI.create("https://foo.com");
        final Cookie secureCookie = Cookie.fromSetCookieHeader("name=value; secure");

        cookieJar.set(fooHttp, Cookies.of(secureCookie));
        assertThat(cookieJar.get(fooHttp)).isEmpty();

        cookieJar.set(fooHttps, Cookies.of(secureCookie));
        assertThat(cookieJar.get(fooHttp)).isEmpty();
        assertThat(cookieJar.get(fooHttps)).hasSize(1);
    }

    @Test
    void customPath() {
        final CookieJar cookieJar = new DefaultCookieJar();
        final Cookie cookie1 = Cookie.fromSetCookieHeader("name=value; path=/bar");
        final Cookie cookie2 = Cookie.fromSetCookieHeader("name=value; path=/boo");

        cookieJar.set(URI.create("http://foo.com"), Cookies.of(cookie1, cookie2));
        assertThat(cookieJar.get(URI.create("http://foo.com"))).isEmpty();
        assertThat(cookieJar.get(URI.create("http://foo.com/bar"))).hasSize(1);
        assertThat(cookieJar.get(URI.create("http://foo.com/bar/baz"))).hasSize(1);
    }

    @Test
    void customDomain() {
        final CookieJar cookieJar = new DefaultCookieJar();
        final Cookie cookie1 = Cookie.fromSetCookieHeader("name1=value1");
        final Cookie cookie2 = Cookie.fromSetCookieHeader("name2=value2; domain=.foo.com");
        final Cookie cookie3 = Cookie.fromSetCookieHeader("name3=value3; domain=foo.com");
        final Cookie cookie4 = Cookie.fromSetCookieHeader("name4=value4; domain=bar.foo.com");
        final Cookie cookie5 = Cookie.fromSetCookieHeader("name5=value5; domain=baz.foo.com");
        final Cookie cookie6 = Cookie.fromSetCookieHeader("name6=value6; domain=baz.bar.foo.com");

        cookieJar.set(URI.create("http://bar.foo.com"),
                      Cookies.of(cookie1, cookie2, cookie3, cookie4, cookie5, cookie6));

        assertThat(cookieJar.get(URI.create("http://baz.foo.com")))
                .hasSize(2)
                .containsAll(Cookies.of(
                        Cookie.secureBuilder("name2", "value2").domain("foo.com").path("/").build(),
                        Cookie.secureBuilder("name3", "value3").domain("foo.com").path("/").build()));

        assertThat(cookieJar.get(URI.create("http://baz.bar.foo.com")))
                .hasSize(3)
                .containsAll(Cookies.of(
                        Cookie.secureBuilder("name2", "value2").domain("foo.com").path("/").build(),
                        Cookie.secureBuilder("name3", "value3").domain("foo.com").path("/").build(),
                        Cookie.secureBuilder("name4", "value4").domain("bar.foo.com").path("/").build()));
    }

    @Test
    void maxAge() {
        final URI foo = URI.create("https://foo.com");
        final CookieJar cookieJar = new DefaultCookieJar();

        cookieJar.set(foo, Cookies.of(Cookie.secureBuilder("name", "value").maxAge(1).build()));
        await().untilAsserted(() -> assertThat(cookieJar.get(foo)).isEmpty());

        cookieJar.set(foo, Cookies.of(Cookie.secureBuilder("name", "value").build()));
        assertThat(cookieJar.get(foo)).hasSize(1);
        cookieJar.set(foo, Cookies.of(Cookie.secureBuilder("name", "value").maxAge(-1).build()));
        assertThat(cookieJar.get(foo)).isEmpty();
    }

    // The jar does not iterate cookies in insertion order, so each cookie takes both roles.
    @ParameterizedTest
    @CsvSource({ "name1, name2", "name2, name1" })
    void expiredCookieDoesNotHideOthers(String expiredName, String validName) {
        final URI foo = URI.create("https://foo.com");
        final CookieJar cookieJar = new DefaultCookieJar();

        cookieJar.set(foo, Cookies.of(Cookie.secureBuilder(expiredName, "value").maxAge(1).build(),
                                      Cookie.ofSecure(validName, "value")),
                      System.currentTimeMillis() - 10_000);

        assertThat(cookieJar.get(foo)).containsExactly(
                Cookie.secureBuilder(validName, "value").domain("foo.com").path("/").build());
    }

    @ParameterizedTest
    @CsvSource({ "name1, name2", "name2, name1" })
    void removedCookieDoesNotHideOthers(String removedName, String validName) {
        final URI foo = URI.create("https://foo.com");
        final CookieJar cookieJar = new DefaultCookieJar();

        cookieJar.set(foo, Cookies.of(Cookie.ofSecure(removedName, "value"),
                                      Cookie.ofSecure(validName, "value")));
        cookieJar.set(foo, Cookies.of(Cookie.secureBuilder(removedName, "value").maxAge(0).build()));

        assertThat(cookieJar.get(foo)).containsExactly(
                Cookie.secureBuilder(validName, "value").domain("foo.com").path("/").build());
    }

    @Test
    void cookiePolicy() {
        final URI foo = URI.create("https://foo.com");

        CookieJar cookieJar = new DefaultCookieJar(CookiePolicy.acceptNone());
        cookieJar.set(foo, Cookies.of(Cookie.ofSecure("name", "value")));
        assertThat(cookieJar.get(foo)).isEmpty();

        cookieJar = new DefaultCookieJar(CookiePolicy.acceptAll());
        cookieJar.set(foo, Cookies.of(Cookie.ofSecure("name", "value")));
        assertThat(cookieJar.get(foo)).hasSize(1);
    }

    @Test
    void cookieState() {
        final CookieJar cookieJar = new DefaultCookieJar();
        final URI foo = URI.create("http://foo.com");
        Cookie cookie = Cookie.ofSecure("name", "value");
        Cookie expectCookie = Cookie.secureBuilder("name", "value").domain("foo.com").path("/").build();

        assertThat(cookieJar.state(cookie)).isEqualTo(CookieState.NON_EXISTENT);

        cookieJar.set(foo, Cookies.of(cookie));
        assertThat(cookieJar.state(expectCookie)).isEqualTo(CookieState.EXISTENT);

        cookie = cookie.toBuilder().maxAge(1).build();
        expectCookie = expectCookie.toBuilder().maxAge(1).build();
        final long currentTimeMillis = System.currentTimeMillis();

        cookieJar.set(foo, Cookies.of(cookie), currentTimeMillis);
        assertThat(cookieJar.state(expectCookie, currentTimeMillis + 1000)).isEqualTo(CookieState.EXISTENT);
        assertThat(cookieJar.state(expectCookie, currentTimeMillis + 1001)).isEqualTo(CookieState.EXPIRED);
    }

    @Test
    void overwrite() {
        final CookieJar cookieJar = new DefaultCookieJar();
        final URI foo = URI.create("https://foo.com");
        cookieJar.set(foo, Cookies.of(Cookie.ofSecure("name", "value1")));
        cookieJar.set(foo, Cookies.of(Cookie.ofSecure("name", "value2")));

        assertThat(cookieJar.get(foo)).hasSize(1).contains(
                Cookie.secureBuilder("name", "value2").domain("foo.com").path("/").build()
        );

        final URI nonHttp = URI.create("foo://foo.com");
        cookieJar.set(nonHttp, Cookies.of(Cookie.ofSecure("name", "value3")));

        assertThat(cookieJar.get(foo)).hasSize(1).contains(
                Cookie.secureBuilder("name", "value2").domain("foo.com").path("/").build()
        );
    }
}
