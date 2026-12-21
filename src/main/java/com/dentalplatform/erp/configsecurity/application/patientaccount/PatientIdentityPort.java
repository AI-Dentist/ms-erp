package com.dentalplatform.erp.configsecurity.application.patientaccount;

import com.dentalplatform.erp.mastercatalog.domain.model.Paciente;

public interface PatientIdentityPort {
    String token();
    String create(String token, Paciente patient, String password);
    void assignRole(String token, String id);
    void delete(String token, String id);
}
