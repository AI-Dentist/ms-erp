package com.dentalplatform.erp.financebilling.supervisor;

import com.dentalplatform.erp.support.EmbeddedPostgresSupport;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Signed bearer HTTP against the real security chain, GraphQL schema and PostgreSQL; no live provider or webhook. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SupervisorGraphQLTest {
    private static final String REQUEST = "Monitorea mi negocio cada 15 minutos y avisame por Telegram si detectás deudas vencidas, disminución de ingresos o falta de insumos.";
    private static final String UNSUPPORTED = "Indicá cada cuántos minutos monitorear y qué señales vigilar por Telegram";
    private static final String MONITOR = "id estado frecuenciaMinutos senales proximaEjecucion";
    private static final String CREATE = "mutation($i: String!) { crearMonitoreoNegocio(instruccion: $i) { " + MONITOR + " } }";
    private static final String LIST = "{ listarMonitoreosNegocio { " + MONITOR + " } }";
    private static final String RUNS = """
            query($id: UUID!, $n: Int) { listarEjecucionesMonitoreo(monitoreoId: $id, limite: $n) {
              eventoId vencimiento evaluadaEn estado
              hallazgos { senal estado mensaje recomendacion }
              notificacion { resultado aceptadaPorN8n entregaConfirmada } } }
            """;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final RSAKey KEY = key();
    private static final HttpServer SERVER = start();
    private static final String BASE = "http://127.0.0.1:" + SERVER.getAddress().getPort();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final String SUFFIX = UUID.randomUUID().toString().substring(0, 8);

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean RabbitTemplate rabbit;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> EmbeddedPostgresSupport.jdbcUrl("postgres"));
        r.add("spring.datasource.username", () -> "postgres");
        r.add("spring.datasource.password", () -> "postgres");
        r.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> BASE);
        r.add("erp.catalog-outbox.enabled", () -> false);
        r.add("erp.billing-saga.outbox.enabled", () -> false);
        r.add("spring.rabbitmq.listener.simple.auto-startup", () -> false);
        r.add("spring.rabbitmq.listener.direct.auto-startup", () -> false);
    }

    private static RSAKey key() {
        try { return new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate(); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static HttpServer start() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String base = "http://127.0.0.1:" + server.getAddress().getPort();
                String body = exchange.getRequestURI().getPath().equals("/jwks") ? new JWKSet(KEY.toPublicJWK()).toString()
                        : "{\"issuer\":\"" + base + "\",\"jwks_uri\":\"" + base
                        + "/jwks\",\"id_token_signing_alg_values_supported\":[\"RS256\"]}";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
            return server;
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    @AfterAll static void stop() { SERVER.stop(0); HTTP.close(); }

    @BeforeEach void fixtures() {
        jdbc.update("DELETE FROM supervisor_runs");
        jdbc.update("DELETE FROM supervisor_detection_baselines");
        jdbc.update("DELETE FROM supervisor_schedules");
        user("sg-admin-a", "ADMIN", "subject-a");
        user("sg-admin-b", "ADMIN", "subject-b");
        user("sg-cajero", "CAJERO", "subject-c");
        user("sg-unlinked", "ADMIN", null);
    }

    @Test void adminCreatesListsPausesResumesAndCancelsAMonitor() throws Exception {
        String admin = token("subject-a", "ADMIN");
        JsonNode created = ok(post(admin, CREATE, Map.of("i", REQUEST))).path("crearMonitoreoNegocio");
        String id = created.path("id").asText();
        assertThat(created.path("estado").asText()).isEqualTo("ACTIVE");
        assertThat(created.path("frecuenciaMinutos").asInt()).isEqualTo(15);
        assertThat(created.path("senales").toString()).isEqualTo("[\"OVERDUE_DEBT\",\"FALLING_INCOME\",\"STOCK_SHORTAGE\"]");
        assertThat(created.path("proximaEjecucion").asText()).isNotBlank();

        assertThat(ok(post(admin, LIST, Map.of())).path("listarMonitoreosNegocio")).hasSize(1);
        JsonNode paused = state(admin, "pausarMonitoreoNegocio", id);
        assertThat(paused.path("estado").asText()).isEqualTo("PAUSED");
        assertThat(paused.path("proximaEjecucion").isNull()).isTrue();
        JsonNode resumed = state(admin, "reanudarMonitoreoNegocio", id);
        assertThat(resumed.path("estado").asText()).isEqualTo("ACTIVE");
        assertThat(resumed.path("proximaEjecucion").asText()).isNotBlank();
        assertThat(state(admin, "cancelarMonitoreoNegocio", id).path("estado").asText()).isEqualTo("CANCELLED");
        JsonNode listed = ok(post(admin, LIST, Map.of())).path("listarMonitoreosNegocio");
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).path("estado").asText()).isEqualTo("CANCELLED");
        assertThat(count()).isEqualTo(1);
    }

    @Test void unsupportedInstructionIsRejectedWithTheObjectiveMessageAndStoresNothing() throws Exception {
        JsonNode response = post(token("subject-a", "ADMIN"), CREATE, Map.of("i", "Monitorea mi negocio"));
        assertThat(response.path("errors").get(0).path("message").asText()).isEqualTo(UNSUPPORTED);
        assertThat(response.path("data").isNull()).isTrue();
        assertThat(count()).isZero();
    }

    @Test void cajeroIsDeniedEveryOperationWithAGenericErrorAndNothingChanges() throws Exception {
        String admin = token("subject-a", "ADMIN");
        String id = ok(post(admin, CREATE, Map.of("i", REQUEST))).path("crearMonitoreoNegocio").path("id").asText();
        String cajero = token("subject-c", "CAJERO");
        for (var call : List.of(
                post(cajero, CREATE, Map.of("i", REQUEST.replace("15", "20"))),
                post(cajero, LIST, Map.of()),
                post(cajero, mutation("pausarMonitoreoNegocio"), Map.of("id", id)),
                post(cajero, mutation("reanudarMonitoreoNegocio"), Map.of("id", id)),
                post(cajero, mutation("cancelarMonitoreoNegocio"), Map.of("id", id)),
                post(cajero, RUNS, Map.of("id", id, "n", 5)))) {
            assertThat(call.path("errors").get(0).path("message").asText()).isEqualTo("Forbidden");
            assertThat(call.path("errors").get(0).path("extensions").path("classification").asText()).isEqualTo("FORBIDDEN");
        }
        assertThat(count()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM supervisor_schedules", String.class)).isEqualTo("ACTIVE");
    }

    @Test void adminWithoutAnActiveLinkedLocalAccountIsDeniedGenerically() throws Exception {
        JsonNode response = post(token("subject-unlinked", "ADMIN"), CREATE, Map.of("i", REQUEST));
        assertThat(response.path("errors").get(0).path("message").asText()).isEqualTo("Forbidden");
        assertThat(count()).isZero();
    }

    @Test void anotherAdminCannotSeeOrModifyTheMonitorAndGetsTheGenericNotFound() throws Exception {
        String a = token("subject-a", "ADMIN");
        String b = token("subject-b", "ADMIN");
        String id = ok(post(a, CREATE, Map.of("i", REQUEST))).path("crearMonitoreoNegocio").path("id").asText();
        jdbc.update("INSERT INTO supervisor_runs (schedule_id, due_at, evaluation_expires_at, state) VALUES (?::uuid, now(), now(), 'ABANDONED')", id);

        assertThat(ok(post(b, LIST, Map.of())).path("listarMonitoreosNegocio")).isEmpty();
        // Existing lifecycle behaviour still holds through the new surface: another owner's id is a generic not-found.
        for (var call : List.of(
                post(b, mutation("pausarMonitoreoNegocio"), Map.of("id", id)),
                post(b, mutation("reanudarMonitoreoNegocio"), Map.of("id", id)),
                post(b, mutation("cancelarMonitoreoNegocio"), Map.of("id", id)),
                post(b, RUNS, Map.of("id", id, "n", 5)))) {
            assertThat(call.path("errors").get(0).path("message").asText()).isEqualTo("El monitoreo no existe");
            assertThat(call.path("errors").get(0).path("extensions").path("classification").asText()).isEqualTo("NOT_FOUND");
        }
        assertThat(jdbc.queryForObject("SELECT status FROM supervisor_schedules", String.class)).isEqualTo("ACTIVE");
        assertThat(ok(post(a, RUNS, Map.of("id", id, "n", 5))).path("listarEjecucionesMonitoreo")).hasSize(1);
        assertThat(ok(post(b, CREATE, Map.of("i", REQUEST))).path("crearMonitoreoNegocio").path("id").asText()).isNotEqualTo(id);
        assertThat(ok(post(a, LIST, Map.of())).path("listarMonitoreosNegocio")).hasSize(1);
    }

    @Test void clientCannotChooseTheOwner() throws Exception {
        String a = token("subject-a", "ADMIN");
        JsonNode response = post(a, "mutation { crearMonitoreoNegocio(instruccion: \"x\", propietarioId: \""
                + UUID.randomUUID() + "\") { id } }", Map.of());
        assertThat(response.path("errors")).isNotEmpty();
        assertThat(count()).isZero();
    }

    @Test void historyShowsFindingsAndKeepsWebhookAcceptanceDistinctFromDelivery() throws Exception {
        String a = token("subject-a", "ADMIN");
        String id = ok(post(a, CREATE, Map.of("i", REQUEST))).path("crearMonitoreoNegocio").path("id").asText();
        String results = """
                [{"signal":"OVERDUE_DEBT","status":"DETECTED","message":"3 cuotas vencidas por Bs 300.00.","recommendation":"Revisá la cartera vencida.","evidence":{"count":"3","amountBs":"300.00"}},
                 {"signal":"FALLING_INCOME","status":"NOT_DETECTED","message":"Sin disminución.","recommendation":null,"evidence":{}},
                 {"signal":"STOCK_SHORTAGE","status":"UNAVAILABLE","message":"No hay datos de inventario suficientes para evaluar faltantes.","recommendation":null,"evidence":{}}]
                """;
        jdbc.update("""
                INSERT INTO supervisor_runs (schedule_id, due_at, evaluated_at, evaluation_expires_at, state, results, notification)
                VALUES (?::uuid, '2026-01-02T10:00:00Z', '2026-01-02T10:00:05Z', now(), 'COMPLETED', ?::jsonb, 'WEBHOOK_ACCEPTED'),
                       (?::uuid, '2026-01-01T10:00:00Z', '2026-01-01T10:00:05Z', now(), 'COMPLETED', '[]'::jsonb, 'UNCONFIRMED')
                """, id, results, id);

        JsonNode runs = ok(post(a, RUNS, Map.of("id", id, "n", 10))).path("listarEjecucionesMonitoreo");
        assertThat(runs).hasSize(2);
        JsonNode latest = runs.get(0);
        assertThat(latest.path("estado").asText()).isEqualTo("COMPLETED");
        assertThat(latest.path("evaluadaEn").asText()).isNotBlank();
        assertThat(latest.path("hallazgos").get(0).path("senal").asText()).isEqualTo("OVERDUE_DEBT");
        assertThat(latest.path("hallazgos").get(0).path("estado").asText()).isEqualTo("DETECTED");
        assertThat(latest.path("hallazgos").get(0).path("mensaje").asText()).isEqualTo("3 cuotas vencidas por Bs 300.00.");
        assertThat(latest.path("hallazgos").get(0).path("recomendacion").asText()).isEqualTo("Revisá la cartera vencida.");
        assertThat(latest.path("hallazgos").get(1).path("estado").asText()).isEqualTo("NOT_DETECTED");
        assertThat(latest.path("hallazgos").get(1).path("recomendacion").isNull()).isTrue();
        assertThat(latest.path("hallazgos").get(2).path("estado").asText()).isEqualTo("UNAVAILABLE");
        assertThat(latest.path("notificacion").path("resultado").asText()).isEqualTo("WEBHOOK_ACCEPTED");
        assertThat(latest.path("notificacion").path("aceptadaPorN8n").asBoolean()).isTrue();
        assertThat(latest.path("notificacion").path("entregaConfirmada").asBoolean()).isFalse();
        assertThat(runs.get(1).path("notificacion").path("aceptadaPorN8n").asBoolean()).isFalse();

        // The schema argument is nullable: an explicit null uses the default limit instead of failing.
        var explicitNull = new java.util.HashMap<String, Object>();
        explicitNull.put("id", id);
        explicitNull.put("n", null);
        assertThat(ok(post(a, RUNS, explicitNull)).path("listarEjecucionesMonitoreo")).hasSize(2);

        assertThat(ok(post(a, RUNS, Map.of("id", id, "n", 1))).path("listarEjecucionesMonitoreo")).hasSize(1);
        for (int bad : new int[]{0, -1, 101}) {
            JsonNode response = post(a, RUNS, Map.of("id", id, "n", bad));
            assertThat(response.path("errors").get(0).path("message").asText()).isEqualTo("El límite debe estar entre 1 y 100");
        }
    }

    private static String mutation(String name) {
        return "mutation($id: UUID!) { " + name + "(monitoreoId: $id) { " + MONITOR + " } }";
    }

    private JsonNode state(String token, String name, String id) throws Exception {
        return ok(post(token, mutation(name), Map.of("id", id))).path(name);
    }

    private JsonNode ok(JsonNode response) {
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        return response.path("data");
    }

    private int count() { return jdbc.queryForObject("SELECT count(*) FROM supervisor_schedules", Integer.class); }

    private void user(String username, String role, String subject) {
        if (jdbc.queryForObject("SELECT count(*) FROM usuarios WHERE username = ?", Integer.class, username) > 0) return;
        jdbc.update("""
                INSERT INTO usuarios (username, keycloak_id, email, nombre_completo, activo, rol_id)
                SELECT ?, ?, ?, 'Synthetic', true, id FROM roles WHERE codigo = ?
                """, username, subject, username + "-" + SUFFIX + "@example.invalid", role);
    }

    private String token(String subject, String role) throws Exception {
        Instant now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer(BASE).subject(subject).audience("ms-erp")
                .claim("preferred_username", subject).claim("realm_access", Map.of("roles", List.of(role)))
                .issueTime(Date.from(now.minusSeconds(60))).expirationTime(Date.from(now.plusSeconds(300))).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(KEY));
        return jwt.serialize();
    }

    private JsonNode post(String token, String query, Map<String, Object> variables) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/graphql"))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("query", query, "variables", variables))))
                .build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }
}
