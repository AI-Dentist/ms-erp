package com.dentalplatform.erp.configsecurity.infrastructure.patientaccount;

import com.dentalplatform.erp.configsecurity.application.patientaccount.PatientAccountStore;
import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
class JdbcPatientAccountStore implements PatientAccountStore {
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;

    JdbcPatientAccountStore(JdbcTemplate jdbc, EntityManager entityManager) {
        this.jdbc = jdbc;
        this.entityManager = entityManager;
    }

    public boolean lockPatient(UUID patientId) {
        return !jdbc.query("SELECT id FROM pacientes WHERE id = ? FOR UPDATE", (rs, row) -> rs.getObject(1), patientId).isEmpty();
    }

    public boolean linked(UUID patientId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM usuarios WHERE paciente_id = ?)", Boolean.class, patientId));
    }

    public void link(UUID userId, UUID patientId) {
        entityManager.flush();
        if (jdbc.update("UPDATE usuarios SET paciente_id = ? WHERE id = ? AND paciente_id IS NULL", patientId, userId) != 1)
            throw new IllegalStateException("Could not link patient account");
    }
}
