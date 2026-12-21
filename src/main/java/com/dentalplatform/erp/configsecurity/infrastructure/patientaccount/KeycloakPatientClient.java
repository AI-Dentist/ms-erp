package com.dentalplatform.erp.configsecurity.infrastructure.patientaccount;

import com.dentalplatform.erp.configsecurity.application.patientaccount.PatientAccountException;
import com.dentalplatform.erp.configsecurity.application.patientaccount.PatientIdentityPort;
import com.dentalplatform.erp.mastercatalog.domain.model.Paciente;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
public class KeycloakPatientClient implements PatientIdentityPort {
    private final String base;
    private final String realm;
    private final String clientId;
    private final String clientSecret;
    private final JsonMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public KeycloakPatientClient(@Value("${KEYCLOAK_ADMIN_BASE_URL:}") String base,
            @Value("${KEYCLOAK_ADMIN_REALM:dental-erp}") String realm,
            @Value("${KEYCLOAK_ADMIN_CLIENT_ID:}") String clientId,
            @Value("${KEYCLOAK_ADMIN_CLIENT_SECRET:}") String clientSecret, JsonMapper json) {
        this.base = base.replaceAll("/+$", "");
        this.realm = realm;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.json = json;
    }

    private String realmPath() { return "/admin/realms/" + encode(realm); }
    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }

    private HttpResponse<String> send(String method, String path, String token, String contentType, String body) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10));
            if (token != null) request.header("Authorization", "Bearer " + token);
            if (contentType != null) request.header("Content-Type", contentType);
            return http.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw PatientAccountException.unavailable();
        } catch (Exception e) {
            throw PatientAccountException.unavailable();
        }
    }

    private static void requireStatus(HttpResponse<?> response, int status) {
        if (response.statusCode() != status) throw PatientAccountException.unavailable();
    }

    public String token() {
        if (base.isBlank() || realm.isBlank() || clientId.isBlank() || clientSecret.isBlank())
            throw PatientAccountException.unavailable();
        String form = "grant_type=client_credentials&client_id=" + encode(clientId) + "&client_secret=" + encode(clientSecret);
        var response = send("POST", "/realms/" + encode(realm) + "/protocol/openid-connect/token", null,
                "application/x-www-form-urlencoded", form);
        requireStatus(response, 200);
        try {
            String token = json.readTree(response.body()).path("access_token").asString();
            if (token == null || token.isBlank()) throw PatientAccountException.unavailable();
            return token;
        } catch (Exception e) { throw PatientAccountException.unavailable(); }
    }

    public String create(String token, Paciente patient, String password) {
        Map<String, Object> user = new HashMap<>();
        user.put("username", patient.getCiNit());
        user.put("firstName", patient.getNombres());
        user.put("lastName", patient.getApellidos());
        if (patient.getEmail() != null && !patient.getEmail().isBlank()) user.put("email", patient.getEmail());
        user.put("enabled", true);
        user.put("attributes", Map.of("paciente_id", List.of(patient.getId().toString())));
        user.put("requiredActions", List.of("UPDATE_PASSWORD"));
        user.put("credentials", List.of(Map.of("type", "password", "value", password, "temporary", true)));
        var response = send("POST", realmPath() + "/users", token, "application/json", json.writeValueAsString(user));
        if (response.statusCode() == 409) throw PatientAccountException.conflict();
        requireStatus(response, 201);
        try {
            URI location = URI.create(response.headers().firstValue("Location").orElseThrow());
            URI root = URI.create(base);
            String prefix = root.getPath() + realmPath() + "/users/";
            if (!location.isAbsolute() || !root.getScheme().equalsIgnoreCase(location.getScheme())
                    || !root.getAuthority().equalsIgnoreCase(location.getAuthority())
                    || location.getQuery() != null || location.getFragment() != null
                    || !location.getRawPath().startsWith(prefix)) throw PatientAccountException.unavailable();
            String id = location.getRawPath().substring(prefix.length());
            if (!UUID.fromString(id).toString().equals(id)) throw PatientAccountException.unavailable();
            return id;
        } catch (Exception e) { throw PatientAccountException.unavailable(); }
    }

    public void assignRole(String token, String id) {
        var role = send("GET", realmPath() + "/roles/PACIENTE", token, null, null);
        requireStatus(role, 200);
        try {
            JsonNode node = json.readTree(role.body());
            if (!"PACIENTE".equals(node.path("name").asString()) || node.path("id").asString().isBlank())
                throw PatientAccountException.unavailable();
            var response = send("POST", realmPath() + "/users/" + id + "/role-mappings/realm", token,
                    "application/json", json.writeValueAsString(List.of(node)));
            requireStatus(response, 204);
        } catch (Exception e) { throw PatientAccountException.unavailable(); }
    }

    public void delete(String token, String id) {
        var response = send("DELETE", realmPath() + "/users/" + id, token, null, null);
        if (response.statusCode() != 204 && response.statusCode() != 404) throw PatientAccountException.unavailable();
    }
}
