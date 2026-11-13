package com.dentalplatform.erp.financebilling.application.agent;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * What the tools actually executed during one agent run. A tool records itself only after it succeeded, so a tool the
 * model asked for but the caller's role denied (or whose use case failed) never appears. Bound to the thread that
 * runs the agent (Spring AI executes blocking tool calls on the caller's thread); when no run is active, e.g. a direct
 * MCP tool call, recording is a no-op.
 */
@Component
public class AgentToolTrace {
    private static final ThreadLocal<Run> CURRENT = new ThreadLocal<>();

    public Run begin() { return begin(null); }

    public Run begin(String instruction) {
        Run run = new Run(instruction);
        CURRENT.set(run);
        return run;
    }

    public void end() { CURRENT.remove(); }

    public static boolean esReporteNoviembre(String instruction) {
        return instruction != null && instruction.strip().equalsIgnoreCase(
                "genera un reporte de los ingresos del mes de noviembre");
    }

    String solicitudReporte(String modelRequest) {
        Run run = CURRENT.get();
        return run != null && esReporteNoviembre(run.originalInstruction)
                ? run.originalInstruction : modelRequest;
    }

    void executed(String tool) {
        Run run = CURRENT.get();
        if (run != null) { run.tools.add(tool); }
    }

    void crud(String tool, UUID affectedId) {
        Run run = CURRENT.get();
        if (run != null) { run.crud = tool + ":" + affectedId; }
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
        private NotificacionMulticanalPayload multichannel;

        public Run() { this(null); }

        private Run(String instruction) { this.originalInstruction = instruction; }

        public List<String> tools() { return List.copyOf(tools); }
        public String crud() { return crud; }
        public boolean n8nSent() { return n8nSent; }
        public UUID reportId() { return reportId; }
        public NotificacionMulticanalPayload multichannel() { return multichannel; }
    }
}
