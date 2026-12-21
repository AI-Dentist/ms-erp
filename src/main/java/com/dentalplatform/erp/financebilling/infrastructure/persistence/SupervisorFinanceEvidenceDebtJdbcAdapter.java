package com.dentalplatform.erp.financebilling.infrastructure.persistence;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.DebtReadPort;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.DebtSnapshot;
import com.dentalplatform.erp.shared.domain.vo.Money;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Optional;

/** Same overdue predicate as {@link MonitoreoNegocioJdbcAdapter}, with no patient projection. */
@Component
public class SupervisorFinanceEvidenceDebtJdbcAdapter implements DebtReadPort {
    private final JdbcTemplate jdbc;

    public SupervisorFinanceEvidenceDebtJdbcAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<DebtSnapshot> readOverdue(LocalDate cutoff) {
        try {
            return Optional.of(jdbc.queryForObject("""
                    SELECT count(*) AS overdue_count, coalesce(sum(c.monto_cuota_bs), 0) AS overdue_amount
                    FROM cuotas_pago c JOIN ordenes_cobro o ON o.id = c.orden_cobro_id
                    WHERE c.estado = 'PENDIENTE' AND c.fecha_vencimiento < ?
                      AND o.estado IN ('PENDIENTE', 'PARCIAL')
                    """, (rs, row) -> new DebtSnapshot(rs.getLong("overdue_count"),
                    Money.of(rs.getBigDecimal("overdue_amount"))), cutoff));
        } catch (DataAccessException unavailable) {
            return Optional.empty();
        }
    }
}
