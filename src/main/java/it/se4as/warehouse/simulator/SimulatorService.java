package it.se4as.warehouse.simulator;

import it.se4as.warehouse.communication.ProtocolValidator.CommandValidation;
import it.se4as.warehouse.communication.ProtocolValidator;
import it.se4as.warehouse.communication.SimulatorClient;
import it.se4as.warehouse.model.Cell;
import it.se4as.warehouse.model.Edge;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.CommandStatus;
import it.se4as.warehouse.model.Protocol.RejectionReason;
import it.se4as.warehouse.model.Protocol.SimulationEventDto;
import it.se4as.warehouse.model.Protocol.SimulationEventType;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import it.se4as.warehouse.model.Protocol;
import it.se4as.warehouse.model.Scenario;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.Set;

@Service
@Profile("!coordinator")
public class SimulatorService implements SimulatorClient {

    private final Scenario scenario;
    private final ProtocolValidator validator;
    private final CommandExecutor commandExecutor;
    private SimulationRunState run;

    @Autowired
    public SimulatorService(Scenario scenario, ProtocolValidator validator) {
        this(scenario, validator, CommandExecutor.defaultExecutor());
    }

    public SimulatorService(Scenario scenario,
                            ProtocolValidator validator,
                            CommandExecutor commandExecutor) {
        this.scenario = scenario;
        this.validator = validator;
        this.commandExecutor = commandExecutor;
        reset(Protocol.DEFAULT_RUN_ID);
    }

    public record CommandSubmissionOutcome(CommandResultDto result, boolean replayed) {
    }

    @Override
    public SnapshotDto fetchSnapshot() {
        return currentSnapshot();
    }

    @Override
    public CommandResultDto sendCommand(CommandDto command) {
        return submitCommand(command).result();
    }

    public synchronized SnapshotDto currentSnapshot() {
        return run.toSnapshotDto();
    }

    public synchronized SnapshotDto advanceTick() {
        run.advanceTick();
        return run.toSnapshotDto();
    }

    public synchronized SnapshotDto reset(String runId) {
        String id = runId == null || runId.isBlank() ? Protocol.DEFAULT_RUN_ID : runId.trim();
        run = new SimulationRunState(id, scenario);
        return run.toSnapshotDto();
    }

    public synchronized SnapshotDto setBlockedCells(Set<Cell> blockedCells) {
        run.setBlockedCells(blockedCells);
        return run.toSnapshotDto();
    }

    public synchronized Set<Cell> blockedCells() {
        return run.blockedCells();
    }

    public synchronized SnapshotDto setBlockedEdges(Set<Edge> blockedEdges) {
        run.setDynamicBlockedEdges(blockedEdges);
        return run.toSnapshotDto();
    }

    public synchronized CommandSubmissionOutcome submitCommand(CommandDto command) {

        CommandValidation validation = validator.validateCommand(command);
        if (!validation.valid()) {
            CommandResultDto rejected = CommandResultDto.rejected(
                    command, run.tick(), validation.primaryReason(), validation.joinedErrors()
            );
            return new CommandSubmissionOutcome(rejected, false);
        }

        if (!run.runId().equals(command.runId())) {
            CommandResultDto rejected = CommandResultDto.rejected(
                    command, run.tick(), RejectionReason.RUN_ID_MISMATCH,
                    "runId incoerente: atteso " + run.runId() + ", ricevuto " + command.runId()
            );
            return new CommandSubmissionOutcome(rejected, false);
        }

        // Idempotenza prima di qualsiasi controllo di conflitto o stato del tick
        CommandResultDto existing = run.findCommandResult(command.commandId());
        if (existing != null) {
            return new CommandSubmissionOutcome(existing, true);
        }

        CommandResultDto result = evaluateAndExecute(run, command);
        run.recordCommandResult(command.commandId(), result);
        return new CommandSubmissionOutcome(result, false);
    }

    public void scheduleCellClosure(long atTick, Cell cell) {
        scheduleEvent(new SimulationEventDto(SimulationEventType.CELL_CLOSURE, atTick, cell, null, null, null));
    }

    public void scheduleStationClosure(long atTick, String stationId) {
        scheduleEvent(new SimulationEventDto(SimulationEventType.STATION_CLOSURE, atTick, null, stationId, null, null));
    }

    public synchronized void scheduleEvent(SimulationEventDto event) {
        if (event == null || event.type() == null || event.tick() == null || event.tick() <= run.tick()) {
            throw new IllegalArgumentException("Specificare il tipo di evento e un tick futuro");
        }
        switch (event.type()) {
            case CELL_CLOSURE -> {
                Cell cell = event.cell();
                if (cell == null || !scenario.contains(cell.x(), cell.y())) {
                    throw new IllegalArgumentException("La cella da chiudere deve essere nella griglia");
                }
            }
            case STATION_CLOSURE -> {
                if (scenario.getStations().stream().noneMatch(station -> station.id().equals(event.stationId()))) {
                    throw new IllegalArgumentException("Postazione sconosciuta: " + event.stationId());
                }
            }
            case BATTERY_CHANGE, TELEMETRY_LOSS, TELEMETRY_RESTORE -> {
                if (run.robot(event.robotId()) == null) {
                    throw new IllegalArgumentException("Robot sconosciuto: " + event.robotId());
                }
                if (event.type() == SimulationEventType.BATTERY_CHANGE
                        && (event.energy() == null || event.energy() < 0 || event.energy() > scenario.getCapacity())) {
                    throw new IllegalArgumentException("L'energia deve essere compresa tra zero e la capacità del robot");
                }
            }
        }
        run.schedule(event);
    }

    private CommandResultDto evaluateAndExecute(SimulationRunState run, CommandDto command) {
        if (run.robot(command.robotId()) == null) {
            return CommandResultDto.rejected(
                    command, run.tick(), RejectionReason.UNKNOWN_ROBOT,
                    "Robot sconosciuto nella run " + run.runId() + ": " + command.robotId()
            );
        }
        if (command.validTick() < run.tick()) {
            return CommandResultDto.rejected(
                    command, run.tick(), RejectionReason.EXPIRED_TICK,
                    "Comando con tick scaduto: validTick=" + command.validTick() + ", currentTick=" + run.tick()
            );
        }
        if (command.validTick() > run.tick()) {
            return CommandResultDto.rejected(
                    command, run.tick(), RejectionReason.TICK_MISMATCH,
                    "Comando incoerente con il tick corrente: validTick=" + command.validTick()
                            + ", currentTick=" + run.tick()
            );
        }
        if (command.planVersion() < run.latestPlanVersion()) {
            return CommandResultDto.rejected(
                    command, run.tick(), RejectionReason.STALE_PLAN_VERSION,
                    "Versione del piano superata: planVersion=" + command.planVersion()
                            + ", latestPlanVersion=" + run.latestPlanVersion()
            );
        }
        if (run.isOffline(command.robotId())) {
            return CommandResultDto.rejected(command, run.tick(), RejectionReason.EXECUTION_REJECTED,
                    "Telemetria del robot indisponibile");
        }

        CommandResultDto result = commandExecutor.execute(run, command);
        if (result.status() == CommandStatus.EXECUTED || result.status() == CommandStatus.ACCEPTED) {
            run.updateLatestPlanVersion(command.planVersion());
        }
        return result;
    }
}
