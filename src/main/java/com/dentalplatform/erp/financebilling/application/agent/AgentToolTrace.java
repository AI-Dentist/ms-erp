package com.dentalplatform.erp.financebilling.application.agent;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * What the tools actually executed during one agent run. A tool records itself only after it succeeded, so a tool the
 * model asked for but the caller's role denied (or whose use case failed) never appears. Bound to the thread that
 * runs the agent (Spring AI executes blocking tool calls on the caller's thread); when no run is active, e.g. a direct
 * MCP tool call, recording is a no-op.
 */
@Component
public class AgentToolTrace {
    private static final ThreadLocal<Run> CURRENT = new ThreadLocal<>();
    private static final Pattern NOVEMBER_REQUEST = Pattern.compile(
            "genera un reporte de los ingresos del mes de noviembre(?: de ([1-9][0-9]{3}))?\\.?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    public Run begin() { return begin(null); }

    public Run begin(String instruction) {
        Run run = new Run(instruction);
        CURRENT.set(run);
        return run;
    }

    public void end() { CURRENT.remove(); }

    public static boolean esReporteNoviembre(String instruction) {
        return instruction != null && NOVEMBER_REQUEST.matcher(instruction.strip()).matches();
    }

    public static OptionalInt anioExplicitoReporteNoviembre(String instruction) {
        if (instruction == null) { return OptionalInt.empty(); }
        var match = NOVEMBER_REQUEST.matcher(instruction.strip());
        return match.matches() && match.group(1) != null
                ? OptionalInt.of(Integer.parseInt(match.group(1))) : OptionalInt.empty();
    }

    String solicitudOriginal() {
        Run run = CURRENT.get();
        return run == null ? null : run.originalInstruction;
    }

    String solicitudNoviembreOriginal() {
        String original = solicitudOriginal();
        return esReporteNoviembre(original) ? original : null;
    }

    void comparisonRejected() {
        Run run = CURRENT.get();
        if (run != null) { run.comparisonRejected = true; }
    }

    void executed(String tool) {
        Run run = CURRENT.get();
        if (run != null) { run.tools.add(tool); }
    }

    void crud(String tool, UUID affectedId) {
        Run run = CURRENT.get();
        if (run != null) { run.crud = tool + ":" + affectedId; }
    }

    // Track entry separately from success; failed callbacks never appear in the executed-tool list.
    void reportAttempted() {
        Run run = CURRENT.get();
        if (run != null) { run.reportAttempted = true; }
    }

    void report(UUID reportId) {
        Run run = CURRENT.get();
        if (run != null) { run.reportId = reportId; }
    }

    void n8nSent(boolean sent) {
        Run run = CURRENT.get();
        if (run != null) { run.n8nSent |= sent; }
    }

    void multichannel(NotificacionMulticanalPayload payload) {
        Run run = CURRENT.get();
        if (run != null) { run.multichannel = payload; }
    }

    public static final class Run {
        private final String originalInstruction;
        private final List<String> tools = new ArrayList<>();
        private String crud;
        private boolean n8nSent;
        private UUID reportId;
        private boolean reportAttempted;
        private boolean comparisonRejected;
        private NotificacionMulticanalPayload multichannel;

        public Run() { this(null); }

        private Run(String instruction) { this.originalInstruction = instruction; }

        public List<String> tools() { return List.copyOf(tools); }
        public String crud() { return crud; }
        public boolean n8nSent() { return n8nSent; }
        public UUID reportId() { return reportId; }
        public boolean reportAttempted() { return reportAttempted; }
        public boolean comparisonRejected() { return comparisonRejected; }
        public NotificacionMulticanalPayload multichannel() { return multichannel; }
    }
}
