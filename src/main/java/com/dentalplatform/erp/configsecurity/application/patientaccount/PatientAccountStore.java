package com.dentalplatform.erp.configsecurity.application.patientaccount;

import java.util.UUID;

public interface PatientAccountStore {
    boolean lockPatient(UUID patientId);
    boolean linked(UUID patientId);
    void link(UUID userId, UUID patientId);
}
