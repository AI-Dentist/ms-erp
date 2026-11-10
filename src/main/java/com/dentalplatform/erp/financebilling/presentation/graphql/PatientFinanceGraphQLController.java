package com.dentalplatform.erp.financebilling.presentation.graphql;

import com.dentalplatform.erp.financebilling.application.patientview.PatientFinancePort;
import com.dentalplatform.erp.financebilling.domain.model.CuotaPago;
import com.dentalplatform.erp.financebilling.domain.model.Recibo;
import com.dentalplatform.erp.shared.infrastructure.security.PatientClaimResolver;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import java.util.List;

@Controller
public class PatientFinanceGraphQLController {
    private final PatientClaimResolver claims;
    private final PatientFinancePort finance;

    public PatientFinanceGraphQLController(PatientClaimResolver claims, PatientFinancePort finance) {
        this.claims = claims;
        this.finance = finance;
    }

    @QueryMapping
    @PreAuthorize("hasRole('PACIENTE')")
    public List<CuotaPago> misCuotas() {
        return finance.installments(claims.patientId());
    }

    @QueryMapping
    @PreAuthorize("hasRole('PACIENTE')")
    public List<Recibo> misPagos() {
        return finance.receipts(claims.patientId());
    }
}
