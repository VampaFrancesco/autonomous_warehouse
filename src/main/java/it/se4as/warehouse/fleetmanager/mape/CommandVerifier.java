package it.se4as.warehouse.fleetmanager.mape;

import it.se4as.warehouse.communication.CommandReports.DiscrepancyType;
import it.se4as.warehouse.communication.CommandReports.ReconciliationDiscrepancy;
import it.se4as.warehouse.communication.CommandReports.ReconciliationReportDto;
import it.se4as.warehouse.fleetmanager.knowledge.TrackedCommand;
import it.se4as.warehouse.model.Protocol.CommandAction;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.CommandStatus;
import it.se4as.warehouse.model.Protocol.RobotStatus;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Confronta il riscontro del simulatore con posizione, carico e stato osservati. */
final class CommandVerifier {
    private final int pickingTicks;

    CommandVerifier(int pickingTicks) {
        this.pickingTicks = pickingTicks;
    }

    ReconciliationReportDto reconcile(TrackedCommand tracked, SnapshotDto snapshot) {
        CommandDto command = tracked.command();
        CommandResultDto declared = tracked.declaredResult();
        RobotTelemetryDto before = tracked.before();
        RobotTelemetryDto observed = snapshot.robotsById().get(command.robotId());

        List<ReconciliationDiscrepancy> discrepancies = new ArrayList<>();
        if (observed == null) {
            discrepancies.add(new ReconciliationDiscrepancy(
                    DiscrepancyType.ROBOT_MISSING,
                    "Robot " + command.robotId() + " assente nello snapshot al tick " + snapshot.tick()
            ));
        } else if (declared.status() == CommandStatus.REJECTED) {
            verifyRejectedCommand(command, declared, before, observed, discrepancies);
        } else {
            verifyExecutedOrAcceptedCommand(command, declared, before, observed, snapshot.tick(), discrepancies);
        }

        return tracked.verify(snapshot.tick(), discrepancies);
    }

    private static void verifyRejectedCommand(CommandDto command,
                                              CommandResultDto declared,
                                              RobotTelemetryDto before,
                                              RobotTelemetryDto observed,
                                              List<ReconciliationDiscrepancy> discrepancies) {
        CommandResultDto lastResult = observed.lastResult();
        if (lastResult != null && command.commandId().equals(lastResult.commandId())) {
            if (lastResult.status() != CommandStatus.REJECTED) {
                discrepancies.add(new ReconciliationDiscrepancy(
                        DiscrepancyType.RESULT_STATUS_MISMATCH,
                        "Comando " + command.commandId() + " dichiarato REJECTED ma telemetria riporta " + lastResult.status()
                ));
            }
            if (declared.rejectionReason() != null && lastResult.rejectionReason() != null
                    && declared.rejectionReason() != lastResult.rejectionReason()) {
                discrepancies.add(new ReconciliationDiscrepancy(
                        DiscrepancyType.REJECTION_REASON_MISMATCH,
                        "Motivo rifiuto dichiarato=" + declared.rejectionReason() + ", osservato=" + lastResult.rejectionReason()
                ));
            }
            if (!Objects.equals(declared.planVersion(), lastResult.planVersion())) {
                discrepancies.add(new ReconciliationDiscrepancy(
                        DiscrepancyType.PLAN_VERSION_MISMATCH,
                        "planVersion dichiarata=" + declared.planVersion() + ", osservata=" + lastResult.planVersion()
                ));
            }
        }
        if (command.action() == CommandAction.MOVE
                && before != null
                && command.destination() != null
                && !before.position().equals(command.destination())
                && command.destination().equals(observed.position())) {
            discrepancies.add(new ReconciliationDiscrepancy(
                    DiscrepancyType.POSITION_MISMATCH,
                    "Comando MOVE rifiutato ma il robot risulta spostato a " + command.destination()
            ));
        }
    }

