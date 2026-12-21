package com.dentalplatform.erp.configsecurity.infrastructure.patientaccount;

import com.dentalplatform.erp.shared.infrastructure.idempotency.IdempotencyFilter;
import graphql.language.Document;
import graphql.language.Field;
import graphql.language.FragmentDefinition;
import graphql.language.FragmentSpread;
import graphql.language.InlineFragment;
import graphql.language.OperationDefinition;
import graphql.language.SelectionSet;
import graphql.parser.InvalidSyntaxException;
import graphql.parser.Parser;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;

/** One-time credentials and claim-scoped patient data must not enter HTTP replay storage. */
@Component
public class PatientCredentialResponseInterceptor implements WebGraphQlInterceptor {
    private static final String PROVISIONING_FIELD = "crearCuentaPaciente";
    private static final Set<String> READ_FIELDS = Set.of("miPerfilPaciente", "misCuotas", "misPagos");

    private enum Kind { NONE, READ, PROVISIONING }

    @Override
    public Mono<WebGraphQlResponse> intercept(WebGraphQlRequest request, Chain chain) {
        Kind kind = classify(request);
        if (kind == Kind.NONE) return chain.next(request);
        return chain.next(request).map(response -> {
            response.getResponseHeaders().setCacheControl("no-store");
            // Provisioning keeps its key with a fixed 409 record; patient reads are released, never stored.
            response.getResponseHeaders().set(kind == Kind.PROVISIONING
                    ? IdempotencyFilter.COMPLETE_CONFLICT_HEADER : IdempotencyFilter.NO_REPLAY_HEADER, "true");
            return response;
        });
    }

    private static Kind classify(WebGraphQlRequest request) {
        Document document;
        try {
            document = new Parser().parseDocument(request.getDocument());
        } catch (InvalidSyntaxException invalid) {
            return Kind.NONE; // The GraphQL handler owns parse errors.
        }

        String operationName = request.getOperationName();
        OperationDefinition selected;
        if (operationName == null) {
            var operations = document.getDefinitionsOfType(OperationDefinition.class);
            selected = operations.size() == 1 ? operations.getFirst() : null;
        } else if (operationName.isEmpty()) {
            // GraphQL Java 25 treats an explicitly empty name as selecting the first operation.
            selected = document.getFirstDefinitionOfType(OperationDefinition.class).orElse(null);
        } else {
            selected = document.getOperationDefinition(operationName).orElse(null);
        }
        if (selected == null) return Kind.NONE;

        var fragments = new HashMap<String, FragmentDefinition>();
        for (var fragment : document.getDefinitionsOfType(FragmentDefinition.class)) {
            fragments.put(fragment.getName(), fragment);
        }
        Kind found = Kind.NONE;
        var pending = new ArrayDeque<SelectionSet>();
        var visitedFragments = new HashSet<String>();
        pending.add(selected.getSelectionSet());
        while (!pending.isEmpty()) {
            for (var selection : pending.remove().getSelections()) {
                SelectionSet children = null;
                if (selection instanceof Field field) {
                    // Field name, not the response alias.
                    if (PROVISIONING_FIELD.equals(field.getName())) return Kind.PROVISIONING;
                    if (READ_FIELDS.contains(field.getName())) found = Kind.READ;
                    children = field.getSelectionSet();
                } else if (selection instanceof InlineFragment inline) {
                    children = inline.getSelectionSet();
                } else if (selection instanceof FragmentSpread spread && visitedFragments.add(spread.getName())) {
                    var fragment = fragments.get(spread.getName());
                    if (fragment != null) children = fragment.getSelectionSet();
                }
                if (children != null) pending.add(children);
            }
        }
        return found;
    }
}
