package com.dentalplatform.erp.financebilling.infrastructure.external;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.StockReadPort;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.StockSnapshot;
import okhttp3.CacheControl;
import okhttp3.Credentials;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.time.Instant;
import java.util.Optional;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;

/** Fresh, read-only MS3 evidence using a dedicated OAuth service account, independent of the caller. */
@Component
public final class SupervisorStockHttpAdapter implements StockReadPort {
    private static final String STOCK_PATH = "/api/agendamiento/internal/supervisor/stock-shortages";
    private static final RequestBody GRANT = RequestBody.create("grant_type=client_credentials",
            MediaType.get("application/x-www-form-urlencoded"));
    private static final CacheControl NO_CACHE = new CacheControl.Builder().noCache().noStore().build();
    private static final Pattern BEARER_TOKEN = Pattern.compile("[A-Za-z0-9._~+/\\-]+=*");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final OkHttpClient http;
    private final Request tokenRequest;
    private final HttpUrl stockUrl;

    @Autowired
    public SupervisorStockHttpAdapter(
            @Value("${erp.supervisor.stock.enabled:false}") String enabled,
            @Value("${erp.supervisor.stock.ms3-origin:}") String origin,
            @Value("${erp.supervisor.stock.token-url:}") String tokenUrl,
            @Value("${erp.supervisor.stock.client-id:}") String clientId,
            @Value("${erp.supervisor.stock.client-secret:}") String secret) {
        this(enabled, origin, tokenUrl, clientId, secret, transport().build());
    }

    SupervisorStockHttpAdapter(String enabled, String origin, String tokenUrl, String clientId, String secret,
                               OkHttpClient http) {
        this.http = http;
        var ms3 = httpsUrl(origin, true);
        var issuer = httpsUrl(tokenUrl, false);
        if (!"true".equalsIgnoreCase(enabled) || ms3 == null || issuer == null
                || clientId.isBlank() || secret.isBlank()) {
            tokenRequest = null;
            stockUrl = null;
        } else {
            stockUrl = ms3.newBuilder().encodedPath(STOCK_PATH).build();
            tokenRequest = jsonRequest(issuer)
                    .header("Authorization", Credentials.basic(URLEncoder.encode(clientId, UTF_8),
                            URLEncoder.encode(secret, UTF_8)))
                    .post(GRANT).build();
        }
    }

    static OkHttpClient.Builder transport() {
        return new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectTimeout(1, SECONDS).readTimeout(2, SECONDS).writeTimeout(2, SECONDS).callTimeout(3, SECONDS)
                // Reject before OkHttp can follow up on a non-200 response (e.g. 503 with Retry-After: 0).
                .addNetworkInterceptor(chain -> {
                    var response = chain.proceed(chain.request());
                    if (response.code() == 200) {
                        return response;
                    }
                    response.close();
                    throw new IOException("Supervisor stock HTTP request was rejected");
                });
    }

    @Override
    public Optional<StockSnapshot> readShortages(Instant evaluatedAt) {
        if (tokenRequest == null) {
            return Optional.empty();
        }
        // No historical query is supported: MS3 supplies a fresh aggregate on each evaluation.
        try {
            var tokenResponse = readObject(tokenRequest, 16 * 1024);
            if (tokenResponse == null) {
                return Optional.empty();
            }
            var type = tokenResponse.path("token_type");
            var token = tokenResponse.path("access_token");
            if (!type.isTextual() || !"Bearer".equalsIgnoreCase(type.asText())
                    || !token.isTextual() || !BEARER_TOKEN.matcher(token.asText()).matches()) {
                return Optional.empty();
            }
            // MS3 verifies issuer, exact azp and sub, and the dedicated supervisor-stock-read authority.
            var stockResponse = readObject(jsonRequest(stockUrl)
                    .header("Authorization", "Bearer " + token.asText()).get().build(), 1024);
            if (stockResponse == null || stockResponse.size() != 1) {
                return Optional.empty();
            }
            var count = stockResponse.path("shortageCount");
            if (!count.isIntegralNumber() || !count.canConvertToLong() || count.longValue() < 0) {
                return Optional.empty();
            }
            return Optional.of(new StockSnapshot(count.longValue()));
        } catch (IOException | JacksonException unavailable) {
            // Never expose upstream response bodies, outbound headers, or exception details.
            return Optional.empty();
        }
    }

    private JsonNode readObject(Request request, int maxBytes) throws IOException {
        try (var response = http.newCall(request).execute()) {
            var body = response.body();
            if (response.code() != 200 || body == null || body.contentLength() > maxBytes) {
                return null;
            }
            var type = body.contentType();
            if (type == null || !"application".equals(type.type()) || !"json".equals(type.subtype())) {
                return null;
            }
            byte[] bytes = body.byteStream().readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes) {
                return null;
            }
            var value = JSON.readTree(bytes);
            return value != null && value.isObject() ? value : null;
        }
    }

    private static Request.Builder jsonRequest(HttpUrl url) {
        return new Request.Builder().url(url).cacheControl(NO_CACHE).header("Accept", "application/json");
    }

    private static HttpUrl httpsUrl(String value, boolean originOnly) {
        try {
            var uri = URI.create(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                return null;
            }
            var path = uri.getRawPath();
            boolean hasPath = !path.isEmpty() && !"/".equals(path);
            if (originOnly ? hasPath : !hasPath) {
                return null;
            }
            return HttpUrl.get(uri.toASCIIString());
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
