package com.dentalplatform.erp.shared.infrastructure.idempotency;

import com.dentalplatform.erp.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Runs the filter through the real Spring GraphQL MVC handler, which completes requests asynchronously.
 */
class IdempotencyGraphQlIntegrationTest extends IntegrationTestBase {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private FilterRegistrationBean<IdempotencyFilter> idempotencyFilter;

    private MockMvc mvc;

    @BeforeEach
    void setUpMvc() {
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .apply(springSecurity())
                .addFilter(idempotencyFilter.getFilter(), "/graphql")
                .build();
    }

    @Test
    void storesAndReplaysTheRealGraphQlBody() throws Exception {
        String key = "it-" + System.nanoTime();
        String body = "{\"query\":\"mutation { actualizarConfiguracionEmpresa(input: {nombreComercial: \\\"Clínica Dental Sonrisa Cruceña\\\", razonSocial: \\\"Sonrisa Cruceña Servicios Odontológicos S.R.L.\\\", nit: \\\"1023456029\\\", direccion: \\\"Av. San Martín #155, Equipetrol Norte, Santa Cruz de la Sierra\\\", telefonoContacto: \\\"+591 3 3412233\\\"}) { nit } }\"}";
        Integer auditBefore = jdbc.queryForObject("SELECT count(*) FROM audit_logs", Integer.class);

        String first = execute(key, body);
        String second = execute(key, body);

        assertThat(first).contains("\"nit\":\"1023456029\"").doesNotContain("errors");
        assertThat(second).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs", Integer.class))
                .as("the mutation must run only once").isEqualTo(auditBefore + 1);
        assertThat(jdbc.queryForObject("SELECT response_payload::text FROM idempotency_keys WHERE idempotency_key = ?",
                String.class, key)).contains("1023456029");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "query Q { misCuotas { id } }",
            "query Q { ...PatientQuotas } fragment PatientQuotas on Query { quotas: misCuotas { id } }"
    })
    void replaysSelectedMutationWhenAnotherOperationReadsPatientData(String patientQuery) throws Exception {
        var json = JsonMapper.builder().build();
        String key = "it-" + UUID.randomUUID();
        String ci = "P" + UUID.randomUUID().toString().substring(0, 8);
        String document = patientQuery + "\n" + """
                mutation M { crearPaciente(input: {ciNit: "%s", nombres: "Synthetic", apellidos: "Replay",
                  telefonoWhatsapp: "70000000"}) { id } }
                """.formatted(ci);
        String body = json.writeValueAsString(Map.of("query", document, "operationName", "M"));
        String lookup = json.writeValueAsString(Map.of("query", """
                { listarPacientes(busqueda: "%s") { id } }
                """.formatted(ci)));
        assertThat(execute(null, lookup)).isEqualTo("{\"data\":{\"listarPacientes\":[]}}");

        var first = performGraphQl(key, body).getResponse();
        var second = performGraphQl(key, body).getResponse();
        String id = json.readTree(first.getContentAsString()).at("/data/crearPaciente/id").asText();

        assertThat(id).isNotBlank();
        assertThat(execute(null, lookup)).isEqualTo("{\"data\":{\"listarPacientes\":[{\"id\":\"" + id + "\"}]}}");
        assertThat(first.getStatus()).isEqualTo(200);
        assertThat(second.getStatus()).isEqualTo(200);
        assertThat(first.getContentAsString()).isEqualTo("{\"data\":{\"crearPaciente\":{\"id\":\"" + id + "\"}}}");
        assertThat(second.getContentAsString()).isEqualTo(first.getContentAsString());
        assertThat(first.getHeader(IdempotencyFilter.REPLAYED_HEADER)).isNull();
        assertThat(second.getHeader(IdempotencyFilter.REPLAYED_HEADER)).isEqualTo("true");
        assertThat(first.getHeader(IdempotencyFilter.NO_REPLAY_HEADER)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "query Q {",
            "query Q { __typename } query R { __typename }",
            "fragment Alone on Query { __typename }",
            "query Q { ...A } fragment A on Query { ...B } fragment B on Query { ...A }"
    })
    void leavesInvalidDocumentsToGraphQlAndDoesNotRetainTheirKey(String query) throws Exception {
        var json = JsonMapper.builder().build();
        String key = "it-" + UUID.randomUUID();
        var invalid = performGraphQl(key, json.writeValueAsString(Map.of("query", query))).getResponse();
        assertThat(invalid.getStatus()).isEqualTo(200);
        assertThat(json.readTree(invalid.getContentAsString()).path("errors").size()).isPositive();
        assertThat(invalid.getHeader(IdempotencyFilter.NO_REPLAY_HEADER)).isNull();
        assertThat(invalid.getHeader(IdempotencyFilter.REPLAYED_HEADER)).isNull();

        var corrected = performGraphQl(key, "{\"query\":\"{ __typename }\"}").getResponse();
        assertThat(corrected.getStatus()).isEqualTo(200);
        assertThat(corrected.getContentAsString()).isEqualTo("{\"data\":{\"__typename\":\"Query\"}}");
        assertThat(corrected.getHeader(IdempotencyFilter.REPLAYED_HEADER)).isNull();
    }

    private String execute(String key, String body) throws Exception {
        return performGraphQl(key, body).getResponse().getContentAsString();
    }

    private MvcResult performGraphQl(String key, String body) throws Exception {
        var request = post("/graphql").contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON).content(body);
        if (key != null) {
            request.header(IdempotencyFilter.HEADER, key);
        }
        MvcResult result = mvc.perform(request).andReturn();
        if (result.getRequest().isAsyncStarted()) {
            result = mvc.perform(asyncDispatch(result)).andReturn();
        }
        return result;
    }
}
