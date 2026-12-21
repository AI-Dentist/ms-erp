package com.dentalplatform.erp.financebilling.supervisor;

import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.*;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.*;
import com.dentalplatform.erp.financebilling.infrastructure.external.SupervisorNotificationWebhookAdapter;
import com.dentalplatform.erp.shared.domain.vo.Money;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.Status.*;
import static com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective.Signal.*;
import static com.dentalplatform.erp.financebilling.application.supervisor.notification.SupervisorNotificationPort.Outcome.*;
import static org.assertj.core.api.Assertions.assertThat;

class SupervisorNotificationTest {
    private static final String PATH = "/webhook/erp-supervisor-alert";
    private static final String SECRET = "synthetic-supervisor-header";
    private static final UUID EVENT = new UUID(0, 17);
    private static final Instant RUN = Instant.parse("2026-11-08T03:00:00Z");
    private static final LocalDate CUTOFF = LocalDate.parse("2026-11-07");
    private static final Finding DEBT = new Finding(OVERDUE_DEBT, DETECTED,
            Optional.of(new DebtEvidence(CUTOFF, new DebtSnapshot(2, Money.of("150.25")))),
            "private synthetic URL https://example.invalid", Optional.of("untrusted destination and patient text"));
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final AtomicInteger calls = new AtomicInteger(), redirected = new AtomicInteger();
    private final AtomicReference<JsonNode> body = new AtomicReference<>();
    private final AtomicReference<String> actualHeader = new AtomicReference<>(), method = new AtomicReference<>();
    private HttpServer server;
    private volatile int status = 202;

    @BeforeEach void loopback() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PATH, exchange -> {
            calls.incrementAndGet();
            actualHeader.set(exchange.getRequestHeaders().getFirst("X-ERP-Supervisor-Secret"));
            method.set(exchange.getRequestMethod());
            body.set(JSON.readTree(exchange.getRequestBody().readAllBytes()));
            if (status == 307) exchange.getResponseHeaders().set("Location", "/redirected");
            if (status == 503) exchange.getResponseHeaders().set("Retry-After", "0");
            if (status != 0) exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.createContext("/redirected", exchange -> { redirected.incrementAndGet(); exchange.close(); });
        server.start();
    }

    @AfterEach void stop() { server.stop(0); }