    private void verifyExecutedOrAcceptedCommand(CommandDto command,
                                                  CommandResultDto declared,
                                                  RobotTelemetryDto before,
                                                  RobotTelemetryDto observed,
                                                  long observedTick,
                                                  List<ReconciliationDiscrepancy> discrepancies) {
        CommandResultDto lastResult = observed.lastResult();
        if (lastResult == null) {
            discrepancies.add(new ReconciliationDiscrepancy(
                    DiscrepancyType.MISSING_LAST_RESULT,
                    "Telemetria priva di lastResult per il comando " + command.commandId()
            ));
        } else if (!command.commandId().equals(lastResult.commandId())) {
            discrepancies.add(new ReconciliationDiscrepancy(
                    DiscrepancyType.COMMAND_ID_MISMATCH,
                    "Atteso lastResult per commandId=" + command.commandId() + ", osservato " + lastResult.commandId()
            ));
        } else {
            if (lastResult.status() == CommandStatus.REJECTED) {
                discrepancies.add(new ReconciliationDiscrepancy(
                        DiscrepancyType.RESULT_STATUS_MISMATCH,
                        "Comando dichiarato " + declared.status() + " ma telemetria riporta REJECTED ("
                                + lastResult.rejectionReason() + ")"
                ));
            }
            if (!Objects.equals(declared.planVersion(), lastResult.planVersion())) {
                discrepancies.add(new ReconciliationDiscrepancy(
                        DiscrepancyType.PLAN_VERSION_MISMATCH,
                        "planVersion dichiarata=" + declared.planVersion() + ", osservata=" + lastResult.planVersion()
                ));
            }
        }

        boolean expectedExecuted = declared.status() == CommandStatus.EXECUTED
                || (lastResult != null && command.commandId().equals(lastResult.commandId())
                && lastResult.status() == CommandStatus.EXECUTED);
        if (!expectedExecuted) {
            return;
        }

        if (observed.status() == RobotStatus.ERROR) {
            discrepancies.add(new ReconciliationDiscrepancy(
                    DiscrepancyType.STATUS_MISMATCH,
                    "Comando dichiarato eseguito ma robot " + command.robotId() + " in stato ERROR"
            ));
        }

        switch (command.action()) {
            case MOVE -> {
                if (command.destination() != null && !command.destination().equals(observed.position())) {
                    discrepancies.add(new ReconciliationDiscrepancy(
                            DiscrepancyType.POSITION_MISMATCH,
                            "Posizione attesa " + command.destination() + " dopo MOVE, osservata " + observed.position()
                    ));
                }
            }
            case PICK -> {
                if (observed.load() == null) {
                    discrepancies.add(new ReconciliationDiscrepancy(
                            DiscrepancyType.LOAD_MISMATCH, "Atteso carico presente dopo PICK, osservato load=null"
                    ));
                }
            }
            case RETURN_CONTAINER -> {
                if (observed.load() != null) {
                    discrepancies.add(new ReconciliationDiscrepancy(
                            DiscrepancyType.LOAD_MISMATCH,
                            "Atteso robot scarico dopo RETURN_CONTAINER, osservato load=" + observed.load()
                    ));
                }
            }
            case START_SERVICE -> {
                long startedTick = declared.tick() != null ? declared.tick() : command.validTick();
                RobotStatus expectedStatus = observedTick - startedTick >= pickingTicks
                        ? RobotStatus.CARRYING : RobotStatus.PICKING;
                if (observed.status() != expectedStatus) {
                    discrepancies.add(new ReconciliationDiscrepancy(
                            DiscrepancyType.STATUS_MISMATCH,
                            "Atteso stato " + expectedStatus + " dopo START_SERVICE, osservato " + observed.status()
                    ));
                }
            }
            case CHARGE -> {
                if (observed.status() != RobotStatus.CHARGING) {
                    discrepancies.add(new ReconciliationDiscrepancy(
                            DiscrepancyType.STATUS_MISMATCH,
                            "Atteso stato CHARGING dopo CHARGE, osservato " + observed.status()
                    ));
                }
                if (before != null && observed.energy() < before.energy()) {
                    discrepancies.add(new ReconciliationDiscrepancy(
                            DiscrepancyType.STATUS_MISMATCH,
                            "Energia diminuita dopo CHARGE: prima=" + before.energy() + ", osservata=" + observed.energy()
                    ));
                }
            }
            case WAIT -> {
                if (before != null && !before.position().equals(observed.position())) {
                    discrepancies.add(new ReconciliationDiscrepancy(
                            DiscrepancyType.POSITION_MISMATCH,
                            "Robot spostato nonostante WAIT: prima=" + before.position() + ", osservata=" + observed.position()
                    ));
                }
            }
            case ASSIGN_MISSION -> {
            }
        }
    }
}
