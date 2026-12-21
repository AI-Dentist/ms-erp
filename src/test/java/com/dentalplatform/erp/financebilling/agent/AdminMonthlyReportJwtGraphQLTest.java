package com.dentalplatform.erp.financebilling.agent;

import com.dentalplatform.erp.financebilling.application.agent.AgentProvider;
import com.dentalplatform.erp.financebilling.application.port.N8nNotificationPort;
import com.dentalplatform.erp.financebilling.application.port.ReportQueryPort;
import com.dentalplatform.erp.financebilling.domain.report.ReportResult;
import com.dentalplatform.erp.financebilling.domain.report.SqlReadOnlyGuardrail;
import com.dentalplatform.erp.shared.domain.exception.BusinessRuleException;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Real bearer HTTP and loopback model. The test query port is not the production restricted-login adapter. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AdminMonthlyReportJwtGraphQLTest {
    private static final String PROMPT = "genera un reporte de los ingresos del mes de noviembre";
    private static final String COMPARISON = "Analiza los ingresos de noviembre, comparalos con octubre, identificá las posibles causas de la variación y generame un reporte.";
    private static final String REFUSAL = "No tengo permisos para generar reportes. Solo un usuario con privilegios de ADMIN puede solicitar esta acción. Si tienes acceso, por favor, realiza la solicitud correspondiente.";
    private static final String TOOL = "generarReporteDinamicoSqlTool";
    private static final String TRANSFER_REQUEST = "ingresos de octubre, solo transferencias bancarias";
    private static final String YEAR_PROMPT = "Genera un reporte de los ingresos del mes de noviembre de 2088.";
    private static final String SQL = "SELECT day, amount_bs FROM report_income WHERE day >= '2090-11-01' AND day <= '2090-11-30' ORDER BY day";
    private static final String BROAD_SQL = "SELECT day, amount_bs FROM report_income WHERE day >= '2090-10-01' AND day <= '2090-12-31' ORDER BY day";
    private static final String MUTATION = """
            mutation($i: String!) { ejecutarAgenteErp(instruccion: $i, modoAutonomoMonitoreo: false) {
              interaccionId instruccionOriginal respuestaNaturalAgente toolsMcpInvocadas
              accionCrudEjecutada notificacionN8nEnviada
              reporteGenerado { reporteId consultaSqlEjecutada columnas filasJson titulo urlDescargaExcel urlDescargaPdf }
            } }
            """;
    private static final String BUSINESS = """
            { obtenerFlujoCaja(fechaInicio:"2090-10-01T00:00:00-04:00", fechaFin:"2090-12-31T23:59:59-04:00") {
                totalIngresosBs totalEgresosBs saldoNetoBs movimientos { id montoBs } }
              listarServiciosOdontologicos { id codigo nombre precioBaseBs activo } }
            """;
    private static final String MANUAL = """
            mutation($i: ReporteManualInput!) { generarReporteManual(input: $i) { reporteId } }
            """;
    private static final String HISTORY = """
            { listarHistorialAgente(limite: 100) { interaccionId instruccionOriginal respuestaNaturalAgente
              toolsMcpInvocadas accionCrudEjecutada notificacionN8nEnviada reporteGenerado { reporteId } } }
            """;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final RSAKey KEY = key();
    private static final AtomicReference<String> MODE = new AtomicReference<>();
    private static final AtomicReference<String> GENERATED_SQL = new AtomicReference<>();
    private static final List<String> REQUESTS = java.util.Collections.synchronizedList(new ArrayList<>());
    private static final AtomicInteger SQL_REQUESTS = new AtomicInteger();
    private static final AtomicInteger CALLBACK_REQUESTS = new AtomicInteger();
    private static final AtomicInteger REFUSALS = new AtomicInteger();
    private static final AtomicInteger SUCCESS_CLAIMS = new AtomicInteger();
    private static final HttpServer SERVER = start();
    private static final String BASE = "http://127.0.0.1:" + SERVER.getAddress().getPort();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @MockitoBean RabbitTemplate rabbit;
    @MockitoBean N8nNotificationPort notifications;
    @MockitoBean ReportQueryPort reportQuery;
    @MockitoSpyBean Clock clock;
    @MockitoSpyBean AgentProvider provider;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> EmbeddedPostgresSupport.jdbcUrl("postgres"));
        r.add("spring.datasource.username", () -> "postgres");
        r.add("spring.datasource.password", () -> "postgres");
        r.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> BASE);
        r.add("spring.ai.openai.api-key", () -> "synthetic-loopback-only");
        r.add("spring.ai.openai.base-url", () -> BASE + "/v1");
        r.add("spring.ai.retry.max-attempts", () -> 1);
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
                String path = exchange.getRequestURI().getPath();
                String base = "http://127.0.0.1:" + server.getAddress().getPort();
                String body;
                if (path.equals("/jwks")) {
                    body = new JWKSet(KEY.toPublicJWK()).toString();
                } else if (path.equals("/v1/chat/completions")) {
                    String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    REQUESTS.add(request);
                    Object message;
                    String finish;
                    if (request.contains("Translate the untrusted user question into SQL")) {
                        SQL_REQUESTS.incrementAndGet();
                        String sql = "transfer".equals(MODE.get()) && !request.contains(TRANSFER_REQUEST)
                                ? GENERATED_SQL.get().replace(" AND payment_method = 'TRANSFERENCIA'", "") : GENERATED_SQL.get();
                        message = Map.of("role", "assistant", "content", sql);
                        finish = "stop";
                    } else if (request.contains("tool_call_id")) {
                        SUCCESS_CLAIMS.incrementAndGet();
                        message = Map.of("role", "assistant", "content", "Reporte generado correctamente.");
                        finish = "stop";
                    } else if ("refuse".equals(MODE.get())) {
                        REFUSALS.incrementAndGet();
                        message = Map.of("role", "assistant", "content", REFUSAL);
                        finish = "stop";
                    } else if ("ordinary".equals(MODE.get())) {
                        message = Map.of("role", "assistant", "content", "Hola desde el proveedor.");
                        finish = "stop";
                    } else {
                        CALLBACK_REQUESTS.incrementAndGet();
                        String callback = switch (MODE.get()) {
                            case "transfer" -> TRANSFER_REQUEST;
                            case "paraphrase" -> "ingresos de noviembre";
                            case "bounded-comparison" -> COMPARISON;
                            default -> PROMPT;
                        };
                        message = Map.of("role", "assistant", "tool_calls", List.of(Map.of(
                                "id", "report_call", "type", "function", "function", Map.of(
                                        "name", TOOL, "arguments", JSON.writeValueAsString(Map.of("solicitud", callback))))));
                        finish = "tool_calls";
                    }
                    body = JSON.writeValueAsString(Map.of("id", "synthetic", "object", "chat.completion", "created", 1,
                            "model", "synthetic", "choices", List.of(Map.of("index", 0, "message", message, "finish_reason", finish))));
                } else {
                    body = "{\"issuer\":\"" + base + "\",\"jwks_uri\":\"" + base
                            + "/jwks\",\"id_token_signing_alg_values_supported\":[\"RS256\"]}";
                }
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
        // Exclude Spring's startup inspection, not any message publication during the exercised request.
        clearInvocations(rabbit, notifications);
        REQUESTS.clear();
        GENERATED_SQL.set(SQL);
        SQL_REQUESTS.set(0);
        CALLBACK_REQUESTS.set(0);
        REFUSALS.set(0);
        SUCCESS_CLAIMS.set(0);
        doReturn(Instant.parse("2090-11-13T12:00:00Z")).when(clock).instant();
        doReturn(ZoneId.of("America/La_Paz")).when(clock).getZone();
        when(reportQuery.execute(any())).thenAnswer(invocation -> guardedQuery(invocation.getArgument(0)));
        String category = "JWT_REPORT_" + UUID.randomUUID().toString().replace("-", "");
        for (Object[] row : new Object[][]{{"2090-10-31", 101}, {"2090-11-15", 22}, {"2090-12-01", 303}}) {
            jdbc.update("INSERT INTO movimientos_caja(id, usuario_cajero_id, tipo_movimiento, categoria, metodo_pago, monto_bs, descripcion, fecha_movimiento) VALUES (?, ?, 'INGRESO', ?, 'EFECTIVO', ?, 'Synthetic report test', ?::timestamptz)",
                    UUID.randomUUID(), UUID.fromString("20000000-0000-0000-0000-000000000002"), category, row[1], row[0] + "T12:00:00-04:00");
        }
    }

    // Uses the same SQL grammar and real views, with a read-only transaction rolled back on every path.
    // It intentionally cannot prove ReportingJdbcQueryAdapter's independent restricted-login checks.
    private ReportResult guardedQuery(String input) throws Exception {
        String sql = new SqlReadOnlyGuardrail().validate(input);
        try (Connection connection = dataSource.getConnection()) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                statement.setMaxRows(500);
                try (var rows = statement.executeQuery(sql)) {
                    var meta = rows.getMetaData();
                    List<String> columns = new ArrayList<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) columns.add(meta.getColumnLabel(i));
                    List<List<Object>> values = new ArrayList<>();
                    while (rows.next()) {
                        List<Object> row = new ArrayList<>();
                        for (int i = 1; i <= meta.getColumnCount(); i++) {
                            Object value = rows.getObject(i);
                            row.add(value instanceof java.sql.Date date ? date.toLocalDate().toString() : value);
                        }
                        values.add(row);
                    }
                    return new ReportResult(columns, values);
                }
            } finally { connection.rollback(); }
        }
    }

    private String token(String username, String role) throws Exception {
        Instant now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer(BASE).subject(username + "-subject").audience("ms-erp")
                .claim("preferred_username", username).claim("realm_access", Map.of("roles", List.of(role)))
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

    private JsonNode businessSnapshot(String admin) throws Exception {
        JsonNode response = post(admin, BUSINESS, Map.of());
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        return response.path("data");
    }

    private String fillReportStore(String admin) throws Exception {
        String first = null;
        for (int i = 0; i < 64; i++) {
            JsonNode response = post(admin, MANUAL, Map.of("i", Map.of("entidad", "servicios", "columnas", List.of("codigo"))));
            assertThat(response.has("errors")).as(response.toString()).isFalse();
            String id = response.path("data").path("generarReporteManual").path("reporteId").asText();
            assertThat(id).isNotBlank();
            if (first == null) first = id;
        }
        return first;
    }

    private void assertExportAvailable(String admin, String id) throws Exception {
        var response = download(admin, "/api/v1/reports/export/" + id + "/xlsx");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).startsWith((byte) 'P', (byte) 'K');
    }

    private HttpResponse<byte[]> download(String token, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + token).GET().build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void comparisonGroundsTheAgreedPromptInBothModesAndExportsTheSameNumbers(boolean fallback) throws Exception {
        MODE.set("ordinary");
        if (fallback) { doReturn(AgentProvider.Modo.RESPALDO).when(provider).modo(); }
        String year = fallback ? "2122" : "2124";
        doReturn(Instant.parse(year + "-12-05T12:00:00Z")).when(clock).instant();
        insertIncome((Integer.parseInt(year) - 1) + "-11-30T23:59:59", "EFECTIVO", 900);
        insertIncome(year + "-09-30T23:59:59", "EFECTIVO", 901);
        insertIncome(year + "-10-01T00:00:00", "EFECTIVO", 75);
        insertIncome(year + "-10-31T23:59:59", "TRANSFERENCIA", 25);
        insertIncome(year + "-11-01T00:00:00", "EFECTIVO", 50);
        insertIncome(year + "-11-30T23:59:59", "TRANSFERENCIA", 110);
        insertIncome(year + "-12-01T00:00:00", "EFECTIVO", 902);
        String admin = token("comparison-admin-" + year, "ADMIN");
        String business = BUSINESS.replace("2090", year);
        var before = post(admin, business, Map.of());
        var response = post(admin, MUTATION, Map.of("i", COMPARISON));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        var result = response.path("data").path("ejecutarAgenteErp");
        var report = result.path("reporteGenerado");
        assertSoftly(softly -> {
            softly.assertThat(result.path("instruccionOriginal").asText()).isEqualTo(COMPARISON);
            softly.assertThat(result.path("respuestaNaturalAgente").asText()).isEqualTo(
                    (fallback ? AgentProvider.ETIQUETA_RESPALDO + " " : "")
                            + "Ingresos del " + year + "-10-01 al " + year + "-10-31: Bs 100.00. "
                            + "Ingresos del " + year + "-11-01 al " + year + "-11-30: Bs 160.00. "
                            + "Variación (noviembre − octubre): Bs 60.00 (60.00 %). "
                            + "Aportes observados por método de pago: EFECTIVO Bs -25.00; TRANSFERENCIA Bs 85.00. "
                            + "Estos datos no permiten determinar causas. Descargas: Excel " + report.path("urlDescargaExcel").asText()
                            + " y PDF " + report.path("urlDescargaPdf").asText() + ".");
            softly.assertThat(result.path("toolsMcpInvocadas").toString()).isEqualTo("[\"" + TOOL + "\"]");
            softly.assertThat(result.path("accionCrudEjecutada").isNull()).isTrue();
            softly.assertThat(result.path("notificacionN8nEnviada").asBoolean()).isFalse();
            softly.assertThat(report.path("reporteId").asText()).isNotBlank();
            softly.assertThat(REQUESTS).isEmpty();
        });
        assertThat(JSON.readTree(report.path("filasJson").asText())).isEqualTo(JSON.readTree("""
                [["TOTAL",100.00,160.00,60.00,60.00],
                 ["EFECTIVO",75.00,50.00,-25.00,-33.33],
                 ["TRANSFERENCIA",25.00,110.00,85.00,340.00]]
                """));
        var recorded = historyEntry(admin, result);
        assertThat(recorded.path("respuestaNaturalAgente")).isEqualTo(result.path("respuestaNaturalAgente"));
        assertThat(recorded.path("toolsMcpInvocadas")).isEqualTo(result.path("toolsMcpInvocadas"));
        assertThat(recorded.path("reporteGenerado").path("reporteId")).isEqualTo(report.path("reporteId"));
        String xlsx = report.path("urlDescargaExcel").asText();
        assertThat(download(token("other-admin", "ADMIN"), xlsx).statusCode()).isEqualTo(404);
        assertThat(download(token("comparison-cashier", "CAJERO"), xlsx).statusCode()).isEqualTo(403);
        var spreadsheet = download(admin, xlsx);
        assertThat(spreadsheet.statusCode()).isEqualTo(200);
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(spreadsheet.body()))) {
            var sheet = workbook.getSheetAt(0);
            assertThat(sheet.getRow(10).getCell(1).getStringCellValue()).contains(year + "-10");
            assertThat(sheet.getRow(10).getCell(2).getStringCellValue()).contains(year + "-11");
            var total = sheet.getRow(11);
            assertThat(total.getCell(0).getStringCellValue()).isEqualTo("TOTAL");
            assertThat(total.getCell(1).getNumericCellValue()).isEqualTo(100);
            assertThat(total.getCell(1).getCellStyle().getDataFormatString()).contains("Bs");
            assertThat(total.getCell(2).getNumericCellValue()).isEqualTo(160);
            assertThat(total.getCell(3).getNumericCellValue()).isEqualTo(60);
            assertThat(total.getCell(4).getNumericCellValue()).isEqualTo(60);
            assertThat(sheet.getRow(13).getCell(0).getStringCellValue()).isEqualTo("TRANSFERENCIA");
            assertThat(sheet.getRow(13).getCell(3).getNumericCellValue()).isEqualTo(85);
        }
        var pdf = download(admin, report.path("urlDescargaPdf").asText());
        assertThat(pdf.statusCode()).isEqualTo(200);
        try (var reader = new org.openpdf.text.pdf.PdfReader(pdf.body())) {
            assertThat(new org.openpdf.text.pdf.parser.PdfTextExtractor(reader).getTextFromPage(1))
                    .contains(year + "-10", year + "-11", "Bs 100.00", "Bs 160.00", "Bs 60.00", "TRANSFERENCIA", "Bs 85.00");
        }
        verify(reportQuery, times(2)).execute(any());
        assertThat(post(admin, business, Map.of())).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
    }

    @Test void comparisonWithZeroBaseDoesNotInventAPercentage() throws Exception {
        doReturn(AgentProvider.Modo.RESPALDO).when(provider).modo();
        doReturn(Instant.parse("2095-12-05T12:00:00Z")).when(clock).instant();
        insertIncome("2095-11-01T00:00:00", "EFECTIVO", 20);
        var response = post(token("zero-base-admin", "ADMIN"), MUTATION, Map.of("i", COMPARISON));
        var result = response.path("data").path("ejecutarAgenteErp");
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        assertThat(result.path("respuestaNaturalAgente").asText()).contains(
                "Ingresos del 2095-10-01 al 2095-10-31: Bs 0.00.",
                "Variación (noviembre − octubre): Bs 20.00 (no calculable: ingresos de octubre = Bs 0.00).");
        assertThat(JSON.readTree(result.path("reporteGenerado").path("filasJson").asText()).get(0))
                .isEqualTo(JSON.readTree("[\"TOTAL\",0.00,20.00,20.00,\"No calculable (base 0)\"]"));
        assertThat(REQUESTS).isEmpty();
    }

    @Test void cashierComparisonIsForbiddenBeforeReadingAndRecordsDeniedHistory() throws Exception {
        MODE.set("ordinary");
        String cashier = token("cashier-comparison", "CAJERO");
        String admin = token("comparison-state-admin", "ADMIN");
        var before = businessSnapshot(admin);
        var priorHistory = post(cashier, HISTORY, Map.of()).path("data").path("listarHistorialAgente");
        var response = post(cashier, MUTATION, Map.of("i", COMPARISON));
        assertThat(response.path("data").isNull()).isTrue();
        assertThat(response.path("errors").toString()).contains("FORBIDDEN");
        var history = post(cashier, HISTORY, Map.of()).path("data").path("listarHistorialAgente");
        assertThat(history.size()).isEqualTo(priorHistory.size() + 1);
        var denied = history.get(0);
        assertThat(denied.path("instruccionOriginal").asText()).isEqualTo(COMPARISON);
        assertThat(denied.path("respuestaNaturalAgente").asText()).isEqualTo("Acción no autorizada para su rol; no se ejecutó nada.");
        assertThat(denied.path("reporteGenerado").isNull()).isTrue();
        assertThat(denied.path("toolsMcpInvocadas").isEmpty()).isTrue();
        assertThat(denied.path("accionCrudEjecutada").isNull()).isTrue();
        assertThat(denied.path("notificacionN8nEnviada").asBoolean()).isFalse();
        assertThat(REQUESTS).isEmpty();
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(reportQuery, notifications, rabbit);
    }

    @Test void mcpComparisonReturnsGroundedDataAndDeniesCashier() throws Exception {
        MODE.set("ordinary");
        doReturn(Instant.parse("2126-12-05T12:00:00Z")).when(clock).instant();
        insertIncome("2126-10-31T23:59:59", "EFECTIVO", 80);
        insertIncome("2126-11-01T00:00:00", "EFECTIVO", 60);
        String admin = token("comparison-mcp-admin", "ADMIN");
        var initialized = mcp(admin, null, Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize",
                "params", Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "analyst-test", "version", "1"))));
        assertThat(initialized.statusCode()).isEqualTo(200);
        String session = initialized.headers().firstValue("Mcp-Session-Id").orElseThrow();
        assertThat(mcp(admin, session, Map.of("jsonrpc", "2.0", "method", "notifications/initialized")).statusCode())
                .isEqualTo(202);
        var call = Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/call",
                "params", Map.of("name", TOOL, "arguments", Map.of("solicitud", "Compara los ingresos de noviembre con octubre")));
        var response = mcpPayload(mcp(admin, session, call));
        assertThat(response.has("error") || response.path("result").path("isError").asBoolean()).as(response.toString()).isFalse();
        assertThat(response.toString()).contains("resumenComparativo", "Bs 80.00", "Bs 60.00", "Bs -20.00 (-25.00 %)",
                "Estos datos no permiten determinar causas.", "urlDescargaExcel", "urlDescargaPdf");
        var denied = mcpPayload(mcp(token("comparison-mcp-cashier", "CAJERO"), session, call));
        assertThat(denied.has("error") || denied.path("result").path("isError").asBoolean()).as(denied.toString()).isTrue();
        assertThat(denied.toString()).doesNotContain("Bs 80.00", "urlDescargaExcel");
        verify(reportQuery, times(2)).execute(any());
        verifyNoInteractions(notifications, rabbit);
        assertThat(REQUESTS).isEmpty();
    }

    private HttpResponse<String> mcp(String jwt, String session, Map<String, ?> payload) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + jwt)
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .header("Idempotency-Key", " ").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)));
        if (session != null) { request.header("Mcp-Session-Id", session).header("MCP-Protocol-Version", "2025-06-18"); }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode mcpPayload(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        String body = response.body();
        if (body.stripLeading().startsWith("{")) { return JSON.readTree(body); }
        return JSON.readTree(body.lines().filter(line -> line.startsWith("data:"))
                .map(line -> line.substring(5).strip()).findFirst().orElseThrow());
    }

    @Test void naturalMonthComparisonUsesClockOrExplicitYearAndNamedDirection() throws Exception {
        MODE.set("ordinary");
        doReturn(Instant.parse("2131-12-05T12:00:00Z")).when(clock).instant();
        insertIncome("2131-10-01T00:00:00", "EFECTIVO", 75);
        insertIncome("2131-11-30T23:59:59", "EFECTIVO", 100);
        insertIncome("2025-02-28T23:59:59", "EFECTIVO", 80);
        insertIncome("2025-03-01T00:00:00", "EFECTIVO", 60);
        insertIncome("2129-02-28T23:59:59", "EFECTIVO", 20);
        insertIncome("2129-06-15T12:00:00", "TRANSFERENCIA", 900);
        insertIncome("2129-12-31T23:59:59", "EFECTIVO", 100);
        insertIncome("2130-01-01T00:00:00", "TRANSFERENCIA", 901);
        String admin = token("named-months-admin", "ADMIN");
        assertComparison(admin, "Compara los ingresos de noviembre con octubre", "2131-10-01", "2131-11-01",
                "noviembre − octubre", "[\"TOTAL\",75,100,25,33.33]");
        assertComparison(admin, "Compará los ingresos de marzo con febrero de 2025", "2025-02-01", "2025-03-01",
                "marzo − febrero", "[\"TOTAL\",80,60,-20,-25]");
        assertComparison(admin, "Compara los ingresos de febrero con diciembre de 2129", "2129-12-01", "2129-02-01",
                "febrero − diciembre", "[\"TOTAL\",100,20,-80,-80]");
        assertThat(REQUESTS).isEmpty();
        verifyNoInteractions(notifications, rabbit);
    }

    private void assertComparison(String admin, String instruction, String reference, String target,
                                  String direction, String expectedTotal) throws Exception {
        var response = post(admin, MUTATION, Map.of("i", instruction));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        var result = response.path("data").path("ejecutarAgenteErp");
        assertThat(result.path("respuestaNaturalAgente").asText()).contains("Variación (" + direction + ")", "no permiten determinar causas");
        assertThat(result.path("toolsMcpInvocadas").toString()).isEqualTo("[\"" + TOOL + "\"]");
        assertThat(result.path("accionCrudEjecutada").isNull()).isTrue();
        assertThat(result.path("notificacionN8nEnviada").asBoolean()).isFalse();
        var report = result.path("reporteGenerado");
        assertThat(report.path("columnas").get(1).asText()).startsWith(reference);
        assertThat(report.path("columnas").get(2).asText()).startsWith(target);
        var statements = report.path("consultaSqlEjecutada").asText().lines().toList();
        assertThat(statements).hasSize(2);
        for (int i = 0; i < statements.size(); i++) {
            var start = java.time.LocalDate.parse(i == 0 ? reference : target);
            assertThat(statements.get(i)).contains("day >= '" + start + "' AND day <= '" + start.withDayOfMonth(start.lengthOfMonth()) + "'");
        }
        var rows = JSON.readTree(report.path("filasJson").asText());
        assertThat(rows.size()).isEqualTo(2);
        var expected = JSON.readTree(expectedTotal);
        assertThat(rows.get(0).get(0).asText()).isEqualTo("TOTAL");
        for (int cell = 1; cell < 5; cell++) {
            assertThat(rows.get(0).get(cell).decimalValue()).isEqualByComparingTo(expected.get(cell).decimalValue());
        }
        assertThat(historyEntry(admin, result).path("reporteGenerado").path("reporteId")).isEqualTo(report.path("reporteId"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Compará los ingresos de marzo con febrero, solo transferencias",
            "Compara los ingresos de marzo de 2026 con febrero de 2025", "Compara los ingresos de marzo con marzo"})
    void unsupportedComparisonDoesNotSilentlyDropConstraints(String instruction) throws Exception {
        MODE.set("bounded-comparison");
        String admin = token("unsupported-comparison-admin", "ADMIN");
        var before = businessSnapshot(admin);
        var response = post(admin, MUTATION, Map.of("i", instruction));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        var result = response.path("data").path("ejecutarAgenteErp");
        assertThat(result.path("respuestaNaturalAgente").asText()).isEqualTo("No se pudo completar la solicitud: "
                + "Indique dos meses distintos del mismo año, sin filtros adicionales, para comparar ingresos");
        assertThat(result.path("reporteGenerado").isNull()).isTrue();
        assertThat(result.path("toolsMcpInvocadas").isEmpty()).isTrue();
        assertThat(result.path("accionCrudEjecutada").isNull()).isTrue();
        assertThat(result.path("notificacionN8nEnviada").asBoolean()).isFalse();
        assertThat(historyEntry(admin, result).path("respuestaNaturalAgente")).isEqualTo(result.path("respuestaNaturalAgente"));
        assertThat(REQUESTS).isEmpty();
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(reportQuery, notifications, rabbit);
    }

    @Test void modelCallbackCannotReplaceAnUnrecognizedRequestWithTheFixedComparison() throws Exception {
        MODE.set("bounded-comparison");
        String admin = token("bounded-callback-admin", "ADMIN");
        var response = post(admin, MUTATION, Map.of("i", "Quiero un reporte filtrado por transferencias"));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        var result = response.path("data").path("ejecutarAgenteErp");
        assertThat(result.path("respuestaNaturalAgente").asText()).isEqualTo("No se pudo completar la solicitud: "
                + "La comparación debe coincidir con la solicitud original");
        assertThat(result.path("reporteGenerado").isNull()).isTrue();
        assertThat(result.path("toolsMcpInvocadas").isEmpty()).isTrue();
        assertThat(historyEntry(admin, result).path("respuestaNaturalAgente")).isEqualTo(result.path("respuestaNaturalAgente"));
        assertThat(CALLBACK_REQUESTS.get()).isEqualTo(1);
        assertThat(SQL_REQUESTS.get()).isZero();
        verifyNoInteractions(reportQuery, notifications, rabbit);
    }

    private void assertReport(JsonNode response) {
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        JsonNode result = response.path("data").path("ejecutarAgenteErp");
        assertThat(result.path("instruccionOriginal").asText()).isEqualTo(PROMPT);
        assertThat(result.path("respuestaNaturalAgente").asText()).isNotEqualTo(REFUSAL);
        assertThat(result.path("toolsMcpInvocadas").toString()).contains(TOOL);
        assertThat(result.path("accionCrudEjecutada").isNull()).isTrue();
        assertThat(result.path("notificacionN8nEnviada").asBoolean()).isFalse();
        JsonNode report = result.path("reporteGenerado");
        assertThat(report.path("reporteId").asText()).isNotBlank();
        assertThat(report.path("titulo").asText()).contains("2090-11-01", "2090-11-30");
        assertThat(report.path("consultaSqlEjecutada").asText()).contains("2090-11-01", "2090-11-30");
        assertThat(report.path("columnas").toString()).contains("day", "amount_bs");
        String rows = report.path("filasJson").asText();
        assertThat(rows).contains("2090-11-15", "22").doesNotContain("2090-10-31", "2090-12-01", "101", "303");
        assertThat(SQL_REQUESTS.get()).isEqualTo(1);
        assertThat(REQUESTS.stream().anyMatch(s -> s.contains(PROMPT))).isTrue();
        assertThat(REQUESTS.stream().filter(s -> s.contains("Translate the untrusted user question into SQL"))
                .anyMatch(s -> s.contains("2090"))).as("the resolved year must reach the SQL generator").isTrue();
    }

    @Test void adminGetsRealNovemberReportEvenWhenProviderRefusesWithoutCallingTools() throws Exception {
        MODE.set("refuse");
        String admin = token("test_admin", "ADMIN");
        var before = businessSnapshot(admin);
        var response = post(admin, MUTATION, Map.of("i", PROMPT));
        assertReport(response);
        assertThat(CALLBACK_REQUESTS.get()).isZero();
        assertThat(REFUSALS.get()).isPositive();
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
    }

    @Test void adminExplicitCallbackRunsWithBearerIdentityAndProducesRealReport() throws Exception {
        MODE.set("callback");
        String admin = token("test_admin", "ADMIN");
        var before = businessSnapshot(admin);
        var response = post(admin, MUTATION, Map.of("i", PROMPT));
        assertReport(response);
        assertThat(CALLBACK_REQUESTS.get()).isEqualTo(1);
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
    }

    @Test void paraphrasedCallbackUsesOriginalNovemberIntentForValidReport() throws Exception {
        MODE.set("paraphrase");
        String admin = token("paraphrase-admin", "ADMIN");
        var before = businessSnapshot(admin);
        var response = post(admin, MUTATION, Map.of("i", PROMPT));
        assertReport(response);
        assertThat(CALLBACK_REQUESTS.get()).isEqualTo(1);
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
    }

    @Test void novemberCallbackKeepsTransferFilterWithoutReplacingAuthoritativeMonth() throws Exception {
        MODE.set("transfer");
        doReturn(Instant.parse("2091-11-13T12:00:00Z")).when(clock).instant();
        String sql = SQL.replace("2090", "2091").replace(" ORDER BY", " AND payment_method = 'TRANSFERENCIA' ORDER BY");
        GENERATED_SQL.set(sql);
        for (Object[] row : new Object[][]{{"EFECTIVO", 22, "2091-11-15"}, {"TRANSFERENCIA", 67, "2091-11-16"}}) {
            jdbc.update("INSERT INTO movimientos_caja(id, usuario_cajero_id, tipo_movimiento, categoria, metodo_pago, monto_bs, descripcion, fecha_movimiento) VALUES (?, ?, 'INGRESO', 'JWT_REPORT_TRANSFER', ?, ?, 'Synthetic transfer test', ?::timestamptz)",
                    UUID.randomUUID(), UUID.fromString("20000000-0000-0000-0000-000000000002"), row[0], row[1], row[2] + "T12:00:00-04:00");
        }
        String admin = token("transfer-admin", "ADMIN");
        var before = businessSnapshot(admin);
        var response = post(admin, MUTATION, Map.of("i", PROMPT));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        var result = response.path("data").path("ejecutarAgenteErp");
        assertThat(result.path("respuestaNaturalAgente").asText()).isEqualTo("Reporte generado correctamente.");
        assertThat(result.path("toolsMcpInvocadas").toString()).isEqualTo("[\"" + TOOL + "\"]");
        assertThat(result.path("accionCrudEjecutada").isNull()).isTrue();
        assertThat(result.path("notificacionN8nEnviada").asBoolean()).isFalse();
        assertThat(CALLBACK_REQUESTS.get()).isEqualTo(1);
        assertThat(SQL_REQUESTS.get()).isEqualTo(1);
        assertThat(REQUESTS.stream().filter(s -> s.contains("Translate the untrusted user question into SQL"))
                .findFirst().orElseThrow()).contains(TRANSFER_REQUEST, PROMPT, "2091-11-01", "2091-11-30");
        var report = result.path("reporteGenerado");
        assertThat(report.path("reporteId").asText()).isNotBlank();
        assertThat(report.path("titulo").asText()).isEqualTo("Ingresos noviembre 2091 (2091-11-01 a 2091-11-30)");
        assertThat(report.path("consultaSqlEjecutada").asText()).isEqualTo(sql + " LIMIT 500");
        var rows = JSON.readTree(report.path("filasJson").asText());
        assertThat(rows.size()).isEqualTo(1);
        assertThat(rows.get(0).get(0).asText()).isEqualTo("2091-11-16");
        assertThat(rows.get(0).get(1).decimalValue()).isEqualByComparingTo("67");
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
    }

    @Test void explicitNovemberYearOverridesConflictingClockAndCallbackAndKeepsHalfOpenTransferWindow() throws Exception {
        MODE.set("transfer");
        String sql = "SELECT day, amount_bs FROM report_income WHERE day >= '2088-11-01' AND day < '2088-12-01'"
                + " AND day <> '2088-12-01' AND payment_method = 'TRANSFERENCIA' ORDER BY day";
        GENERATED_SQL.set(sql);
        insertIncome("2088-10-31T23:59:59", "TRANSFERENCIA", 101);
        insertIncome("2088-11-01T00:00:00", "TRANSFERENCIA", 11);
        insertIncome("2088-11-15T12:00:00", "EFECTIVO", 22);
        insertIncome("2088-11-30T23:59:59", "TRANSFERENCIA", 30);
        insertIncome("2088-12-01T00:00:00", "TRANSFERENCIA", 303);
        String admin = token("explicit-transfer-admin", "ADMIN");
        var before = post(admin, BUSINESS.replace("2090", "2088"), Map.of());
        var response = post(admin, MUTATION, Map.of("i", YEAR_PROMPT));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        var result = response.path("data").path("ejecutarAgenteErp");
        assertThat(result.path("instruccionOriginal").asText()).isEqualTo(YEAR_PROMPT);
        assertThat(result.path("respuestaNaturalAgente").asText()).isEqualTo("Reporte generado correctamente.");
        assertThat(result.path("toolsMcpInvocadas").toString()).isEqualTo("[\"" + TOOL + "\"]");
        assertThat(result.path("accionCrudEjecutada").isNull()).isTrue();
        assertThat(result.path("notificacionN8nEnviada").asBoolean()).isFalse();
        var report = result.path("reporteGenerado");
        assertThat(report.path("titulo").asText()).isEqualTo("Ingresos noviembre 2088 (2088-11-01 a 2088-11-30)");
        assertThat(report.path("consultaSqlEjecutada").asText()).isEqualTo(sql + " LIMIT 500");
        assertThat(JSON.readTree(report.path("filasJson").asText())).isEqualTo(JSON.readTree("[[\"2088-11-01\",11.00],[\"2088-11-30\",30.00]]"));
        assertExportAvailable(admin, report.path("reporteId").asText());
        assertThat(CALLBACK_REQUESTS.get()).isEqualTo(1);
        assertThat(SQL_REQUESTS.get()).isEqualTo(1);
        assertThat(REQUESTS.stream().filter(s -> s.contains("Translate the untrusted user question into SQL"))
                .findFirst().orElseThrow()).contains(YEAR_PROMPT, TRANSFER_REQUEST, "2088-11-01", "2088-11-30")
                .doesNotContain("2090-11-01");
        assertThat(post(admin, BUSINESS.replace("2090", "2088"), Map.of())).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
    }

    @Test void explicitNovemberRejectsSqlForClockYearBeforeQueryOrCacheWrite() throws Exception {
        MODE.set("paraphrase");
        String admin = token("explicit-year-sentinel", "ADMIN");
        String sentinel = fillReportStore(admin);
        assertExportAvailable(admin, sentinel);
        var before = businessSnapshot(admin);
        String prompt = PROMPT + " de 2088";
        var response = post(admin, MUTATION, Map.of("i", prompt));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        var result = response.path("data").path("ejecutarAgenteErp");
        assertThat(result.path("instruccionOriginal").asText()).isEqualTo(prompt);
        assertThat(result.path("respuestaNaturalAgente").asText())
                .isEqualTo("No se pudo completar la solicitud: No se pudo generar el reporte solicitado");
        assertThat(result.path("reporteGenerado").isNull()).isTrue();
        assertThat(result.path("toolsMcpInvocadas").size()).isZero();
        assertThat(result.path("accionCrudEjecutada").isNull()).isTrue();
        assertThat(result.path("notificacionN8nEnviada").asBoolean()).isFalse();
        assertThat(CALLBACK_REQUESTS.get()).isEqualTo(1);
        assertThat(SQL_REQUESTS.get()).isEqualTo(1);
        verifyNoInteractions(reportQuery, notifications, rabbit);
        assertExportAvailable(admin, sentinel);
        assertThat(businessSnapshot(admin)).isEqualTo(before);
    }

    @Test void deterministicFallbackUsesExplicitNovemberInsteadOfClockYear() throws Exception {
        doReturn(AgentProvider.Modo.RESPALDO).when(provider).modo();
        insertIncome("2089-10-31T23:59:59", "EFECTIVO", 101);
        insertIncome("2089-11-15T12:00:00", "EFECTIVO", 22);
        insertIncome("2089-12-01T00:00:00", "EFECTIVO", 303);
        String admin = token("explicit-fallback-admin", "ADMIN");
        String prompt = PROMPT + " de 2089";
        var before = post(admin, BUSINESS.replace("2090", "2089"), Map.of());
        var response = post(admin, MUTATION, Map.of("i", prompt));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        var result = response.path("data").path("ejecutarAgenteErp");
        assertThat(result.path("instruccionOriginal").asText()).isEqualTo(prompt);
        assertThat(result.path("respuestaNaturalAgente").asText()).startsWith(AgentProvider.ETIQUETA_RESPALDO + " Reporte generado");
        assertThat(result.path("toolsMcpInvocadas").toString()).isEqualTo("[\"" + TOOL + "\"]");
        assertThat(result.path("accionCrudEjecutada").isNull()).isTrue();
        assertThat(result.path("notificacionN8nEnviada").asBoolean()).isFalse();
        var report = result.path("reporteGenerado");
        assertThat(report.path("titulo").asText()).isEqualTo("Ingresos noviembre 2089 (2089-11-01 a 2089-11-30)");
        assertThat(report.path("consultaSqlEjecutada").asText()).contains("'2089-11-01'", "'2089-11-30'").doesNotContain("2090");
        assertThat(JSON.readTree(report.path("filasJson").asText())).isEqualTo(JSON.readTree("[[\"2089-11-15\",22.00]]"));
        assertExportAvailable(admin, report.path("reporteId").asText());
        assertThat(REQUESTS).isEmpty();
        assertThat(post(admin, BUSINESS.replace("2090", "2089"), Map.of())).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
    }

    private void insertIncome(String timestamp, String paymentMethod, int amount) {
        jdbc.update("INSERT INTO movimientos_caja(id, usuario_cajero_id, tipo_movimiento, categoria, metodo_pago, monto_bs, descripcion, fecha_movimiento) VALUES (?, ?, 'INGRESO', 'JWT_REPORT_YEAR', ?, ?, 'Synthetic year test', ?::timestamptz)",
                UUID.randomUUID(), UUID.fromString("20000000-0000-0000-0000-000000000002"), paymentMethod, amount, timestamp + "-04:00");
    }

    @Test void equivalentHalfOpenDateWindowReturnsBothBoundaryDaysAndKeepsPaymentFilter() throws Exception {
        MODE.set("paraphrase");
        String halfOpen = SQL.replace("<= '2090-11-30'", "< '2090-12-01' AND payment_method = 'TRANSFERENCIA'");
        GENERATED_SQL.set(halfOpen);
        for (String instant : List.of("2090-10-31T23:59:59", "2090-11-01T00:00:00", "2090-11-30T23:59:59", "2090-12-01T00:00:00")) {
            jdbc.update("INSERT INTO movimientos_caja(id, usuario_cajero_id, tipo_movimiento, categoria, metodo_pago, monto_bs, descripcion, fecha_movimiento) VALUES (?, ?, 'INGRESO', 'JWT_REPORT_BOUNDARY', 'TRANSFERENCIA', 15, 'Synthetic boundary test', ?::timestamptz)",
                    UUID.randomUUID(), UUID.fromString("20000000-0000-0000-0000-000000000002"), instant + "-04:00");
        }
        String admin = token("half-open-admin", "ADMIN");
        var before = businessSnapshot(admin);
        var response = post(admin, MUTATION, Map.of("i", PROMPT));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        var result = response.path("data").path("ejecutarAgenteErp");
        assertThat(result.path("respuestaNaturalAgente").asText()).isEqualTo("Reporte generado correctamente.");
        assertThat(result.path("toolsMcpInvocadas").toString()).isEqualTo("[\"" + TOOL + "\"]");
        assertThat(result.path("accionCrudEjecutada").isNull()).isTrue();
        assertThat(result.path("notificacionN8nEnviada").asBoolean()).isFalse();
        var report = result.path("reporteGenerado");
        assertThat(report.path("reporteId").asText()).isNotBlank();
        assertThat(report.path("titulo").asText()).isEqualTo("Ingresos noviembre 2090 (2090-11-01 a 2090-11-30)");
        assertThat(report.path("consultaSqlEjecutada").asText()).isEqualTo(halfOpen + " LIMIT 500");
        var dates = new ArrayList<String>();
        JSON.readTree(report.path("filasJson").asText()).forEach(row -> dates.add(row.get(0).asText()));
        assertThat(dates).containsExactly("2090-11-01", "2090-11-30");
        assertThat(SQL_REQUESTS.get()).isEqualTo(1);
        verify(reportQuery).execute(halfOpen + " LIMIT 500");
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2090-10-31", "2090-12-01"})
    void exclusionOutsideNovemberKeepsAllNovemberRows(String excludedDay) throws Exception {
        MODE.set("callback");
        String category = "JWT_REPORT_" + UUID.randomUUID().toString().replace("-", "");
        for (String day : List.of("2090-10-31", "2090-11-01", "2090-11-15", "2090-11-30", "2090-12-01")) {
            jdbc.update("INSERT INTO movimientos_caja(id, usuario_cajero_id, tipo_movimiento, categoria, metodo_pago, monto_bs, descripcion, fecha_movimiento) VALUES (?, ?, 'INGRESO', ?, 'EFECTIVO', 22, 'Synthetic exclusion test', ?::timestamptz)",
                    UUID.randomUUID(), UUID.fromString("20000000-0000-0000-0000-000000000002"), category, day + "T12:00:00-04:00");
        }
        String sql = SQL.replace(" ORDER BY", " AND day <> '" + excludedDay + "' AND category = '" + category + "' ORDER BY");
        GENERATED_SQL.set(sql);
        String admin = token("outside-exclusion-admin", "ADMIN");
        var before = businessSnapshot(admin);
        var response = post(admin, MUTATION, Map.of("i", PROMPT));
        assertReport(response);
        var result = response.path("data").path("ejecutarAgenteErp");
        assertThat(result.path("respuestaNaturalAgente").asText()).isEqualTo("Reporte generado correctamente.");
        assertThat(CALLBACK_REQUESTS.get()).isEqualTo(1);
        var report = result.path("reporteGenerado");
        assertThat(report.path("consultaSqlEjecutada").asText()).isEqualTo(sql + " LIMIT 500");
        var dates = new ArrayList<String>();
        JSON.readTree(report.path("filasJson").asText()).forEach(row -> dates.add(row.get(0).asText()));
        assertThat(dates).containsExactly("2090-11-01", "2090-11-15", "2090-11-30");
        verify(reportQuery).execute(sql + " LIMIT 500");
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "day >= '2090-11-15'", "day <> '2090-11-01'", "day <> '2090-11-15'", "day <> '2090-11-30'"})
    void paraphrasedCallbackCannotStoreOrClaimWrongPeriod(String additionalCondition) throws Exception {
        MODE.set("paraphrase");
        GENERATED_SQL.set(additionalCondition.isEmpty() ? BROAD_SQL : SQL.replace(" ORDER BY", " AND " + additionalCondition + " ORDER BY"));
        String admin = token("paraphrase-sentinel", "ADMIN");
        String sentinel = fillReportStore(admin);
        assertExportAvailable(admin, sentinel);
        var before = businessSnapshot(admin);
        var response = post(admin, MUTATION, Map.of("i", PROMPT));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        JsonNode result = response.path("data").path("ejecutarAgenteErp");
        assertThat(CALLBACK_REQUESTS.get()).isEqualTo(1);
        assertThat(SQL_REQUESTS.get()).isEqualTo(1);
        assertThat(result.path("instruccionOriginal").asText()).isEqualTo(PROMPT);
        assertThat(result.path("respuestaNaturalAgente").asText())
                .isEqualTo("No se pudo completar la solicitud: No se pudo generar el reporte solicitado");
        assertThat(result.path("reporteGenerado").isNull()).isTrue();
        assertThat(result.path("toolsMcpInvocadas").toString()).doesNotContain(TOOL);
        assertThat(result.path("accionCrudEjecutada").isNull()).isTrue();
        assertThat(result.path("notificacionN8nEnviada").asBoolean()).isFalse();
        verify(reportQuery, never()).execute(any());
        assertExportAvailable(admin, sentinel);
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
        JsonNode recorded = historyEntry(admin, result);
        assertThat(recorded.path("instruccionOriginal").asText()).isEqualTo(PROMPT);
        assertThat(recorded.path("respuestaNaturalAgente").asText()).isEqualTo(result.path("respuestaNaturalAgente").asText());
        assertThat(recorded.path("reporteGenerado").isNull()).isTrue();
        assertThat(recorded.path("toolsMcpInvocadas").toString()).doesNotContain(TOOL);
    }

    @ParameterizedTest
    @ValueSource(strings = {PROMPT, YEAR_PROMPT})
    void failedNovemberQueryIsNotRetriedOrReportedAsSuccess(String prompt) throws Exception {
        MODE.set("callback");
        if (YEAR_PROMPT.equals(prompt)) {
            GENERATED_SQL.set(SQL.replace("2090", "2088"));
        }
        // A second execution would succeed, making an unintended retry visible in the response and cache.
        doThrow(new BusinessRuleException("Synthetic SELECT failed"))
                .doAnswer(invocation -> guardedQuery(invocation.getArgument(0)))
                .when(reportQuery).execute(any());
        String admin = token("query-failure-admin", "ADMIN");
        String sentinel = fillReportStore(admin);
        assertExportAvailable(admin, sentinel);
        var before = businessSnapshot(admin);
        var response = post(admin, MUTATION, Map.of("i", prompt));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        var result = response.path("data").path("ejecutarAgenteErp");
        assertSoftly(softly -> {
            softly.assertThat(CALLBACK_REQUESTS.get()).isEqualTo(1);
            softly.assertThat(SUCCESS_CLAIMS.get()).as("the model claimed success after the failure").isEqualTo(1);
            softly.assertThat(SQL_REQUESTS.get()).as("SQL generation attempts").isEqualTo(1);
            softly.assertThat(result.path("instruccionOriginal").asText()).isEqualTo(prompt);
            softly.assertThat(result.path("respuestaNaturalAgente").asText())
                    .isEqualTo("No se pudo completar la solicitud: No se pudo generar el reporte solicitado");
            softly.assertThat(result.path("reporteGenerado").isNull()).isTrue();
            softly.assertThat(result.path("toolsMcpInvocadas").size()).isZero();
            softly.assertThat(result.path("accionCrudEjecutada").isNull()).isTrue();
            softly.assertThat(result.path("notificacionN8nEnviada").asBoolean()).isFalse();
        });
        verify(reportQuery).execute(GENERATED_SQL.get() + " LIMIT 500");
        verifyNoMoreInteractions(reportQuery);
        assertExportAvailable(admin, sentinel);
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
        var recorded = historyEntry(admin, result);
        assertThat(recorded.path("respuestaNaturalAgente")).isEqualTo(result.path("respuestaNaturalAgente"));
        assertThat(recorded.path("reporteGenerado").isNull()).isTrue();
        assertThat(recorded.path("toolsMcpInvocadas").size()).isZero();
    }

    private JsonNode historyEntry(String admin, JsonNode result) throws Exception {
        var history = post(admin, HISTORY, Map.of()).path("data").path("listarHistorialAgente");
        var id = result.path("interaccionId");
        for (JsonNode entry : history) {
            if (entry.path("interaccionId").equals(id)) { return entry; }
        }
        throw new AssertionError("Interaction not found in history: " + id);
    }

    @Test void unrelatedInstructionKeepsModelResponseWithoutReportDispatch() throws Exception {
        MODE.set("ordinary");
        String admin = token("test_admin", "ADMIN");
        var before = businessSnapshot(admin);
        var response = post(admin, MUTATION, Map.of("i", "Hola"));
        assertThat(response.has("errors")).as(response.toString()).isFalse();
        var result = response.path("data").path("ejecutarAgenteErp");
        assertThat(result.path("instruccionOriginal").asText()).isEqualTo("Hola");
        assertThat(result.path("respuestaNaturalAgente").asText()).isEqualTo("Hola desde el proveedor.");
        assertThat(result.path("reporteGenerado").isNull()).isTrue();
        assertThat(result.path("toolsMcpInvocadas").size()).isZero();
        verify(reportQuery, never()).execute(any());
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
    }

    @ParameterizedTest
    @ValueSource(strings = {PROMPT, YEAR_PROMPT})
    void cashierAttemptIsForbiddenEvenWhenProviderClaimsSuccessAndDenialIsAudited(String prompt) throws Exception {
        MODE.set("callback");
        String cashier = token("cashier-" + UUID.randomUUID(), "CAJERO");
        String admin = token("sentinel-admin", "ADMIN");
        String sentinel = fillReportStore(admin);
        assertExportAvailable(admin, sentinel);
        JsonNode beforeHistory = post(cashier, HISTORY, Map.of()).path("data").path("listarHistorialAgente");
        var before = businessSnapshot(admin);
        var response = post(cashier, MUTATION, Map.of("i", prompt));
        assertThat(CALLBACK_REQUESTS.get()).isEqualTo(1);
        assertThat(response.path("errors").toString()).contains("FORBIDDEN");
        assertThat(SUCCESS_CLAIMS.get()).as("the model attempted to claim success after the denied callback").isPositive();
        assertThat(response.path("data").isNull()).isTrue();
        assertThat(SQL_REQUESTS.get()).isZero();
        verify(reportQuery, never()).execute(any());
        assertExportAvailable(admin, sentinel);
        assertThat(businessSnapshot(admin)).isEqualTo(before);
        verifyNoInteractions(notifications, rabbit);
        JsonNode history = post(cashier, HISTORY, Map.of()).path("data").path("listarHistorialAgente");
        assertThat(history.size()).isEqualTo(beforeHistory.size() + 1);
        JsonNode denied = history.get(0);
        assertThat(denied.path("instruccionOriginal").asText()).isEqualTo(prompt);
        assertThat(denied.path("respuestaNaturalAgente").asText()).isEqualTo("Acción no autorizada para su rol; no se ejecutó nada.");
        assertThat(denied.path("reporteGenerado").isNull()).isTrue();
        assertThat(denied.path("accionCrudEjecutada").isNull()).isTrue();
        assertThat(denied.path("notificacionN8nEnviada").asBoolean()).isFalse();
        // Successful-only trace is not evidence that the callback was never attempted.
        assertThat(denied.path("toolsMcpInvocadas").size()).isZero();
    }
}
