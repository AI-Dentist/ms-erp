package com.dentalplatform.erp.financebilling.infrastructure.persistence;

import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.IncomePeriods;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.IncomeReadPort;
import com.dentalplatform.erp.financebilling.application.supervisor.SupervisorEvidence.IncomeTotals;
import com.dentalplatform.erp.shared.domain.vo.Money;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Optional;

/**
 * The ERP's primary cash ledger is authoritative for posted income, including days with no entries.
 * This assumes the ledger retains both requested windows in full; there is no ingestion watermark
 * or archive/restore coverage metadata here. An undated income entry cannot be assigned to a window
 * and makes the comparison unavailable. One SQL statement verifies this and reads both totals from
 * the same PostgreSQL snapshot, without returning individual movements.
 */
@Component
public class SupervisorFinanceEvidenceIncomeJdbcAdapter implements IncomeReadPort {
    private static final ZoneId BOLIVIA = ZoneId.of("America/La_Paz");
    private final JdbcTemplate jdbc;

    public SupervisorFinanceEvidenceIncomeJdbcAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<IncomeTotals> readIncome(IncomePeriods periods) {
        var split = midnight(periods.currentStart());
        try {
            return jdbc.queryForObject("""
                    SELECT coalesce(sum(monto_bs) FILTER (WHERE fecha_movimiento >= ?), 0) AS current_amount,
                           coalesce(sum(monto_bs) FILTER (WHERE fecha_movimiento < ?), 0) AS baseline_amount,
                           NOT EXISTS (
                               SELECT 1 FROM movimientos_caja
                               WHERE tipo_movimiento = 'INGRESO' AND fecha_movimiento IS NULL
                           ) AS complete
                    FROM movimientos_caja
                    WHERE tipo_movimiento = 'INGRESO' AND fecha_movimiento >= ? AND fecha_movimiento < ?
                    """, (rs, row) -> rs.getBoolean("complete")
                    ? Optional.of(new IncomeTotals(Money.of(rs.getBigDecimal("current_amount")),
                            Money.of(rs.getBigDecimal("baseline_amount"))))
                    : Optional.empty(), split, split, midnight(periods.baselineStart()), midnight(periods.endExclusive()));
        } catch (DataAccessException unavailable) {
            return Optional.empty();
        }
    }

    private static OffsetDateTime midnight(LocalDate date) {
        return date.atStartOfDay(BOLIVIA).toOffsetDateTime();
    }
}
