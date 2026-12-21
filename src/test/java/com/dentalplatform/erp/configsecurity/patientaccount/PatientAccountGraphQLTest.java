package com.dentalplatform.erp.configsecurity.patientaccount;

import com.dentalplatform.erp.support.IntegrationTestBase;
import com.dentalplatform.erp.configsecurity.application.usecase.RegistrarAuditoriaUseCase;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.graphql.test.tester.GraphQlTester;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;

import static org.assertj.core.api.Assertions.assertThat;

/** GraphQL-facing provisioning tests with a loopback Keycloak Admin API substitute. */
@WithMockUser(username = "admin", roles = "ADMIN")
class PatientAccountGraphQLTest extends IntegrationTestBase {
    @MockitoSpyBean RegistrarAuditoriaUseCase audit;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.web.context.WebApplicationContext web;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.boot.web.servlet.FilterRegistrationBean<com.dentalplatform.erp.shared.infrastructure.idempotency.IdempotencyFilter> idempotency;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<String> calls = new CopyOnWriteArrayList<>();
    private static final List<JsonNode> creations = new CopyOnWriteArrayList<>();
    private static final List<JsonNode> roleMappings = new CopyOnWriteArrayList<>();
    private static volatile boolean failCreate;
    private static volatile boolean conflictCreate;
    private static volatile boolean failRole;
    private static volatile String createdId;
    private static final List<String> tokenForms = new CopyOnWriteArrayList<>();
    private static final List<String> tokenContentTypes = new CopyOnWriteArrayList<>();
    private static final HttpServer keycloak = startServer();
    private static final String CREATE = """
            mutation($id: ID!) {
              crearCuentaPaciente(pacienteId: $id) { pacienteId username passwordTemporal }
            }
            """;

    @DynamicPropertySource
    static void keycloakProperties(DynamicPropertyRegistry properties) {
        properties.add("KEYCLOAK_ADMIN_BASE_URL", () -> "http://127.0.0.1:" + keycloak.getAddress().getPort());
        properties.add("KEYCLOAK_ADMIN_REALM", () -> "dental-erp");
        properties.add("KEYCLOAK_ADMIN_CLIENT_ID", () -> "synthetic-client");
        properties.add("KEYCLOAK_ADMIN_CLIENT_SECRET", () -> "synthetic-secret");
    }