    @Test void disabledByDefaultAndMisconfigurationDoNotSend() {
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().remove("systemEnvironment");
            ctx.getEnvironment().getPropertySources().remove("systemProperties");
            ctx.register(SupervisorNotificationWebhookAdapter.class);
            ctx.refresh();
            assertThat(ctx.getBean(SupervisorNotificationWebhookAdapter.class).notify(EVENT, decision(DEBT)))
                    .isEqualTo(DISABLED);
        }
        assertThat(new SupervisorNotificationWebhookAdapter(true, url(PATH), "", 300, 600)
                .notify(EVENT, decision(DEBT))).isEqualTo(NOT_CONFIGURED);
        assertThat(new SupervisorNotificationWebhookAdapter(true, url("/webhook/erp-notificaciones"), SECRET, 300, 600)
                .notify(EVENT, decision(DEBT))).isEqualTo(NOT_CONFIGURED);
        assertThat(calls.get()).isZero();
    }

    @Test void sendsOnlyTypedDetectedFactsAndUsesTheCallerEventId() {
        var income = new Finding(FALLING_INCOME, DETECTED, Optional.of(new IncomeEvidence(
                new IncomePeriods(CUTOFF.minusDays(14), CUTOFF.minusDays(7), CUTOFF),
                new IncomeTotals(Money.of("999.99"), Money.of("1000.00")))), "ignore", Optional.empty());
        var stock = new Finding(STOCK_SHORTAGE, DETECTED, Optional.of(new StockEvidence(RUN, new StockSnapshot(3))),
                "ignore", Optional.empty());
        assertThat(adapter().notify(EVENT, decision(DEBT, income, stock, skipped(NOT_DETECTED), skipped(UNAVAILABLE))))
                .isEqualTo(WEBHOOK_ACCEPTED);
        assertThat(method.get()).isEqualTo("POST");
        assertThat(actualHeader.get()).isEqualTo(SECRET);
        assertThat(body.get()).isEqualTo(JSON.readTree("""
                {"event":"supervisor.alert.detected.v1","eventId":"00000000-0000-0000-0000-000000000011",
                 "evaluatedAt":"2026-11-08T03:00:00Z","facts":[
                   {"signal":"OVERDUE_DEBT","cutoff":"2026-11-07","count":"2","amountBs":"150.25"},
                   {"signal":"FALLING_INCOME","baselineStart":"2026-10-24","currentStart":"2026-10-31",
                    "endExclusive":"2026-11-07","currentBs":"999.99","baselineBs":"1000.00"},
                   {"signal":"STOCK_SHORTAGE","count":"3"}]}
                """));
        assertThat(calls.get()).isOne();
    }

    @Test void skipsNonDetectionsAndRejectsInvalidDetectedFactsWithoutSending() {
        assertThat(adapter().notify(EVENT, decision(skipped(NOT_DETECTED), skipped(UNAVAILABLE)))).isEqualTo(NO_DETECTION);
        assertThat(adapter().notify(EVENT, decision(DEBT, skipped(DETECTED)))).isEqualTo(INVALID_DECISION);
        assertThat(adapter().notify(EVENT, decision(DEBT, DEBT))).isEqualTo(INVALID_DECISION);
        var mismatched = new Finding(OVERDUE_DEBT, DETECTED, Optional.of(new StockEvidence(RUN, new StockSnapshot(2))),
                "ignore", Optional.empty());
        assertThat(adapter().notify(EVENT, decision(mismatched))).isEqualTo(INVALID_DECISION);
        assertThat(adapter().notify(null, decision(DEBT))).isEqualTo(INVALID_DECISION);
        assertThat(calls.get()).isZero();
    }

    @ParameterizedTest @ValueSource(ints = {0, 200, 307, 401, 408, 503})
    void neverFollowsRedirectsOrReplaysAndDoesNotClaimAcceptance(int response) {
        status = response;
        assertThat(adapter().notify(EVENT, decision(DEBT))).isEqualTo(response == 401 ? WEBHOOK_REJECTED : UNCONFIRMED);
        assertThat(calls.get()).isOne();
        assertThat(redirected.get()).isZero();
    }

    @Test void workflowAuthenticatesBeforeValidationAndAcknowledgesBeforeInternalTelegram() {
        var workflow = JSON.readTree(Path.of("infrastructure/n8n/supervisor-telegram.json").toFile());
        assertThat(workflow.path("active").asBoolean(true)).isFalse();
        var nodes = workflow.path("nodes");
        assertThat(nodes).extracting(node -> node.path("type").asString()).containsExactly(
                "n8n-nodes-base.webhook", "n8n-nodes-base.code", "n8n-nodes-base.respondToWebhook", "n8n-nodes-base.telegram");
        var hook = nodes.get(0).path("parameters");
        assertThat(hook.path("authentication").asString()).isEqualTo("headerAuth");
        assertThat(hook.path("path").asString()).isEqualTo("erp-supervisor-alert");
        assertThat(hook.path("responseMode").asString()).isEqualTo("responseNode");
        assertThat(nodes.get(2).at("/parameters/options/responseCode").asInt()).isEqualTo(202);
        assertThat(nodes.get(2).at("/parameters/responseBody").asString()).isEqualTo("{\"status\":\"accepted\"}");
        assertThat(nodes.get(3).at("/parameters/chatId").asString()).isEqualTo("={{ $env.ERP_SUPERVISOR_TELEGRAM_CHAT_ID }}");
        assertThat(nodes.get(3).path("retryOnFail").asBoolean(true)).isFalse();
        assertThat(workflow.path("connections")).isEqualTo(JSON.readTree("""
                {"Webhook":{"main":[[{"node":"Validate aggregate facts","type":"main","index":0}]]},
                 "Validate aggregate facts":{"main":[[{"node":"Accept webhook","type":"main","index":0}]]},
                 "Accept webhook":{"main":[[{"node":"Internal Telegram","type":"main","index":0}]]}}
                """));
        assertThat(workflow.at("/settings/saveDataErrorExecution").asString()).isEqualTo("none");
        assertThat(workflow.at("/settings/saveDataSuccessExecution").asString()).isEqualTo("none");
    }

    private String url(String path) { return "http://127.0.0.1:" + server.getAddress().getPort() + path; }
    private SupervisorNotificationWebhookAdapter adapter() {
        return new SupervisorNotificationWebhookAdapter(true, url(PATH), SECRET, 300, 600);
    }
    private static Finding skipped(Status status) {
        return new Finding(STOCK_SHORTAGE, status, Optional.empty(), "ignore", Optional.empty());
    }
    private static Decision decision(Finding... findings) { return new Decision(RUN, List.of(findings)); }
}
