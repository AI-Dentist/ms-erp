package com.dentalplatform.erp.shared.security;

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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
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
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Role boundaries of GraphQL and MCP through signed bearer HTTP and the real (non-dev) security chain. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GraphQlPermissionsHttpTest {
    private static final String DATABASE = "erp_permissions";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final RSAKey KEY = key();
    private static final HttpServer SERVER = issuer();
    private static final String BASE = "http://127.0.0.1:" + SERVER.getAddress().getPort();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static final List<String> ROLES = List.of("ADMIN", "CAJERO", "RECEPCIONISTA", "ODONTOLOGO", "PACIENTE");
    private static final String INSTRUCTION = "Monitorea mi negocio cada 15 minutos y avisame por Telegram si detectás deudas vencidas, disminución de ingresos o falta de insumos.";
    private static final String PATIENT = "60000000-0000-0000-0000-000000000001";
    private static final String SERVICE = "70000000-0000-0000-0000-000000000001";
    private static final String CREATE_ORDER = "mutation { crearOrdenCobroManual(input: {pacienteId: \"" + PATIENT
            + "\", items: [{servicioId: \"" + SERVICE + "\", cantidad: 1}]}) { id } }";
    private static final String AGENT = "mutation { ejecutarAgenteErp(instruccion: \"resumen\") { interaccionId } }";

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean RabbitTemplate rabbit;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) throws Exception {
        try (var c = EmbeddedPostgresSupport.postgres().getPostgresDatabase().getConnection(); var s = c.createStatement()) {
            if (!s.executeQuery("SELECT 1 FROM pg_database WHERE datname='" + DATABASE + "'").next()) {
                s.execute("CREATE DATABASE " + DATABASE);
            }
        }
        r.add("spring.datasource.url", () -> EmbeddedPostgresSupport.jdbcUrl(DATABASE));
        r.add("spring.datasource.username", () -> "postgres");
        r.add("spring.datasource.password", () -> "postgres");
        r.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> BASE);
        r.add("OPENAI_API_KEY", () -> "");
        r.add("erp.n8n.enabled", () -> false);
        r.add("erp.catalog-outbox.enabled", () -> false);
        r.add("erp.billing-saga.outbox.enabled", () -> false);
        r.add("spring.rabbitmq.listener.simple.auto-startup", () -> false);
        r.add("spring.rabbitmq.listener.direct.auto-startup", () -> false);
    }

    @AfterAll static void stop() { SERVER.stop(0); HTTP.close(); }

    // ---- GraphQL --------------------------------------------------------------------------------------------

    private static Map<String, String> supervisorOperations(String id) {
        var operations = new LinkedHashMap<String, String>();
        operations.put("crearMonitoreoNegocio",
                "mutation { crearMonitoreoNegocio(instruccion: \"" + INSTRUCTION.replace("15", "20") + "\") { id } }");
        for (String name : List.of("pausarMonitoreoNegocio", "reanudarMonitoreoNegocio", "cancelarMonitoreoNegocio")) {
            operations.put(name, "mutation { " + name + "(monitoreoId: \"" + id + "\") { id } }");
        }
        operations.put("listarMonitoreosNegocio", "{ listarMonitoreosNegocio { id } }");
        operations.put("listarEjecucionesMonitoreo",
                "{ listarEjecucionesMonitoreo(monitoreoId: \"" + id + "\") { eventoId } }");
        return operations;
    }

    static Stream<String> anonymousOperations() {
        return Stream.concat(supervisorOperations(UUID.randomUUID().toString()).values().stream(), Stream.of(AGENT));
    }

    @ParameterizedTest
    @MethodSource("anonymousOperations")
    void anonymousGraphQlCallIsUnauthorizedAndChangesNothing(String query) throws Exception {
        var before = snapshot();
        assertThat(send("/graphql", null, null, Map.of("query", query)).statusCode()).isEqualTo(401);
        assertThat(snapshot()).isEqualTo(before);
    }

    // CAJERO is covered by SupervisorGraphQLTest.
    static Stream<Arguments> supervisorDenials() {
        return Stream.of("RECEPCIONISTA", "ODONTOLOGO", "PACIENTE").flatMap(role ->
                supervisorOperations("").keySet().stream().map(operation -> Arguments.of(role, operation)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("supervisorDenials")
    void supervisorOperationIsForbiddenAndNoScheduleIsCreatedOrChanged(String role, String operation) throws Exception {
        String id = existingSchedule();
        var before = snapshot();
        forbidden(role, supervisorOperations(id).get(operation));
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void supervisorRunLimitIsValidatedOnlyAfterRoleCheck() throws Exception {
        // A limit of zero is valid GraphQL input but rejected in the resolver before it reaches the secured use case.
        String query = "{ listarEjecucionesMonitoreo(monitoreoId: \"" + existingSchedule()
                + "\", limite: 0) { eventoId } }";
        var before = snapshot();
        JsonNode admin = graphql("ADMIN", query);
        assertThat(admin.path("errors").path(0).path("message").asText())
                .as(admin.toString()).isEqualTo("El límite debe estar entre 1 y 100");
        forbidden("ODONTOLOGO", query);
        assertThat(snapshot()).isEqualTo(before);
    }

    // ODONTOLOGO is covered by AgentGuardrailAndAvailabilityTest.
    @Test
    void patientCannotRunTheAgentAndNoInteractionIsRecorded() throws Exception {
        var before = snapshot();
        forbidden("PACIENTE", AGENT);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void dentistCannotCreateOrPlanOrReadFinancialData() throws Exception {
        String id = ok("RECEPCIONISTA", CREATE_ORDER).path("crearOrdenCobroManual").path("id").asText();
        String plan = "mutation { configurarPlanDePagos(input: {ordenCobroId: \"" + id
                + "\", modalidadPago: CREDITO, cantidadCuotas: 2, fechaPrimeraCuota: \"2090-01-01\"}) { id } }";
        var before = snapshot();
        for (String query : List.of(CREATE_ORDER, plan,
                "{ obtenerOrdenCobroDetalle(id: \"" + id + "\") { id } }",
                "{ listarCuotasPendientesPorPaciente(pacienteId: \"" + PATIENT + "\") { id } }",
                "{ obtenerFlujoCaja(fechaInicio: \"2026-01-01T00:00:00Z\", fechaFin: \"2026-02-01T00:00:00Z\") { saldoNetoBs } }")) {
            forbidden("ODONTOLOGO", query);
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    static Stream<Arguments> adminOnlyDenials() {
        var operations = List.of(
                "{ listarAuditLogs { id } }",
                "mutation { actualizarConfiguracionEmpresa(input: {nombreComercial: \"Denied\", razonSocial: \"Denied\", "
                        + "nit: \"1\", direccion: \"Denied\", telefonoContacto: \"1\"}) { nit } }",
                "mutation { crearConsultorio(input: {codigo: \"DENIED\", nombre: \"Denied\"}) { id } }",
                "mutation { crearServicioOdontologico(input: {codigo: \"DENIED\", nombre: \"Denied\", precioBaseBs: 1}) { id } }");
        return ROLES.stream().filter(role -> !"ADMIN".equals(role))
                .flatMap(role -> operations.stream().map(query -> Arguments.of(role, query)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("adminOnlyDenials")
    void adminOnlyOperationIsForbiddenAndNothingChanges(String role, String query) throws Exception {
        var before = snapshot();
        forbidden(role, query);
        assertThat(snapshot()).isEqualTo(before);
    }

    // ---- MCP ------------------------------------------------------------------------------------------------

    @Test
    void anonymousMcpCallIsUnauthorized() throws Exception {
        assertThat(send("/mcp", null, null, rpc("tools/list", Map.of())).statusCode()).isEqualTo(401);
    }

    /** Invalid or absent data: an allowed role reaches the tool body without writing anything. */
    static Stream<Arguments> tools() {
        var admin = Set.of("ADMIN");
        var cash = Set.of("ADMIN", "CAJERO");
        var plan = Set.of("ADMIN", "CAJERO", "RECEPCIONISTA");
        String none = UUID.randomUUID().toString();
        Map<String, Object> service = Map.of("codigo", "", "nombre", "", "precioBs", -1);
        Map<String, Object> notice = Map.of("pacienteNombre", "", "telefono", "", "montoBs", -1, "concepto", "",
                "fechaVencimiento", "x");
        return Stream.of(
                Arguments.of("obtenerResumenFinancieroTool", cash, Map.of()),
                Arguments.of("listarPacientesConCuotasVencidasTool", cash, Map.of()),
                Arguments.of("obtenerFlujoCajaTool", plan, Map.of()),
                Arguments.of("crearServicioOdontologicoTool", admin, service),
                Arguments.of("crearServicioArancel", admin, Map.of("codigo", "", "nombre", "", "categoria", "", "precioBs", -1)),
                Arguments.of("registrarEgresoCajaTool", cash, Map.of("montoBs", -1, "categoria", "", "descripcion", "")),
                Arguments.of("registrarEgresoCaja", cash, Map.of("montoBs", -1, "categoria", "", "glosa", "")),
                Arguments.of("reprogramarPlanPagosOAnularDescuentoTool", plan, Map.of("ordenCobroId", none)),
                Arguments.of("reprogramarCuotaPlanPago", plan, Map.of("cuotaId", none, "nuevaFechaVencimiento", "2090-01-01")),
                Arguments.of("anularOrdenCobroPendienteTool", cash, Map.of("ordenCobroId", none, "motivo", "x")),
                Arguments.of("generarReporteDinamicoSqlTool", admin, Map.of("solicitud", "")),
                Arguments.of("dispararAlertaCobranzaN8nTool", cash, Map.of()),
                Arguments.of("dispararAlertaCobranzaWhatsapp", cash, Map.of()),
                Arguments.of("dispararNotificacionMulticanal", cash, notice),
                Arguments.of("auditarSaludNegocio", cash, Map.of()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("tools")
    void mcpToolIsDeniedToEveryOtherRoleAndOpenToItsOwn(String tool, Set<String> allowed, Map<String, Object> arguments)
            throws Exception {
        for (String role : ROLES) {
            String token = token(role);
            String session = initialize(token);
            var before = snapshot();
            JsonNode response = payload(send("/mcp", token, session,
                    rpc("tools/call", Map.of("name", tool, "arguments", arguments))));
            if (allowed.contains(role)) {
                assertThat(response.toString()).as(role).doesNotContain("Access Denied");
            } else {
                assertThat(response.path("result").path("isError").asBoolean()).as(role + " " + response).isTrue();
                assertThat(response.toString()).as(role).contains("Access Denied");
                assertThat(snapshot()).as(role).isEqualTo(before);
            }
        }
    }

    @Test
    void theToolMatrixCoversEveryRegisteredToolAndAnyAuthenticatedRoleMayListThem() throws Exception {
        var expected = tools().map(a -> (String) a.get()[0]).toList();
        String token = token("PACIENTE");
        JsonNode listed = payload(send("/mcp", token, initialize(token), rpc("tools/list", Map.of())))
                .path("result").path("tools");
        var names = new ArrayList<String>();
        listed.forEach(tool -> names.add(tool.path("name").asText()));
        assertThat(names).containsExactlyInAnyOrderElementsOf(expected);
    }

    // ---- helpers --------------------------------------------------------------------------------------------

    private String existingSchedule() throws Exception {
        if (jdbc.queryForObject("SELECT count(*) FROM usuarios WHERE username = 'perm-admin'", Integer.class) == 0) {
            jdbc.update("INSERT INTO usuarios (username, keycloak_id, email, nombre_completo, activo, rol_id) "
                    + "SELECT 'perm-admin', 'perm-ADMIN', 'perm-admin@example.invalid', 'Synthetic', true, id "
                    + "FROM roles WHERE codigo = 'ADMIN'");
        }
        var ids = jdbc.queryForList("SELECT id::text FROM supervisor_schedules", String.class);
        return ids.isEmpty()
                ? ok("ADMIN", "mutation { crearMonitoreoNegocio(instruccion: \"" + INSTRUCTION + "\") { id } }")
                        .path("crearMonitoreoNegocio").path("id").asText()
                : ids.getFirst();
    }

    /** Content digest of every table, so both inserts and updates are detected. */
    private Map<String, String> snapshot() {
        var digests = new LinkedHashMap<String, String>();
        for (String table : jdbc.queryForList(
                "SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename", String.class)) {
            digests.put(table, jdbc.queryForObject(
                    "SELECT md5(coalesce(string_agg(t::text, ',' ORDER BY t::text), '')) FROM " + table + " t", String.class));
        }
        return digests;
    }

    private JsonNode graphql(String role, String query) throws Exception {
        var response = send("/graphql", token(role), null, Map.of("query", query));
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private JsonNode ok(String role, String query) throws Exception {
        JsonNode response = graphql(role, query);
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        return response.path("data");
    }

    private void forbidden(String role, String query) throws Exception {
        JsonNode response = graphql(role, query);
        assertThat(response.path("errors").path(0).path("extensions").path("classification").asText())
                .as(response.toString()).isEqualTo("FORBIDDEN");
        assertThat(response.path("errors").path(0).path("message").asText()).isEqualTo("Forbidden");
    }

    private HttpResponse<String> send(String path, String token, String session, Object body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (path.equals("/mcp")) {
            // Protocol traffic must not enter the business-response replay cache.
            request.header("Accept", "application/json, text/event-stream").header("Idempotency-Key", " ");
        }
        if (token != null) { request.header("Authorization", "Bearer " + token); }
        if (session != null) { request.header("Mcp-Session-Id", session).header("MCP-Protocol-Version", "2025-06-18"); }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> rpc(String method, Object params) {
        return Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params);
    }

    private String initialize(String token) throws Exception {
        var response = send("/mcp", token, null, rpc("initialize", Map.of("protocolVersion", "2025-06-18",
                "capabilities", Map.of(), "clientInfo", Map.of("name", "erp-test", "version", "1"))));
        payload(response);
        String session = response.headers().firstValue("Mcp-Session-Id").orElseThrow();
        assertThat(send("/mcp", token, session, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"))
                .statusCode()).isEqualTo(202);
        return session;
    }

    private JsonNode payload(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        String body = response.body();
        if (body.stripLeading().startsWith("{")) { return JSON.readTree(body); }
        return JSON.readTree(body.lines().filter(line -> line.startsWith("data:"))
                .map(line -> line.substring(5).strip()).findFirst().orElseThrow());
    }

    private static String token(String role) throws Exception {
        Instant now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer(BASE).subject("perm-" + role).audience("ms-erp")
                .claim("preferred_username", "perm-" + role).claim("realm_access", Map.of("roles", List.of(role)))
                .issueTime(Date.from(now.minusSeconds(60))).expirationTime(Date.from(now.plusSeconds(300))).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(KEY));
        return jwt.serialize();
    }

    private static RSAKey key() {
        try { return new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate(); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static HttpServer issuer() {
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
}
