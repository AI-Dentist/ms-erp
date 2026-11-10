package com.dentalplatform.erp.financebilling.application.patientview;

import com.dentalplatform.erp.financebilling.domain.model.CuotaPago;
import com.dentalplatform.erp.financebilling.domain.model.Recibo;
import java.util.List;
import java.util.UUID;

/** Read-only finance data for one patient; callers must supply a verified patient scope. */
public interface PatientFinancePort {
    List<CuotaPago> installments(UUID patientId);
    List<Recibo> receipts(UUID patientId);
}
