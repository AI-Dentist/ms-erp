package com.dentalplatform.erp.financebilling.infrastructure.patientview;

import com.dentalplatform.erp.financebilling.application.patientview.PatientFinancePort;
import com.dentalplatform.erp.financebilling.domain.model.CuotaPago;
import com.dentalplatform.erp.financebilling.domain.model.Recibo;
import com.dentalplatform.erp.financebilling.domain.repository.OrdenCobroRepository;
import com.dentalplatform.erp.financebilling.domain.repository.ReciboRepository;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Component
@Transactional(readOnly = true)
public class PatientFinancePersistenceAdapter implements PatientFinancePort {
    private final EntityManager entityManager;
    private final OrdenCobroRepository orders;
    private final ReciboRepository receipts;

    public PatientFinancePersistenceAdapter(EntityManager entityManager, OrdenCobroRepository orders,
                                            ReciboRepository receipts) {
        this.entityManager = entityManager;
        this.orders = orders;
        this.receipts = receipts;
    }

    @Override
    public List<CuotaPago> installments(UUID patientId) {
        // The existing aggregate mapper keeps all installment states and Money invariants intact.
        return orders.listar(null, patientId).stream().flatMap(order -> order.getCuotas().stream()).toList();
    }

    @Override
    public List<Recibo> receipts(UUID patientId) {
        // Scope in the database before mapping through the existing receipt repository.
        @SuppressWarnings("unchecked")
        List<UUID> movements = entityManager.createNativeQuery("""
                SELECT m.id FROM recibos r
                JOIN movimientos_caja m ON m.id = r.movimiento_caja_id
                JOIN cuotas_pago c ON c.id = m.cuota_id
                JOIN ordenes_cobro o ON o.id = c.orden_cobro_id
                JOIN pacientes p ON p.id = o.paciente_id
                WHERE p.id = :patientId
                ORDER BY r.fecha_emision, r.id
                """).setParameter("patientId", patientId).getResultList();
        return movements.stream().map(receipts::buscarPorMovimiento).flatMap(java.util.Optional::stream).toList();
    }
}
