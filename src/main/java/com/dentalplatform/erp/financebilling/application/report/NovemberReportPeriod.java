package com.dentalplatform.erp.financebilling.application.report;

import com.dentalplatform.erp.financebilling.domain.report.SqlReadOnlyGuardrail;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

/** Checks the date window of an already validated income query without modifying any filters. */
final class NovemberReportPeriod {
    private static final Pattern INCOME_WHERE = Pattern.compile(
            "\\ASELECT [^']+? FROM report_income WHERE ", Pattern.CASE_INSENSITIVE);
    // Consume each conjunct in order, including whole quoted literals. Clause keywords inside them are data.
    private static final Pattern CONDITION = Pattern.compile(
            "([a-z_]+) (<=|>=|<>|=|<|>) ('[^']*'|[^ ']+)(?: (AND) | (?=GROUP BY |ORDER BY |LIMIT ))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ISO_DAY = Pattern.compile("'(?!0000)[0-9]{4}-[0-9]{2}-[0-9]{2}'");

    private NovemberReportPeriod() { }

    /** Expects the closed AND-only grammar and final LIMIT supplied by {@link SqlReadOnlyGuardrail}. */
    static boolean matches(String sql, LocalDate firstDay, LocalDate lastDay) {
        var where = INCOME_WHERE.matcher(sql);
        if (!where.lookingAt()) { return false; }
        var condition = CONDITION.matcher(sql);
        LocalDate lower = null;
        LocalDate upper = null;
        int next = where.end();
        do {
            condition.region(next, sql.length());
            if (!condition.lookingAt()) { return false; }
            next = condition.end();
            if (!condition.group(1).equalsIgnoreCase("day")) { continue; }
            String literal = condition.group(3);
            if (!ISO_DAY.matcher(literal).matches()) { return false; }
            LocalDate date;
            try {
                date = LocalDate.parse(literal.substring(1, literal.length() - 1));
            } catch (DateTimeParseException e) {
                return false;
            }
            // report_income.day is a PostgreSQL DATE, so strict bounds shift by exactly one day.
            String operator = condition.group(2);
            switch (operator) {
                case ">=", ">" -> {
                    LocalDate bound = operator.equals(">") ? date.plusDays(1) : date;
                    if (lower == null || bound.isAfter(lower)) { lower = bound; }
                }
                case "<=", "<" -> {
                    LocalDate bound = operator.equals("<") ? date.minusDays(1) : date;
                    if (upper == null || bound.isBefore(upper)) { upper = bound; }
                }
                case "<>" -> {
                    // This exclusion is redundant only if it cannot remove a requested day.
                    if (!date.isBefore(firstDay) && !date.isAfter(lastDay)) { return false; }
                }
                default -> { return false; }
            }
        } while (condition.group(4) != null);
        return firstDay.equals(lower) && lastDay.equals(upper);
    }
}