    private static HttpServer startServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", PatientAccountGraphQLTest::respond);
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        calls.add(method + " " + path);
        byte[] request = exchange.getRequestBody().readAllBytes();
        int status = 200;
        String body = "";
        if (path.endsWith("/protocol/openid-connect/token")) {
            tokenForms.add(new String(request, StandardCharsets.UTF_8));
            tokenContentTypes.add(exchange.getRequestHeaders().getFirst("Content-Type"));
            body = "{\"access_token\":\"synthetic-token\",\"expires_in\":300,\"token_type\":\"Bearer\"}";
        } else if (path.endsWith("/roles/PACIENTE")) {
            body = "{\"id\":\"patient-role-id\",\"name\":\"PACIENTE\"}";
        } else if (path.endsWith("/users") && method.equals("POST")) {
            creations.add(JSON.readTree(request));
            status = conflictCreate ? 409 : failCreate ? 503 : 201;
            createdId = UUID.randomUUID().toString();
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + keycloak.getAddress().getPort()
                    + "/admin/realms/dental-erp/users/" + createdId);
        } else if (path.endsWith("/role-mappings/realm") && method.equals("POST")) {
            roleMappings.add(JSON.readTree(request));
            status = failRole ? 503 : 204;
        } else if (method.equals("DELETE")) {
            status = 204;
        } else if (path.endsWith("/users") && method.equals("GET")) {
            body = "[]";
        } else {
            status = 404;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length != 0) exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @AfterAll static void stopServer() { keycloak.stop(0); }

    @BeforeEach void resetProvider() {
        graphQl = graphQl.mutate().responseTimeout(java.time.Duration.ofSeconds(30)).build();
        calls.clear();
        creations.clear();
        roleMappings.clear();
        tokenForms.clear();
        tokenContentTypes.clear();
        failCreate = false;
        conflictCreate = false;
        failRole = false;
        createdId = null;
    }

    private static final String FIXED_409 = "{\"error\":\"La cuenta ya fue creada\"}";

    private org.springframework.test.web.servlet.MockMvc mvc() {
        return org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(web)
                .apply(org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity())
                .addFilter(idempotency.getFilter(), "/graphql").build();
    }

    private int accountRows() {
        return jdbc.queryForObject("SELECT count(*) FROM usuarios WHERE paciente_id IS NOT NULL", Integer.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "mutation($id:ID!){ once:crearCuentaPaciente(pacienteId:$id){ passwordTemporal } }",
            "mutation($id:ID!){ ...Secret } fragment Secret on Mutation { once:crearCuentaPaciente(pacienteId:$id){ passwordTemporal } }"
    })
    void replayOfSameKeyAndPatientReturnsFixedConflictWithoutCredential(String query) throws Exception {
        Patient patient = patient();
        var mvc = mvc();
        String key = "patient-once-" + UUID.randomUUID();
        String body = JSON.writeValueAsString(Map.of("query", query, "variables", Map.of("id", patient.id())));
        var first = http(mvc, key, body, 200);
        assertThat(first.getHeader("Cache-Control")).contains("no-store");
        assertThat(first.getHeader("Idempotency-Replayed")).isNull();
        JsonNode created = JSON.readTree(first.getContentAsString());
        assertThat(created.has("errors")).isFalse();
        String password = created.at("/data/once/passwordTemporal").asText();
        assertThat(password).isNotBlank();
        int rows = accountRows();
        List<String> keycloakCalls = List.copyOf(calls);

        for (int i = 0; i < 2; i++) {
            var replay = http(mvc, key, body, 409);
            assertThat(replay.getHeader("Idempotency-Replayed")).isEqualTo("true");
            assertThat(replay.getContentAsString()).isEqualTo(FIXED_409);
            assertThat(replay.getContentAsString()).doesNotContain(password);
        }
        assertThat(creations).hasSize(1);
        assertThat(calls).isEqualTo(keycloakCalls);
        assertThat(accountRows()).isEqualTo(rows);
    }

    @Test
    void sameKeyForDifferentPatientIsRejectedWithoutKeycloakOrWrites() throws Exception {
        Patient first = patient();
        Patient other = patient();
        var mvc = mvc();
        String key = "patient-key-" + UUID.randomUUID();
        String query = "mutation($id:ID!){ crearCuentaPaciente(pacienteId:$id){ passwordTemporal } }";
        http(mvc, key, JSON.writeValueAsString(Map.of("query", query, "variables", Map.of("id", first.id()))), 200);
        int rows = accountRows();
        List<String> keycloakCalls = List.copyOf(calls);
        List<Object> beforeUsers = asRole("ADMIN", this::users);
        List<Object> beforeAudits = asRole("ADMIN", this::audits);

        var rejected = http(mvc, key, JSON.writeValueAsString(Map.of("query", query, "variables", Map.of("id", other.id()))), 422);
        assertThat(rejected.getContentAsString())
                .isEqualTo("{\"error\":\"La Idempotency-Key ya fue usada con una solicitud diferente\"}");
        assertThat(rejected.getContentAsString()).doesNotContain("passwordTemporal");
        assertThat(creations).hasSize(1);
        assertThat(calls).isEqualTo(keycloakCalls);
        assertThat(accountRows()).isEqualTo(rows);
        assertThat(asRole("ADMIN", this::users)).isEqualTo(beforeUsers);
        assertThat(asRole("ADMIN", this::audits)).isEqualTo(beforeAudits);
    }

    @Test
    void requestSideMarkerHeadersCannotChangeProvisioningCompletion() throws Exception {
        Patient patient = patient();
        var mvc = mvc();
        String key = "patient-hdr-" + UUID.randomUUID();
        String body = JSON.writeValueAsString(Map.of("query", CREATE, "variables", Map.of("id", patient.id())));
        for (String header : List.of("X-ERP-No-Replay", "X-ERP-Account-Created")) {
            var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/graphql")
                    .contentType("application/json").accept("application/json").header("Idempotency-Key", key + header)
                    .header(header, "true")
                    .content(JSON.writeValueAsString(Map.of("query", "{ listarRoles { codigo } }")))).andReturn();
            if (result.getRequest().isAsyncStarted()) {
                result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(result)).andReturn();
            }
            var again = http(mvc, key + header, JSON.writeValueAsString(Map.of("query", "{ listarRoles { codigo } }")), 200);
            assertThat(again.getHeader("Idempotency-Replayed")).isEqualTo("true");
        }
        http(mvc, key, body, 200);
        assertThat(http(mvc, key, body, 409).getContentAsString()).isEqualTo(FIXED_409);
        assertThat(creations).hasSize(1);
    }

    @Test
    void failedProvisioningKeepsKeyRetryableAndThenCompletes() throws Exception {
        Patient patient = patient();
        var mvc = mvc();
        String key = "patient-retry-" + UUID.randomUUID();
        String body = JSON.writeValueAsString(Map.of("query", CREATE, "variables", Map.of("id", patient.id())));
        failCreate = true;
        var failed = http(mvc, key, body, 200);
        assertThat(JSON.readTree(failed.getContentAsString()).has("errors")).isTrue();
        failCreate = false;
        var retry = http(mvc, key, body, 200);
        assertThat(retry.getHeader("Idempotency-Replayed")).isNull();
        assertThat(JSON.readTree(retry.getContentAsString()).at("/data/crearCuentaPaciente/passwordTemporal").asText()).isNotBlank();
        assertThat(http(mvc, key, body, 409).getContentAsString()).isEqualTo(FIXED_409);
    }

    private org.springframework.mock.web.MockHttpServletResponse http(
            org.springframework.test.web.servlet.MockMvc mvc, String key, String body, int status) throws Exception {
        var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/graphql")
                .contentType("application/json").accept("application/json").header("Idempotency-Key", key)
                .content(body)).andReturn();
        if (result.getRequest().isAsyncStarted()) {
            result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(result)).andReturn();
        }
        assertThat(result.getResponse().getStatus()).isEqualTo(status);
        return result.getResponse();
    }

    private record Patient(String id, String ci, String email) { }

    private Patient patient() {
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        String ci = "p-" + suffix;
        String email = "patient-" + suffix + "@example.test";
        String id = graphQl.document("""
                mutation($input: CrearPacienteInput!) { crearPaciente(input: $input) { id } }
                """).variable("input", Map.of("ciNit", ci, "nombres", "Test", "apellidos", "Patient",
                        "telefonoWhatsapp", "+59170012345", "email", email)).execute()
                .path("crearPaciente.id").entity(String.class).get();
        return new Patient(id, ci, email);
    }

    private GraphQlTester.Response provision(Patient patient) {
        return graphQl.document(CREATE).variable("id", patient.id()).execute();
    }

    private <T> T asRole(String role, Supplier<T> action) {
        var old = SecurityContextHolder.getContext();
        var context = SecurityContextHolder.createEmptyContext();
        var jwt = Jwt.withTokenValue("synthetic-token").header("alg", "RS256").subject("synthetic-subject")
                .claim("preferred_username", "admin").build();
        context.setAuthentication(new JwtAuthenticationToken(jwt, AuthorityUtils.createAuthorityList("ROLE_" + role)));
        SecurityContextHolder.setContext(context);
        try { return action.get(); } finally { SecurityContextHolder.setContext(old); }
    }

    private void error(GraphQlTester.Response response, String expected) {
        response.errors().satisfy(errors -> {
            assertThat(errors).hasSize(1);
            assertThat(errors.getFirst().getErrorType().toString()).isEqualTo(expected);
        });
        response.path("crearCuentaPaciente").pathDoesNotExist();
    }

    private List<Object> users() {
        return graphQl.document("{ listarUsuarios { id username email nombreCompleto activo rol { codigo } } }")
                .execute().path("listarUsuarios").entityList(Object.class).get();
    }

    private List<Object> audits() {
        return graphQl.document("{ listarAuditLogs(limite:500) { id accion entidadId detalleJson } }")
                .execute().path("listarAuditLogs").entityList(Object.class).get();
    }

    private String success(Patient patient, String role) {
        var response = asRole(role, () -> provision(patient));
        response.path("crearCuentaPaciente.pacienteId").entity(String.class).isEqualTo(patient.id());
        response.path("crearCuentaPaciente.username").entity(String.class).isEqualTo(patient.ci());
        String password = response.path("crearCuentaPaciente.passwordTemporal").entity(String.class).get();
        assertThat(password).hasSizeGreaterThanOrEqualTo(8);
        return password;
    }

    @ParameterizedTest
    @ValueSource(strings = {"ADMIN", "RECEPCIONISTA"})
    void staffCreatesAccountWithPatientIdentityAndOneTimeCredential(String role) {
        Patient patient = patient();
        String password = success(patient, role);
        assertThat(tokenContentTypes).containsExactly("application/x-www-form-urlencoded");
        assertThat(tokenForms).containsExactly("grant_type=client_credentials&client_id=synthetic-client&client_secret=synthetic-secret");
        assertThat(creations).hasSize(1);
        JsonNode user = creations.getFirst();
        assertThat(user.path("username").asString()).isEqualTo(patient.ci());
        assertThat(user.path("firstName").asString()).isEqualTo("Test");
        assertThat(user.path("lastName").asString()).isEqualTo("Patient");
        assertThat(user.path("email").asString()).isEqualTo(patient.email());
        assertThat(user.at("/attributes/paciente_id/0").asString()).isEqualTo(patient.id());
        assertThat(user.path("requiredActions").toString()).contains("UPDATE_PASSWORD");
        assertThat(user.at("/credentials/0/value").asString()).isEqualTo(password);
        assertThat(user.at("/credentials/0/temporary").asBoolean()).isTrue();
        assertThat(roleMappings).hasSize(1);
        assertThat(roleMappings.getFirst().at("/0/name").asString()).isEqualTo("PACIENTE");
        assertThat(users().toString()).contains(patient.ci()).doesNotContain(password);
        assertThat(audits().toString()).doesNotContain(password);
        error(provision(patient), "CONFLICT");
        assertThat(creations).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CAJERO", "ODONTOLOGO", "PACIENTE"})
    void otherRolesCannotProvision(String role) {
        Patient patient = patient();
        List<Object> beforeUsers = users();
        List<Object> beforeAudits = audits();
        error(asRole(role, () -> provision(patient)), "FORBIDDEN");
        assertThat(users()).isEqualTo(beforeUsers);
        assertThat(audits()).isEqualTo(beforeAudits);
        assertThat(calls).isEmpty();
    }

    @Test void nonexistentPatientIsNotProvisioned() {
        Patient missing = new Patient(UUID.randomUUID().toString(), "unused", "unused@example.test");
        List<Object> before = users();
        error(provision(missing), "NOT_FOUND");
        assertThat(users()).isEqualTo(before);
        assertThat(calls).isEmpty();
    }

    @Test void blankDocumentIsRejectedBeforeContactingKeycloak() {
        Patient patient = patient();
        // Legacy rows can contain a blank value even though ci_nit itself is NOT NULL.
        jdbc.update("UPDATE pacientes SET ci_nit = ? WHERE id = ?", " ", UUID.fromString(patient.id()));
        List<Object> before = users();
        List<Object> beforeAudits = audits();
        error(provision(patient), "BAD_REQUEST");
        assertThat(users()).isEqualTo(before);
        assertThat(audits()).isEqualTo(beforeAudits);
        assertThat(calls).isEmpty();
    }

    @Test void existingStaffUsernameIsNotAdoptedOrDeleted() {
        Patient patient = patient();
        graphQl.document("mutation($i:CrearUsuarioInput!) { crearUsuario(input:$i) { id } }")
                .variable("i", Map.of("rolCodigo", "CAJERO", "username", patient.ci(),
                        "email", "staff-" + patient.email(), "nombreCompleto", "Staff User",
                        "password", "Synthetic2026!"))
                .execute().path("crearUsuario.id").entity(String.class).get();
        List<Object> before = users();
        List<Object> beforeAudits = audits();
        error(provision(patient), "CONFLICT");
        assertThat(users()).isEqualTo(before);
        assertThat(audits()).isEqualTo(beforeAudits);
        assertThat(calls).noneMatch(call -> call.startsWith("DELETE "));
    }

    @Test void concurrentRequestsCreateOnlyOneAccount() throws Exception {
        Patient patient = patient();
        CountDownLatch start = new CountDownLatch(1);
        Supplier<Boolean> attempt = () -> asRole("ADMIN", () -> {
            try {
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            GraphQlTester.Response response = provision(patient);
            AtomicBoolean rejected = new AtomicBoolean(false);
            response.errors().satisfy(errors -> {
                if (!errors.isEmpty()) {
                    assertThat(errors).hasSize(1);
                    assertThat(errors.getFirst().getErrorType().toString()).isEqualTo("CONFLICT");
                    rejected.set(true);
                }
            });
            if (!rejected.get()) response.path("crearCuentaPaciente.pacienteId").entity(String.class).isEqualTo(patient.id());
            return rejected.get();
        });
        var first = CompletableFuture.supplyAsync(attempt);
        var second = CompletableFuture.supplyAsync(attempt);
        start.countDown();
        assertThat(List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(false, true);
        assertThat(creations).hasSize(1);
    }

    @Test void persistenceFailureDeletesOnlyCreatedIdentityAndAllowsRetry() {
        Patient patient = patient();
        List<Object> before = users();
        List<Object> beforeAudits = audits();
        AtomicBoolean fail = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (fail.get() && "IDENTIDAD_USUARIO_VINCULADA".equals(invocation.getArgument(0)))
                throw new TransientDataAccessResourceException("Synthetic audit outage");
            return invocation.callRealMethod();
        }).when(audit).registrar(anyString(), anyString(), any(UUID.class), anyMap());
        try {
            error(provision(patient), "INTERNAL_ERROR");
            assertThat(users()).isEqualTo(before);
            assertThat(audits()).isEqualTo(beforeAudits);
            assertThat(calls).filteredOn(call -> call.startsWith("DELETE "))
                    .containsExactly("DELETE /admin/realms/dental-erp/users/" + createdId);
        } finally { fail.set(false); }
        success(patient, "ADMIN");
    }

    @Test void keycloakConflictNeverAdoptsOrDeletesExistingIdentity() {
        Patient patient = patient();
        List<Object> before = users();
        List<Object> beforeAudits = audits();
        conflictCreate = true;
        error(provision(patient), "CONFLICT");
        assertThat(users()).isEqualTo(before);
        assertThat(audits()).isEqualTo(beforeAudits);
        assertThat(calls).noneMatch(call -> call.startsWith("DELETE "));
        conflictCreate = false;
        success(patient, "ADMIN");
    }

    @Test void patientWithoutEmailDoesNotSendPlaceholderToKeycloak() {
        Patient patient = patient();
        jdbc.update("UPDATE pacientes SET email = NULL WHERE id = ?", UUID.fromString(patient.id()));
        success(patient, "ADMIN");
        assertThat(creations.getFirst().has("email")).isFalse();
        assertThat(users().toString()).contains("patient-" + patient.id() + "@accounts.invalid");
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "role"})
    void upstreamFailureLeavesNoAccountAndRetrySucceeds(String failure) {
        Patient patient = patient();
        List<Object> before = users();
        List<Object> beforeAudits = audits();
        failCreate = failure.equals("create");
        failRole = failure.equals("role");
        error(provision(patient), "SERVICE_UNAVAILABLE");
        assertThat(users()).isEqualTo(before);
        assertThat(audits()).isEqualTo(beforeAudits);
        if (failRole) assertThat(calls).filteredOn(call -> call.startsWith("DELETE "))
                .containsExactly("DELETE /admin/realms/dental-erp/users/" + createdId);
        else assertThat(calls).noneMatch(call -> call.startsWith("DELETE "));
        failCreate = false;
        failRole = false;
        success(patient, "ADMIN");
        error(provision(patient), "CONFLICT");
    }
}
