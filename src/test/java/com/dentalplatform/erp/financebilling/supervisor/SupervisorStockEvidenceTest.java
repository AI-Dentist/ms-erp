package com.dentalplatform.erp.financebilling.infrastructure.external;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.StockReadPort;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.StockSnapshot;
import okhttp3.Authenticator;
import okhttp3.Credentials;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.io.IOException;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static okhttp3.Protocol.HTTP_1_1;
import static org.assertj.core.api.Assertions.assertThat;

class SupervisorStockEvidenceTest {
    private static final String ORIGIN = "https://stock.invalid";
    private static final String TOKEN_URL = "https://id.invalid/realm/token";
    private static final String STOCK_URL = ORIGIN + "/api/agendamiento/internal/supervisor/stock-shortages";
    private static final String CLIENT_ID = "synthetic-supervisor";
    private static final String SECRET = "fake+:/ secret";
    private static final String BASIC = Credentials.basic(CLIENT_ID, "fake%2B%3A%2F+secret");
    private static final String TOKEN = """
            {"access_token":"synthetic.machine.one","token_type":"Bearer","expires_in":60}
            """;
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void springProvidesAnUnavailablePortByDefault() {
        new ApplicationContextRunner().withUserConfiguration(SupervisorStockHttpAdapter.class).run(context -> {
            assertThat(context).hasSingleBean(StockReadPort.class);
            assertThat(context.getBean(StockReadPort.class).readShortages(NOW)).isEmpty();
        });
    }

