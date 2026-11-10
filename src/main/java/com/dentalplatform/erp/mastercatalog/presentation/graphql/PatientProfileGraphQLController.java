package com.dentalplatform.erp.mastercatalog.presentation.graphql;

import com.dentalplatform.erp.mastercatalog.domain.model.Paciente;
import com.dentalplatform.erp.mastercatalog.domain.repository.PacienteRepository;
import com.dentalplatform.erp.shared.domain.exception.ResourceNotFoundException;
import com.dentalplatform.erp.shared.infrastructure.security.PatientClaimResolver;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

@Controller
public class PatientProfileGraphQLController {
    private final PatientClaimResolver claims;
    private final PacienteRepository patients;

    public PatientProfileGraphQLController(PatientClaimResolver claims, PacienteRepository patients) {
        this.claims = claims;
        this.patients = patients;
    }

    @QueryMapping
    @PreAuthorize("hasRole('PACIENTE')")
    public Paciente miPerfilPaciente() {
        var patientId = claims.patientId();
        return patients.buscarPorId(patientId)
                .orElseThrow(() -> new ResourceNotFoundException("Paciente", patientId));
    }
}
