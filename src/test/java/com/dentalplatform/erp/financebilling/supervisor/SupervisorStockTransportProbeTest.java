package com.dentalplatform.erp.financebilling.infrastructure.external;

import com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorObjective;
import com.sun.net.httpserver.HttpServer;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.dentalplatform.erp.financebilling.application.supervisor.BusinessSupervisorUseCase.Status.*;
import static org.assertj.core.api.Assertions.*;

class SupervisorStockTransportProbeTest {
    @Test
    void dispatchPolicyDoesNotFollowOrRetryAndDoesNotResolveRedirectHost() throws Exception {
        var loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        var calls = new CopyOnWriteArrayList<String>();
        var lookups = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                calls.add(path + " " + exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.getResponseHeaders().add("Location", "http://untrusted.invalid/never");
                exchange.getResponseHeaders().add("Retry-After", "0");
                exchange.sendResponseHeaders(path.equals("/redirect") ? 307 : 503, -1);
            }
        });
        server.start();
        try {
            var http = SupervisorStockHttpAdapter.transport().dns(host -> {
                lookups.add(host);
                return List.of(loopback);
            }).build();
            for (String path : List.of("/redirect", "/retry")) {
                var request = new Request.Builder().url("http://transport.invalid:" + server.getAddress().getPort() + path)
                        .header("Authorization", "Bearer synthetic.machine").build();
                assertThatThrownBy(() -> { try (var ignored = http.newCall(request).execute()) { } })
                        .isInstanceOf(IOException.class).hasMessage("Supervisor stock HTTP request was rejected");
            }
            assertThat(calls).containsExactly("/redirect Bearer synthetic.machine", "/retry Bearer synthetic.machine");
            assertThat(lookups).containsOnly("transport.invalid");
        } finally { server.stop(0); }
    }

    @Test
    void stockEvidenceReachesThreeDecisionStatesWithoutBecomingAnAlertOnFailure() {
        String token = "{\"token_type\":\"Bearer\",\"access_token\":\"synthetic.machine\"}";
        var bodies = new ArrayDeque<>(List.of(token, "{\"shortageCount\":null}", token, "{\"shortageCount\":0}",
                token, "{\"shortageCount\":1}"));
        var http = SupervisorStockHttpAdapter.transport().addInterceptor(chain -> new Response.Builder()
                .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("synthetic")
                .body(ResponseBody.create(bodies.remove(), MediaType.get("application/json"))).build()).build();
        var stock = new SupervisorStockHttpAdapter("true", "https://stock.invalid", "https://id.invalid/token",
                "synthetic", "fake", http);
        var supervisor = new BusinessSupervisorUseCase(cutoff -> { throw new AssertionError(); },
                periods -> { throw new AssertionError(); }, stock);
        var objective = SupervisorObjective.parse("Monitorea mi negocio cada 15 minutos y avisame por Telegram si detectás falta de insumos.");
        for (var status : List.of(UNAVAILABLE, NOT_DETECTED, DETECTED)) {
            var decision = supervisor.decide(objective, Instant.EPOCH);
            var finding = decision.findings().getFirst();
            assertThat(finding.status()).isEqualTo(status);
            assertThat(finding.evidence().isPresent()).isEqualTo(status != UNAVAILABLE);
            assertThat(decision.shouldNotify()).isEqualTo(status == DETECTED);
        }
        assertThat(bodies).isEmpty();
    }
}