    @Test
    void usesOnlyTheMachineIdentityAndReadsFreshEvidenceWithoutCachingOrFallback() {
        var transport = new Transport().json(TOKEN).json("{\"shortageCount\":0}")
                .json(TOKEN.replace("one", "two")).json("{\"shortageCount\":9223372036854775807}")
                .json(TOKEN.replace("one", "three")).status(503);
        var jwt = Jwt.withTokenValue("synthetic.inbound.admin")
                .header("alg", "RS256").subject("synthetic-user").build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, List.of()));
        try {
            var port = transport.adapter();
            assertThat(port.readShortages(NOW)).contains(new StockSnapshot(0));
            assertThat(port.readShortages(NOW)).contains(new StockSnapshot(Long.MAX_VALUE));
            assertThat(port.readShortages(NOW)).isEmpty();
        } finally {
            SecurityContextHolder.clearContext();
        }
        assertThat(transport.requests).extracting(r -> r.url().toString())
                .containsExactly(TOKEN_URL, STOCK_URL, TOKEN_URL, STOCK_URL, TOKEN_URL, STOCK_URL);
        assertThat(transport.requests).extracting(Request::method)
                .containsExactly("POST", "GET", "POST", "GET", "POST", "GET");
        assertThat(transport.requests).extracting(r -> r.headers("Authorization"))
                .containsExactly(List.of(BASIC), List.of("Bearer synthetic.machine.one"),
                        List.of(BASIC), List.of("Bearer synthetic.machine.two"),
                        List.of(BASIC), List.of("Bearer synthetic.machine.three"));
        assertThat(transport.requests).extracting(r -> r.header("Accept"))
                .containsOnly("application/json");
        assertThat(transport.requests).allSatisfy(r -> {
            assertThat(r.cacheControl().noCache()).isTrue();
            assertThat(r.cacheControl().noStore()).isTrue();
        });
        assertThat(transport.bodies).containsExactly("grant_type=client_credentials", "",
                "grant_type=client_credentials", "", "grant_type=client_credentials", "");
        assertThat(transport.requests.getFirst().body().contentType().toString())
                .startsWith("application/x-www-form-urlencoded");
        assertThat(transport.responses).isEmpty();
    }

    @Test
    void productionTransportPolicyIsBoundedAndDoesNotRedirectOrAuthenticateOnChallenges() {
        var transport = new Transport().json(TOKEN).json("{\"shortageCount\":7}");
        assertThat(transport.adapter().readShortages(NOW)).contains(new StockSnapshot(7));
        var client = transport.client;
        assertThat(client.followRedirects()).isFalse();
        assertThat(client.followSslRedirects()).isFalse();
        assertThat(client.retryOnConnectionFailure()).isFalse();
        assertThat(client.connectTimeoutMillis()).isEqualTo(1000);
        assertThat(client.readTimeoutMillis()).isEqualTo(2000);
        assertThat(client.writeTimeoutMillis()).isEqualTo(2000);
        assertThat(client.callTimeoutMillis()).isEqualTo(3000);
        assertThat(client.cache()).isNull();
        assertThat(client.proxy()).isEqualTo(Proxy.NO_PROXY);
        assertThat(client.authenticator()).isSameAs(Authenticator.NONE);
        assertThat(client.proxyAuthenticator()).isSameAs(Authenticator.NONE);
    }

    @Test
    void disabledOrIncompleteConfigurationDoesNotMakeRequests() {
        var transport = new Transport();
        assertThat(transport.adapter("false", ORIGIN, TOKEN_URL, CLIENT_ID, SECRET).readShortages(NOW)).isEmpty();
        assertThat(transport.adapter("invalid", ORIGIN, TOKEN_URL, CLIENT_ID, SECRET).readShortages(NOW)).isEmpty();
        assertThat(transport.adapter("true", "", TOKEN_URL, CLIENT_ID, SECRET).readShortages(NOW)).isEmpty();
        assertThat(transport.adapter("true", ORIGIN, "", CLIENT_ID, SECRET).readShortages(NOW)).isEmpty();
        assertThat(transport.adapter("true", ORIGIN, TOKEN_URL, "", SECRET).readShortages(NOW)).isEmpty();
        assertThat(transport.adapter("true", ORIGIN, TOKEN_URL, CLIENT_ID, " ").readShortages(NOW)).isEmpty();
        assertThat(transport.requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://target.invalid", "//target.invalid", "https://user@target.invalid",
            "https://target.invalid?x=1", "https://target.invalid#x", "https://target.invalid/api", "https:///"})
    void rejectsUnsafeOrAmbiguousStockOrigins(String origin) {
        var transport = new Transport();
        assertThat(transport.adapter("true", origin, TOKEN_URL, CLIENT_ID, SECRET).readShortages(NOW)).isEmpty();
        assertThat(transport.requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://id.invalid/token", "https://user@id.invalid/token",
            "https://id.invalid/token?to=other", "https://id.invalid/token#other", "https://id.invalid"})
    void rejectsUnsafeOrIncompleteTokenEndpoints(String url) {
        var transport = new Transport();
        assertThat(transport.adapter("true", ORIGIN, url, CLIENT_ID, SECRET).readShortages(NOW)).isEmpty();
        assertThat(transport.requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {201, 204, 302, 307, 401, 403, 429, 503})
    void rejectsNonOkResponsesAtEitherHopWithoutFollowingLocation(int code) {
        var tokenFailure = new Transport().status(code);
        assertThat(tokenFailure.adapter().readShortages(NOW)).isEmpty();
        assertThat(tokenFailure.requests).extracting(r -> r.url().toString()).containsExactly(TOKEN_URL);
        var stockFailure = new Transport().json(TOKEN).status(code);
        assertThat(stockFailure.adapter().readShortages(NOW)).isEmpty();
        assertThat(stockFailure.requests).extracting(r -> r.url().toString()).containsExactly(TOKEN_URL, STOCK_URL);
    }

    @Test
    void handlesTransportFailuresAtEitherHop() {
        var tokenFailure = new Transport().fail(new SocketTimeoutException());
        assertThat(tokenFailure.adapter().readShortages(NOW)).isEmpty();
        assertThat(tokenFailure.requests).extracting(r -> r.url().toString()).containsExactly(TOKEN_URL);
        var stockFailure = new Transport().json(TOKEN).fail(new IOException());
        assertThat(stockFailure.adapter().readShortages(NOW)).isEmpty();
        assertThat(stockFailure.requests).extracting(r -> r.url().toString()).containsExactly(TOKEN_URL, STOCK_URL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not JSON", "{}", "{\"access_token\":3,\"token_type\":\"Bearer\"}",
            "{\"access_token\":\"bad token\",\"token_type\":\"Bearer\"}",
            "{\"access_token\":\"abc\",\"token_type\":\"Basic\"}",
            "{\"access_token\":\"abc\",\"token_type\":\"Bearer\",\"access_token\":\"def\"}",
            "{\"access_token\":\"abc\",\"token_type\":\"Bearer\"} {}"})
    void invalidTokenStopsBeforeStockRequest(String body) {
        var transport = new Transport().json(body);
        assertThat(transport.adapter().readShortages(NOW)).isEmpty();
        assertThat(transport.requests).extracting(r -> r.url().toString()).containsExactly(TOKEN_URL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not JSON", "{}", "[]", "null", "{\"shortageCount\":-1}",
            "{\"shortageCount\":1.0}", "{\"shortageCount\":1.5}", "{\"shortageCount\":1e0}",
            "{\"shortageCount\":\"1\"}", "{\"shortageCount\":null}", "{\"shortageCount\":true}",
            "{\"shortageCount\":9223372036854775808}", "{\"shortageCount\":1,\"other\":0}",
            "{\"shortageCount\":1,\"shortageCount\":2}", "{\"shortageCount\":1} {}"})
    void invalidEvidenceIsUnavailable(String body) {
        var transport = new Transport().json(TOKEN).json(body);
        assertThat(transport.adapter().readShortages(NOW)).isEmpty();
        assertThat(transport.requests).extracting(r -> r.url().toString()).containsExactly(TOKEN_URL, STOCK_URL);
    }

    @Test
    void rejectsOversizedAndNonJsonResponsesAtEitherHop() {
        for (Transport tokenFailure : List.of(new Transport().reply(200, "text/plain", TOKEN),
                new Transport().json(TOKEN + " ".repeat(16 * 1024)))) {
            assertThat(tokenFailure.adapter().readShortages(NOW)).isEmpty();
            assertThat(tokenFailure.requests).extracting(r -> r.url().toString()).containsExactly(TOKEN_URL);
        }
        String stock = "{\"shortageCount\":1}";
        for (Transport stockFailure : List.of(new Transport().json(TOKEN).reply(200, "text/plain", stock),
                new Transport().json(TOKEN).json(stock + " ".repeat(1024)))) {
            assertThat(stockFailure.adapter().readShortages(NOW)).isEmpty();
            assertThat(stockFailure.requests).extracting(r -> r.url().toString()).containsExactly(TOKEN_URL, STOCK_URL);
        }
    }

    private static final class Transport {
        private final ArrayDeque<Reply> responses = new ArrayDeque<>();
        private final List<Request> requests = new ArrayList<>();
        private final List<String> bodies = new ArrayList<>();
        private OkHttpClient client;

        Transport json(String body) { return reply(200, "application/json; charset=utf-8", body); }
        Transport status(int code) { return reply(code, "application/json", TOKEN); }

        Transport reply(int code, String contentType, String body) {
            responses.add(request -> new Response.Builder().request(request).protocol(HTTP_1_1)
                    .message("synthetic").code(code).header("Location", "https://redirect.invalid/follow")
                    .body(ResponseBody.create(body, MediaType.get(contentType))).build());
            return this;
        }

        Transport fail(IOException failure) {
            responses.add(request -> { throw failure; });
            return this;
        }

        StockReadPort adapter() { return adapter("true", ORIGIN, TOKEN_URL, CLIENT_ID, SECRET); }

        StockReadPort adapter(String enabled, String origin, String tokenUrl, String clientId, String secret) {
            client = SupervisorStockHttpAdapter.transport().addInterceptor(chain -> {
                var request = chain.request();
                requests.add(request);
                var body = new Buffer();
                if (request.body() != null) {
                    request.body().writeTo(body);
                }
                bodies.add(body.readUtf8());
                return responses.remove().respond(request);
            }).build();
            return new SupervisorStockHttpAdapter(enabled, origin, tokenUrl, clientId, secret, client);
        }
    }

    private interface Reply { Response respond(Request request) throws IOException; }
}
