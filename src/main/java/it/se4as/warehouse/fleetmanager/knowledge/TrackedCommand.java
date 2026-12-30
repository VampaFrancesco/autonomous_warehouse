package it.se4as.warehouse.fleetmanager.knowledge;

import it.se4as.warehouse.communication.CommandReports.ReconciliationDiscrepancy;
import it.se4as.warehouse.communication.CommandReports.ReconciliationReportDto;
import it.se4as.warehouse.communication.CommandReports.ReconciliationStatus;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;

import java.util.List;

/** Associa il comando e la telemetria di partenza alla verifica successiva. */
public final class TrackedCommand {
    private final CommandDto command;
    private final CommandResultDto declaredResult;
    private final RobotTelemetryDto before;
    private ReconciliationReportDto report;

    TrackedCommand(CommandDto command, CommandResultDto result, RobotTelemetryDto before) {
        this.command = command;
        this.declaredResult = result;
        this.before = before;
        report = report(ReconciliationStatus.PENDING, null, List.of());
    }

    public CommandDto command() { return command; }
    public CommandResultDto declaredResult() { return declaredResult; }
    public RobotTelemetryDto before() { return before; }
    public ReconciliationReportDto report() { return report; }

    public ReconciliationReportDto verify(long tick, List<ReconciliationDiscrepancy> discrepancies) {
        var status = discrepancies.isEmpty() ? ReconciliationStatus.CONFIRMED : ReconciliationStatus.DISCREPANCY;
        report = report(status, tick, discrepancies);
        return report;
    }

    private ReconciliationReportDto report(ReconciliationStatus status, Long tick,
                                           List<ReconciliationDiscrepancy> discrepancies) {
        return new ReconciliationReportDto(command.commandId(), command.runId(), command.robotId(),
                declaredResult.status(), status, tick, discrepancies);
    }
}
