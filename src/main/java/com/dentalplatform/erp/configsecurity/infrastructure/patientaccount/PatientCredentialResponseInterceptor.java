package com.dentalplatform.erp.configsecurity.infrastructure.patientaccount;

import com.dentalplatform.erp.shared.infrastructure.idempotency.IdempotencyFilter;
import graphql.language.Field;
import graphql.language.Node;
import graphql.parser.Parser;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.Set;

/** One-time credentials and claim-scoped patient data must not enter HTTP replay storage. */
@Component
public class PatientCredentialResponseInterceptor implements WebGraphQlInterceptor {
    private static final Set<String> SENSITIVE_FIELDS = Set.of(
            "crearCuentaPaciente", "miPerfilPaciente", "misCuotas", "misPagos");

    @Override
    public Mono<WebGraphQlResponse> intercept(WebGraphQlRequest request, Chain chain) {
        boolean sensitive;
        try {
            sensitive = sensitive(new Parser().parseDocument(request.getDocument()));
        } catch (graphql.parser.InvalidSyntaxException malformed) {
            // Invalid documents cannot execute or produce credentials.
            sensitive = false;
        }
        if (!sensitive) return chain.next(request);
        return chain.next(request).map(response -> {
            response.getResponseHeaders().setCacheControl("no-store");
            response.getResponseHeaders().set(IdempotencyFilter.NO_REPLAY_HEADER, "true");
            return response;
        });
    }

    private static boolean sensitive(Node<?> node) {
        if (node instanceof Field field && SENSITIVE_FIELDS.contains(field.getName())) return true;
        // Inspect field names, not response aliases; document children include named fragments.
        return node.getChildren().stream().anyMatch(PatientCredentialResponseInterceptor::sensitive);
    }
}
