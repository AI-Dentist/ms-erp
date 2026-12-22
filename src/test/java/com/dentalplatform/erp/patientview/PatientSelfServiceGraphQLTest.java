package com.dentalplatform.erp.localprofile;

import com.dentalplatform.erp.financebilling.application.port.ReceiptPdfGeneratorPort;
import com.dentalplatform.erp.financebilling.application.port.ReceiptStoragePort;
import com.dentalplatform.erp.support.EmbeddedPostgresSupport;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.micrometer.context.ContextSnapshotFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.graphql.ExecutionGraphQlService;
import org.springframework.graphql.execution.ErrorType;
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.dentalplatform.erp.localprofile.LocalProfileHttpSupport.HTTP;
import static com.dentalplatform.erp.localprofile.LocalProfileHttpSupport.JSON;
import static com.dentalplatform.erp.localprofile.LocalProfileHttpSupport.graphql;
import static org.assertj.core.api.Assertions.assertThat;

/** Signed JWTs cross the HTTP security boundary; fixtures are created through staff GraphQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PatientSelfServiceGraphQLTest {
    private static final EmbeddedOidc OIDC = EmbeddedOidc.started();
    private static final String DATABASE = "erp_patient_self_service";
    private static final String SERVICE = "70000000-0000-0000-0000-000000000001";
    private static final String CASHIER = "20000000-0000-0000-0000-000000000002";
    private static final List<String> QUERIES = List.of(
            "{ miPerfilPaciente { id ciNit nombres apellidos } }",
            "{ misCuotas { id numeroCuota montoCuotaBs estado } }",
            "{ misPagos { id numeroRecibo montoTotalBs ciNitCliente } }");

    @LocalServerPort int port;
    @Autowired ExecutionGraphQlService graphQlService;
    @MockitoBean RabbitTemplate rabbit;
    @MockitoBean ReceiptPdfGeneratorPort pdf;
    @MockitoBean ReceiptStoragePort storage;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) throws Exception {
        try (Connection c = EmbeddedPostgresSupport.postgres().getPostgresDatabase().getConnection();
             var s = c.createStatement()) {
            if (!s.executeQuery("SELECT 1 FROM pg_database WHERE datname='" + DATABASE + "'").next()) {
                s.execute("CREATE DATABASE " + DATABASE);
            }
        }
        r.add("spring.datasource.url", () -> EmbeddedPostgresSupport.jdbcUrl(DATABASE));
        r.add("spring.datasource.username", () -> "postgres");
        r.add("spring.datasource.password", () -> "postgres");
        r.add("spring.rabbitmq.listener.simple.auto-startup", () -> false);
        r.add("spring.rabbitmq.listener.direct.auto-startup", () -> false);
        r.add("erp.catalog-outbox.enabled", () -> false);
        r.add("erp.billing-saga.outbox.enabled", () -> false);
        r.add("erp.security.dev-mode", () -> false);
        r.add("erp.security.local-dev-user.enabled", () -> false);
        r.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> OIDC.issuer);
    }

    @AfterAll static void close() { OIDC.close(); }

    private String token(String role, String username, Object patientClaim) throws Exception {
        var builder = new JWTClaimsSet.Builder().issuer(OIDC.issuer).subject("unlinked-subject")
                .audience("ms-erp").claim("preferred_username", username)
                .claim("realm_access", Map.of("roles", List.of(role)))
                .issueTime(Date.from(Instant.now().minusSeconds(30)))
                .expirationTime(Date.from(Instant.now().plusSeconds(300)));
        if (patientClaim != null) builder.claim("paciente_id", patientClaim);
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(OIDC.key.getKeyID()).build(),
                builder.build());
        jwt.sign(new RSASSASigner(OIDC.key));
        return jwt.serialize();
    }

    private JsonNode response(String query, String token) throws Exception {
        var http = graphql(port, query, Map.of("Authorization", "Bearer " + token));
        assertThat(http.statusCode()).isEqualTo(200);
        return JSON.readTree(http.body());
    }

    private JsonNode success(String query, String token) throws Exception {
        var body = response(query, token);
        assertThat(body.has("errors")).as(body.toString()).isFalse();
        return body.path("data");
    }

    private void forbidden(String query, String token) throws Exception {
        var body = response(query, token);
        assertThat(body.path("data").isNull()).as(body.toString()).isTrue();
        assertThat(body.path("errors").size()).as(body.toString()).isEqualTo(1);
        assertThat(body.path("errors").get(0).path("extensions").path("classification").asText())
                .as(body.toString()).isEqualTo("FORBIDDEN");
    }

    private record Fixture(String patient, String ci, String quota, String receipt) { }

    private Fixture fixture(String admin, int quantity) throws Exception {
        String ci = "P" + UUID.randomUUID().toString().substring(0, 8);
        String patient = success("""
                mutation { crearPaciente(input: {ciNit: "%s", nombres: "Patient", apellidos: "Test",
                  telefonoWhatsapp: "70000000"}) { id } }
                """.formatted(ci), admin).path("crearPaciente").path("id").asText();
        var order = success("""
                mutation { crearOrdenCobroManual(input: {pacienteId: "%s", items: [
                  {servicioId: "%s", cantidad: %d}]}) { id cuotas { id } } }
                """.formatted(patient, SERVICE, quantity), admin).path("crearOrdenCobroManual");
        assertThat(order.path("cuotas").size()).isEqualTo(1);
        String quota = order.path("cuotas").get(0).path("id").asText();
        String receipt = success("""
                mutation { cobrarCuotaEnEfectivo(input: {cuotaId: "%s", usuarioCajeroId: "%s",
                  ciNitCliente: "%s", razonSocialCliente: "Patient Test"}) { id } }
                """.formatted(quota, CASHIER, ci), admin).path("cobrarCuotaEnEfectivo").path("id").asText();
        return new Fixture(patient, ci, quota, receipt);
    }

    private void assertSelf(Fixture expected, String token, int amount) throws Exception {
        var profile = success(QUERIES.get(0), token).path("miPerfilPaciente");
        assertThat(profile.path("id").asText()).isEqualTo(expected.patient());
        assertThat(profile.path("ciNit").asText()).isEqualTo(expected.ci());
        var quotas = success(QUERIES.get(1), token).path("misCuotas");
        assertThat(quotas.size()).isEqualTo(1);
        assertThat(quotas.get(0).path("id").asText()).isEqualTo(expected.quota());
        assertThat(quotas.get(0).path("estado").asText()).isEqualTo("PAGADA");
        assertThat(quotas.get(0).path("montoCuotaBs").asDouble()).isEqualTo((double) amount);
        var receipts = success(QUERIES.get(2), token).path("misPagos");
        assertThat(receipts.size()).isEqualTo(1);
        assertThat(receipts.get(0).path("id").asText()).isEqualTo(expected.receipt());
        assertThat(receipts.get(0).path("ciNitCliente").asText()).isEqualTo(expected.ci());
        assertThat(receipts.get(0).path("montoTotalBs").asDouble()).isEqualTo((double) amount);
    }

    @Test
    void signedClaimAloneScopesAllReadsAndRoleMatrixRejectsEscalation() throws Exception {
        String admin = token("ADMIN", "admin", null);
        Fixture a = fixture(admin, 1);
        Fixture b = fixture(admin, 2);
        String tokenA = token("PACIENTE", b.ci(), a.patient());
        String tokenB = token("PACIENTE", a.ci(), b.patient());
        assertSelf(a, tokenA, 100);
        assertSelf(b, tokenB, 200);
        // Identical issuer/subject/roles but changed patient claim must never replay another patient's data.
        var subjects = List.of(Map.entry(tokenA, a.patient()), Map.entry(tokenB, b.patient()));
        String directKey = "patient-claim-" + UUID.randomUUID();
        String selectedKey = "patient-claim-" + UUID.randomUUID();
        for (var scoped : subjects) {
            var direct = graphql(port, QUERIES.getFirst(),
                    Map.of("Authorization", "Bearer " + scoped.getKey(), "Idempotency-Key", directKey));
            assertPrivateProfile(direct, "miPerfilPaciente", scoped.getValue());
            var selected = selectedProfile(scoped.getKey(), selectedKey);
            assertPrivateProfile(selected, "profile", scoped.getValue());
        }

        for (String query : QUERIES) {
            for (String role : List.of("ADMIN", "CAJERO", "RECEPCIONISTA", "ODONTOLOGO", "UNKNOWN")) {
                forbidden(query, token(role, a.ci(), a.patient()));
            }
            for (Object claim : List.of("", "  ", "not-a-uuid", "1-1-1-1-1",
                    " " + a.patient(), 123, List.of(a.patient()))) {
                forbidden(query, token("PACIENTE", a.ci(), claim));
            }
            forbidden(query, token("PACIENTE", a.ci(), null));
        }
        for (String query : List.of("{ listarPacientes { id } }", "{ listarOrdenesCobro { id } }",
                "mutation { eliminarPaciente(id: \"" + b.patient() + "\") }")) {
            forbidden(query, tokenA);
        }
        for (String field : List.of("miPerfilPaciente", "misCuotas", "misPagos")) {
            var body = response("{ " + field + "(pacienteId: \"" + b.patient() + "\") { id } }", tokenA);
            assertThat(body.path("errors").get(0).path("message").asText())
                    .contains("UnknownArgument").contains("pacienteId");
            assertThat(body.path("data").isMissingNode() || body.path("data").isNull()).isTrue();
        }
        assertSelf(a, tokenA, 100);
        assertSelf(b, tokenB, 200);

        // Patient can generate QR only for their own pending installment, never for another patient's installment
        String pendingOrderA = success("""
                mutation { crearOrdenCobroManual(input: {pacienteId: "%s", items: [
                  {servicioId: "%s", cantidad: 1}]}) { cuotas { id } } }
                """.formatted(a.patient(), SERVICE), admin).path("crearOrdenCobroManual").path("cuotas").get(0).path("id").asText();
        var ownQr = success("""
                mutation { generarQrPagoFacil(cuotaId: "%s", ciNitCliente: "%s", razonSocialCliente: "Patient A") {
                  cuotaId pagofacilTransactionId qrImagenBase64 estado
                } }
                """.formatted(pendingOrderA, a.ci()), tokenA).path("generarQrPagoFacil");
        assertThat(ownQr.path("cuotaId").asText()).isEqualTo(pendingOrderA);
        assertThat(ownQr.path("qrImagenBase64").asText()).isNotBlank();
        assertThat(ownQr.path("estado").asText()).isEqualTo("GENERADO");
        forbidden("""
                mutation { generarQrPagoFacil(cuotaId: "%s", ciNitCliente: "%s", razonSocialCliente: "Patient B") { id } }
                """.formatted(pendingOrderA, b.ci()), tokenB);

        assertThat(success("{ obtenerPacientePorId(id: \"" + b.patient() + "\") { activo } }", admin)
                .path("obtenerPacientePorId").path("activo").asBoolean()).isTrue();
    }

    private HttpResponse<String> selectedProfile(String token, String key) throws Exception {
        String document = """
                query Unselected { __typename }
                query Selected { ...Outer }
                fragment Outer on Query { ... on Query { ...Inner } }
                fragment Inner on Query { profile: miPerfilPaciente { id } }
                """;
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/graphql"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("query", document, "operationName", "Selected"))))
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertPrivateProfile(HttpResponse<String> http, String field, String patient) {
        assertThat(http.statusCode()).isEqualTo(200);
        assertThat(http.headers().allValues("Cache-Control").stream()
                .flatMap(value -> java.util.Arrays.stream(value.split(",")))
                .map(String::trim))
                .contains("no-store");
        assertThat(http.headers().firstValue("X-ERP-No-Replay")).hasValue("true");
        assertThat(http.headers().firstValue("Idempotency-Replayed")).isEmpty();
        var body = JSON.readTree(http.body());
        assertThat(body.has("errors")).isFalse();
        assertThat(body.at("/data/" + field + "/id").asText()).isEqualTo(patient);
    }

    @Test
    @WithMockUser(roles = "PACIENTE")
    void nonJwtPatientAuthenticationIsForbidden() {
        ExecutionGraphQlService secured = request -> graphQlService.execute(request)
                .contextWrite(ctx -> ContextSnapshotFactory.builder().build().captureAll().updateContext(ctx));
        var tester = ExecutionGraphQlServiceTester.create(secured);
        for (String query : QUERIES) {
            tester.document(query).execute().errors()
                    .expect(error -> error.getErrorType() == ErrorType.FORBIDDEN).verify();
        }
    }
}
