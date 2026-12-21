package com.dentalplatform.erp.financebilling.application.supervisor;

import com.dentalplatform.erp.financebilling.application.guardrail.PromptInjectionGuardrail;
import com.dentalplatform.erp.shared.domain.exception.BusinessRuleException;

import java.text.Normalizer;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Only typed monitoring preferences survive parsing; there is no free-text execution path. */
public record SupervisorObjective(int cadenceMinutes, Set<Signal> signals) {
    public enum Signal { OVERDUE_DEBT, FALLING_INCOME, STOCK_SHORTAGE }

    private static final PromptInjectionGuardrail GUARDRAIL = new PromptInjectionGuardrail();
    private static final String SIGNAL = "(?:deudas vencidas|disminucion de ingresos|falta de insumos)";
    private static final Pattern SIGNAL_PATTERN = Pattern.compile(SIGNAL);
    private static final Pattern OBJECTIVE = Pattern.compile(
            "monitorea mi negocio cada ([1-9][0-9]{0,9}) minutos? y avisame por telegram si detectas ("
                    + SIGNAL + "(?: *, *" + SIGNAL + ")*(?: *,? (?:y|o) " + SIGNAL + ")?)\\.?");

    public SupervisorObjective {
        if (cadenceMinutes <= 0 || signals == null || signals.isEmpty()) {
            throw unsupportedObjective();
        }
        signals = Set.copyOf(signals);
    }

    public static SupervisorObjective parse(String instruction) {
        GUARDRAIL.validar(instruction);
        String normalized = Normalizer.normalize(instruction, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").replaceAll("(?U)\\s+", " ").strip().toLowerCase(Locale.ROOT);
        var objective = OBJECTIVE.matcher(normalized);
        if (!objective.matches()) {
            throw unsupportedObjective();
        }
        int cadence;
        try {
            cadence = Integer.parseInt(objective.group(1));
        } catch (NumberFormatException overflow) {
            throw unsupportedObjective();
        }
        var signals = EnumSet.noneOf(Signal.class);
        var requested = SIGNAL_PATTERN.matcher(objective.group(2));
        while (requested.find()) {
            signals.add(switch (requested.group()) {
                case "deudas vencidas" -> Signal.OVERDUE_DEBT;
                case "disminucion de ingresos" -> Signal.FALLING_INCOME;
                case "falta de insumos" -> Signal.STOCK_SHORTAGE;
                default -> throw new IllegalStateException("Unsupported supervisor signal");
            });
        }
        return new SupervisorObjective(cadence, signals);
    }

    private static BusinessRuleException unsupportedObjective() {
        return new BusinessRuleException("Indicá cada cuántos minutos monitorear y qué señales vigilar por Telegram");
    }
}
