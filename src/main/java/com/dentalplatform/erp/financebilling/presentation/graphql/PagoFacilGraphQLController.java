package com.dentalplatform.erp.financebilling.presentation.graphql;

import com.dentalplatform.erp.financebilling.application.port.PagoFacilGatewayPort;
import com.dentalplatform.erp.financebilling.application.usecase.*;
import com.dentalplatform.erp.financebilling.domain.model.*;
import com.dentalplatform.erp.financebilling.domain.repository.TransaccionQrRepository;
import com.dentalplatform.erp.shared.domain.exception.*;
import com.dentalplatform.erp.shared.infrastructure.security.PatientClaimResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.graphql.data.method.annotation.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Controller;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;

@Controller
public class PagoFacilGraphQLController {
    private final GenerarQrPagoFacilUseCase generate;
    private final ConfirmarPagoQrWebhookUseCase confirm;
    private final VerificarPagoQrPagoFacilUseCase verify;
    private final TransaccionQrRepository transactions;
    private final PagoFacilGatewayPort gateway;
    private final Environment environment;
    private final boolean simulation;
    private final Clock clock;
    private final PatientClaimResolver patientClaims;

    public PagoFacilGraphQLController(GenerarQrPagoFacilUseCase generate, ConfirmarPagoQrWebhookUseCase confirm,
                                      TransaccionQrRepository transactions, PagoFacilGatewayPort gateway,
                                      Environment environment, Clock clock,
                                      boolean simulation) {
        this(generate, confirm, null, transactions, gateway, environment, clock, simulation, null);
    }

    public PagoFacilGraphQLController(GenerarQrPagoFacilUseCase generate, ConfirmarPagoQrWebhookUseCase confirm,
                                      VerificarPagoQrPagoFacilUseCase verify,
                                      TransaccionQrRepository transactions, PagoFacilGatewayPort gateway,
                                      Environment environment, Clock clock,
                                      boolean simulation) {
        this(generate, confirm, verify, transactions, gateway, environment, clock, simulation, null);
    }

    @Autowired
    public PagoFacilGraphQLController(GenerarQrPagoFacilUseCase generate, ConfirmarPagoQrWebhookUseCase confirm,
                                      VerificarPagoQrPagoFacilUseCase verify,
                                      TransaccionQrRepository transactions, PagoFacilGatewayPort gateway,
                                      Environment environment, Clock clock,
                                      @Value("${erp.pagofacil.dev-simulation-enabled:false}") boolean simulation,
                                      PatientClaimResolver patientClaims) {
        this.generate = generate;
        this.confirm = confirm;
        this.verify = verify;
        this.transactions = transactions;
        this.gateway = gateway;
        this.environment = environment;
        this.clock = clock;
        this.simulation = simulation;
        this.patientClaims = patientClaims;
    }

    private boolean isStaffBillingActor() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) return false;
        return auth.getAuthorities().stream().anyMatch(a ->
                "ROLE_ADMIN".equals(a.getAuthority()) || "ROLE_CAJERO".equals(a.getAuthority()));
    }

    private UUID resolveScopedPatientId() {
        if (patientClaims == null) {
            throw new AccessDeniedException("No se pudo validar el alcance del paciente");
        }
        return patientClaims.patientId();
    }

    @MutationMapping
    @PreAuthorize("hasAnyRole('ADMIN','CAJERO','PACIENTE')")
    public TransaccionQr generarQrPagoFacil(@Argument UUID cuotaId, @Argument String ciNitCliente,
                                            @Argument String razonSocialCliente) {
        if (isStaffBillingActor()) {
            return generate.ejecutar(cuotaId, ciNitCliente, razonSocialCliente);
        }
        return generate.ejecutarParaPaciente(cuotaId, ciNitCliente, razonSocialCliente, resolveScopedPatientId());
    }

    @MutationMapping
    @PreAuthorize("hasAnyRole('ADMIN','CAJERO','PACIENTE')")
    public Recibo verificarPagoQrPagoFacil(@Argument String pagofacilTransactionId) {
        if (verify == null) { throw new UnsupportedPagoFacilIntegrationException(); }
        if (isStaffBillingActor()) {
            return verify.ejecutar(pagofacilTransactionId);
        }
        return verify.ejecutarParaPaciente(pagofacilTransactionId, resolveScopedPatientId());
    }

    @MutationMapping
    @PreAuthorize("hasAnyRole('ADMIN','CAJERO')")
    public Recibo simularConfirmacionQrDev(@Argument String pagofacilTransactionId) {
        gateway.exigirMock();
        // Explicit property AND a development profile (dev or local), never together with a production profile.
        if (!simulation || !environment.acceptsProfiles(Profiles.of("(dev | local) & !prod & !production"))) {
            throw new BusinessRuleException("La simulación QR solo está habilitada en el perfil dev o local");
        }
        var transaction = transactions.buscar(pagofacilTransactionId)
                .orElseThrow(() -> new ResourceNotFoundException("La transacción QR no existe"));
        return confirm.ejecutar(pagofacilTransactionId, transaction.monto().amount(), OffsetDateTime.now(clock));
    }
}