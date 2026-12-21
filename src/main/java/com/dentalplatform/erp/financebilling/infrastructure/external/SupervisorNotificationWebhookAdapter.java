package com.dentalplatform.erp.financebilling.infrastructure.external;

import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.*;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.*;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective.Signal;
import com.dentalplatform.erp.financebilling.application.supervisor.notification.SupervisorNotificationPort;
import okhttp3.*;
import okio.BufferedSink;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.Proxy;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Only the dedicated n8n webhook sees the fixed aggregate envelope; nothing logs its request or response. */
@Component
public class SupervisorNotificationWebhookAdapter implements SupervisorNotificationPort {
    private static final MediaType JSON = MediaType.get("application/json");
    private final boolean enabled;
    private final HttpUrl endpoint;
    private final String secret;
    private final OkHttpClient client;
    private final JsonMapper json = JsonMapper.builder().build();

    public SupervisorNotificationWebhookAdapter(
            @Value("${erp.supervisor.notification.enabled:false}") boolean enabled,
            @Value("${erp.supervisor.notification.webhook-url:}") String url,
            @Value("${erp.supervisor.notification.webhook-secret:}") String secret,
            @Value("${erp.supervisor.notification.connect-timeout-ms:1000}") int connectTimeout,
            @Value("${erp.supervisor.notification.read-timeout-ms:2000}") int readTimeout) {
        this.enabled = enabled;
        endpoint = endpoint(url);
        this.secret = secret;
        int connect = Math.clamp(connectTimeout, 100, 5000), read = Math.clamp(readTimeout, 100, 5000);
        client = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectTimeout(connect, TimeUnit.MILLISECONDS).readTimeout(read, TimeUnit.MILLISECONDS)
                .callTimeout(connect + read, TimeUnit.MILLISECONDS).build();
    }

    @Override public Outcome notify(UUID eventId, Decision decision) {
        if (!enabled) return Outcome.DISABLED;
        if (endpoint == null || secret == null || !secret.matches("[!-~]+")) return Outcome.NOT_CONFIGURED;
        if (eventId == null || decision == null || decision.evaluatedAt() == null) return Outcome.INVALID_DECISION;
        var seen = EnumSet.noneOf(Signal.class);
        List<Map<String, String>> facts = new ArrayList<>();
        for (Finding finding : decision.findings()) {
            if (finding.status() != Status.DETECTED) continue;
            var fact = fact(finding);
            if (fact == null || !seen.add(finding.signal())) return Outcome.INVALID_DECISION;
            facts.add(fact);
        }
        if (facts.isEmpty()) return Outcome.NO_DETECTION;

        byte[] data = json.writeValueAsBytes(Map.of("event", "supervisor.alert.detected.v1", "eventId", eventId.toString(),
                "evaluatedAt", decision.evaluatedAt().toString(), "facts", facts));
        // One-shot also suppresses HTTP follow-ups that could replay a POST (e.g. 503 + Retry-After: 0).
        var body = new RequestBody() {
            @Override public MediaType contentType() { return JSON; }
            @Override public long contentLength() { return data.length; }
            @Override public boolean isOneShot() { return true; }
            @Override public void writeTo(BufferedSink sink) throws IOException { sink.write(data); }
        };
        var request = new Request.Builder().url(endpoint).header("X-ERP-Supervisor-Secret", secret).post(body).build();
        try (var response = client.newCall(request).execute()) {
            int code = response.code();
            if (code == 202) return Outcome.WEBHOOK_ACCEPTED;
            if (code >= 400 && code < 500 && code != 408) return Outcome.WEBHOOK_REJECTED;
            return Outcome.UNCONFIRMED;
        } catch (IOException ignored) {
            return Outcome.UNCONFIRMED;
        }
    }

    private static Map<String, String> fact(Finding finding) {
        if (finding.signal() == null || finding.evidence() == null) return null;
        String signal = finding.signal().name();
        return switch (finding.evidence().orElse(null)) {
            case DebtEvidence e when finding.signal() == Signal.OVERDUE_DEBT && e.cutoff() != null
                    && e.snapshot() != null && e.snapshot().overdueInstallments() > 0 ->
                    Map.of("signal", signal, "cutoff", e.cutoff().toString(), "count",
                            Long.toString(e.snapshot().overdueInstallments()), "amountBs", e.snapshot().overdueAmount().amount().toPlainString());
            case IncomeEvidence e when finding.signal() == Signal.FALLING_INCOME && e.periods() != null
                    && e.totals() != null && e.totals().baseline().isGreaterThan(e.totals().current()) -> {
                var periods = e.periods();
                if (periods.baselineStart() == null || periods.currentStart() == null || periods.endExclusive() == null
                        || !periods.baselineStart().isBefore(periods.currentStart())
                        || !periods.currentStart().isBefore(periods.endExclusive())) yield null;
                yield Map.of("signal", signal, "baselineStart", periods.baselineStart().toString(), "currentStart",
                        periods.currentStart().toString(), "endExclusive", periods.endExclusive().toString(),
                        "currentBs", e.totals().current().amount().toPlainString(), "baselineBs", e.totals().baseline().amount().toPlainString());
            }
            case StockEvidence e when finding.signal() == Signal.STOCK_SHORTAGE && e.snapshot() != null
                    && e.snapshot().shortageTypes() > 0 -> Map.of("signal", signal, "count", Long.toString(e.snapshot().shortageTypes()));
            case null, default -> null;
        };
    }

    private static HttpUrl endpoint(String value) {
        if (value == null) return null;
        try {
            var url = HttpUrl.get(value);
            if (!url.encodedPath().equals("/webhook/erp-supervisor-alert") || url.query() != null || url.fragment() != null
                    || !url.username().isEmpty() || !url.password().isEmpty()) return null;
            return url.isHttps() || Set.of("127.0.0.1", "::1").contains(url.host()) ? url : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
