package com.dentalplatform.erp.configsecurity.application.patientaccount;

import com.dentalplatform.erp.configsecurity.application.port.ProvisioningSubjectLockPort;
import com.dentalplatform.erp.configsecurity.application.usecase.RegistrarAuditoriaUseCase;
import com.dentalplatform.erp.configsecurity.application.usecase.VincularIdentidadUsuarioUseCase;
import com.dentalplatform.erp.configsecurity.domain.model.Usuario;
import com.dentalplatform.erp.configsecurity.domain.repository.RolRepository;
import com.dentalplatform.erp.configsecurity.domain.repository.UsuarioRepository;
import com.dentalplatform.erp.mastercatalog.domain.repository.PacienteRepository;
import com.dentalplatform.erp.shared.domain.exception.BusinessRuleException;
import com.dentalplatform.erp.shared.domain.exception.ResourceNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

@Service
public class CreatePatientAccountUseCase {
    private static final Logger log = LoggerFactory.getLogger(CreatePatientAccountUseCase.class);
    private final PacienteRepository patients;
    private final UsuarioRepository users;
    private final RolRepository roles;
    private final PatientAccountStore accounts;
    private final PatientIdentityPort identity;
    private final ProvisioningSubjectLockPort locks;
    private final RegistrarAuditoriaUseCase audit;
    private final VincularIdentidadUsuarioUseCase linkIdentity;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public CreatePatientAccountUseCase(PacienteRepository patients, UsuarioRepository users, RolRepository roles,
            PatientAccountStore accounts, PatientIdentityPort identity, ProvisioningSubjectLockPort locks,
            RegistrarAuditoriaUseCase audit, VincularIdentidadUsuarioUseCase linkIdentity, Clock clock) {
        this.patients = patients; this.users = users; this.roles = roles; this.accounts = accounts;
        this.identity = identity; this.locks = locks; this.audit = audit; this.linkIdentity = linkIdentity; this.clock = clock;
    }

    // Deliberately not a record: the credential must not appear in generated toString().
    public static final class Result {
        private final UUID pacienteId;
        private final String username;
        private final String passwordTemporal;
        Result(UUID pacienteId, String username, String passwordTemporal) {
            this.pacienteId = pacienteId; this.username = username; this.passwordTemporal = passwordTemporal;
        }
        public UUID getPacienteId() { return pacienteId; }
        public String getUsername() { return username; }
        public String getPasswordTemporal() { return passwordTemporal; }
    }

    @Transactional
    public Result execute(UUID patientId) {
        if (!accounts.lockPatient(patientId)) throw new ResourceNotFoundException("Paciente no encontrado");
        var patient = patients.buscarPorId(patientId).orElseThrow(() -> new ResourceNotFoundException("Paciente no encontrado"));
        String username = patient.getCiNit();
        if (username == null || username.isBlank()) throw new BusinessRuleException("El paciente no tiene CI");
        locks.bloquear("patient-username:" + username);
        if (accounts.linked(patientId) || users.existeUsername(username)) throw PatientAccountException.conflict();
        var role = roles.buscarPorCodigo("PACIENTE").orElseThrow(PatientAccountException::unavailable);
        String email = patient.getEmail();
        if (email == null || email.isBlank()) email = "patient-" + patientId + "@accounts.invalid";
        if (users.existeEmail(email)) throw PatientAccountException.conflict();
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        String password = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String token = identity.token();
        String subject = identity.create(token, patient, password);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) {
                    try { identity.delete(token, subject); }
                    catch (RuntimeException failure) { log.error("Patient identity compensation failed for user {}", subject); }
                }
            }
        });
        identity.assignRole(token, subject);
        // Patient identities authenticate only at Keycloak: never hash or persist the one-time password.
        Usuario user = new Usuario(UUID.randomUUID(), null, role, username, null, email,
                patient.nombreCompleto(), true, OffsetDateTime.now(clock));
        Usuario saved = users.guardar(user);
        audit.registrar("USUARIO_CREADO", "usuarios", saved.getId(), Map.of("username", username, "rol", "PACIENTE"));
        // Reuse the established conditional subject linkage and its audit invariant.
        // The link is persisted separately because ordinary aggregate merges cannot overwrite it.
        accounts.link(saved.getId(), patientId);
        linkIdentity.ejecutar(saved.getId(), subject);
        return new Result(patientId, username, password);
    }
}
