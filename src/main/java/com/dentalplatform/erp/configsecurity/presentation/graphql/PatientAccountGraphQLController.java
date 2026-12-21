package com.dentalplatform.erp.configsecurity.presentation.graphql;

import com.dentalplatform.erp.configsecurity.application.patientaccount.CreatePatientAccountUseCase;
import com.dentalplatform.erp.configsecurity.application.patientaccount.PatientAccountException;
import graphql.ErrorClassification;
import graphql.GraphQLError;
import graphql.GraphqlErrorBuilder;
import graphql.schema.DataFetchingEnvironment;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.execution.DataFetcherExceptionResolver;
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import java.util.UUID;

@Controller
public class PatientAccountGraphQLController {
    private final CreatePatientAccountUseCase create;
    public PatientAccountGraphQLController(CreatePatientAccountUseCase create) { this.create = create; }

    @MutationMapping
    @PreAuthorize("hasAnyRole('ADMIN','RECEPCIONISTA')")
    public CreatePatientAccountUseCase.Result crearCuentaPaciente(@Argument UUID pacienteId) {
        return create.execute(pacienteId);
    }
}

@Configuration
class PatientAccountGraphQLErrorConfiguration {
    enum Classification implements ErrorClassification { CONFLICT, SERVICE_UNAVAILABLE }

    @Bean
    @Order(-10)
    DataFetcherExceptionResolver patientAccountExceptionResolver() {
        return new DataFetcherExceptionResolverAdapter() {
            @Override protected GraphQLError resolveToSingleError(Throwable exception, DataFetchingEnvironment env) {
                if (!(exception instanceof PatientAccountException error)) return null;
                return GraphqlErrorBuilder.newError(env).errorType(Classification.valueOf(error.classification()))
                        .message(error.getMessage()).build();
            }
        };
    }
}
