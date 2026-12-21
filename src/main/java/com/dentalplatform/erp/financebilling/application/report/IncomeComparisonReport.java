package com.dentalplatform.erp.financebilling.application.report;

import com.dentalplatform.erp.financebilling.domain.report.ReportResult;
import com.dentalplatform.erp.shared.domain.exception.BusinessRuleException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.time.Month;
import java.time.YearMonth;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Bounded Spanish comparison grammar and deterministic analysis of the two approved reporting reads. */
public final class IncomeComparisonReport {
    private static final Locale SPANISH = Locale.forLanguageTag("es");
    private static final String MONTH = Arrays.stream(Month.values()).map(IncomeComparisonReport::name)
            .collect(Collectors.joining("|", "(", ")"));
    private static final String YEAR = "(?: de ([0-9]+))?";
    private static final Pattern COMPARISON = Pattern.compile(
            "¿?(?:compara(?:r|me)?|analiza) (?:los )?ingresos (?:del mes de |de )" + MONTH + YEAR
                    + "(?: (?:con|contra) |, comparalos (?:con|contra) )" + MONTH + YEAR + "\\b(.*)");
    private static final Pattern TAIL = Pattern.compile(
            "(?:,? (?:identifica las posibles causas de la variacion y |y )?genera(?:me)? un reporte)?[.!?]?");
    private static final String INVALID = "Indique dos meses distintos del mismo año, sin filtros adicionales, para comparar ingresos";
    private static final BigDecimal ZERO_BS = BigDecimal.ZERO.setScale(2);
    private static final Totals EMPTY = new Totals(ZERO_BS, ZERO_BS);
    private static final String NOT_CALCULABLE = "No calculable (base 0)";
    static final Set<Integer> MONEY_COLUMNS = Set.of(1, 2, 3);
    private static final int ROW_LIMIT = 500;

    private final YearMonth reference;
    private final YearMonth target;

    private IncomeComparisonReport(YearMonth reference, YearMonth target) {
        this.reference = reference;
        this.target = target;
    }

    /** A matching lead clause can still be rejected by the parser for contradictory dates or extra constraints. */
    public static boolean isCandidate(String instruction) { return matcher(instruction).matches(); }

    static Optional<IncomeComparisonReport> parse(String instruction, int clockYear) {
        var match = matcher(instruction);
        if (!match.matches()) { return Optional.empty(); }
        Month target = month(match.group(1));
        Month reference = month(match.group(3));
        String targetYear = match.group(2);
        String referenceYear = match.group(4);
        String year = targetYear != null ? targetYear : referenceYear;
        if (!TAIL.matcher(match.group(5)).matches() || target == reference
                || (targetYear != null && referenceYear != null && !targetYear.equals(referenceYear))
                || (year != null && !year.matches("[1-9][0-9]{3}"))) {
            throw new BusinessRuleException(INVALID);
        }
        int resolvedYear = year == null ? clockYear : Integer.parseInt(year);
        return Optional.of(new IncomeComparisonReport(YearMonth.of(resolvedYear, reference), YearMonth.of(resolvedYear, target)));
    }

    private static Matcher matcher(String instruction) {
        String normalized = instruction == null || instruction.length() > 500 ? ""
                : Normalizer.normalize(instruction.strip(), Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                        .replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        return COMPARISON.matcher(normalized);
    }

    private static String name(Month month) { return month.getDisplayName(TextStyle.FULL, SPANISH); }

    private static Month month(String label) {
        return Arrays.stream(Month.values()).filter(month -> name(month).equals(label)).findFirst().orElseThrow();
    }

    String referenceSql() { return sql(reference); }
    String targetSql() { return sql(target); }

    private static String sql(YearMonth month) {
        return "SELECT payment_method, SUM(amount_bs) FROM report_income WHERE day >= '" + month.atDay(1)
                + "' AND day <= '" + month.atEndOfMonth() + "' GROUP BY payment_method ORDER BY payment_method LIMIT " + ROW_LIMIT;
    }

    String title() { return "Comparación de ingresos: " + name(target.getMonth()) + " frente a "
            + name(reference.getMonth()) + " de " + target.getYear(); }

    Analysis summarize(ReportResult referenceRows, ReportResult targetRows) {
        var byMethod = new TreeMap<String, Totals>();
        addPeriod(byMethod, referenceRows, true);
        addPeriod(byMethod, targetRows, false);
        var total = byMethod.values().stream().reduce(EMPTY, Totals::add);
        var rows = new ArrayList<List<Object>>();
        rows.add(total.row("TOTAL"));
        byMethod.forEach((method, amounts) -> rows.add(amounts.row(method)));
        var result = new ReportResult(List.of("Método de pago (aporte contable, no causal)",
                period(reference, " a ") + " (Bs)", period(target, " a ") + " (Bs)", "Variación (Bs)", "Variación (%)"), rows);
        String contributors = byMethod.entrySet().stream()
                .map(entry -> entry.getKey() + " Bs " + entry.getValue().delta().toPlainString())
                .collect(Collectors.joining("; "));
        String referenceName = name(reference.getMonth());
        String natural = "Ingresos del " + period(reference, " al ") + ": Bs " + total.reference().toPlainString()
                + ". Ingresos del " + period(target, " al ") + ": Bs " + total.target().toPlainString()
                + ". Variación (" + name(target.getMonth()) + " − " + referenceName + "): Bs " + total.delta().toPlainString() + " ("
                + (total.reference().signum() == 0 ? "no calculable: ingresos de " + referenceName + " = Bs 0.00" : total.percent() + " %")
                + "). " + (contributors.isEmpty() ? "Sin ingresos registrados en los dos períodos." :
                "Aportes observados por método de pago: " + contributors + ".") + " Estos datos no permiten determinar causas.";
        return new Analysis(result, natural);
    }

    private static void addPeriod(TreeMap<String, Totals> byMethod, ReportResult source, boolean isReference) {
        if (source.rows().size() >= ROW_LIMIT) {
            throw new BusinessRuleException("No se pudo completar la comparación sin truncar los datos");
        }
        for (var row : source.rows()) {
            var method = row.get(0).toString();
            var amount = (BigDecimal) row.get(1);
            byMethod.merge(method, isReference ? new Totals(amount, ZERO_BS) : new Totals(ZERO_BS, amount), Totals::add);
        }
    }

    private static String period(YearMonth month, String separator) {
        return month.atDay(1) + separator + month.atEndOfMonth();
    }

    record Analysis(ReportResult data, String narrative) { }

    private record Totals(BigDecimal reference, BigDecimal target) {
        Totals add(Totals other) { return new Totals(reference.add(other.reference), target.add(other.target)); }
        BigDecimal delta() { return target.subtract(reference); }
        BigDecimal percent() { return delta().movePointRight(2).divide(reference, 2, RoundingMode.HALF_UP); }
        List<Object> row(String label) {
            return List.of(label, reference, target, delta(), reference.signum() == 0 ? NOT_CALCULABLE : percent());
        }
    }
}
