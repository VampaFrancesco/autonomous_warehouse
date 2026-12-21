package it.se4as.warehouse.coordinator;

import com.fasterxml.jackson.annotation.JsonInclude;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.protocol.Protocol.CommandAction;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.RejectionReason;
import it.se4as.warehouse.protocol.Protocol.RobotStatus;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import it.se4as.warehouse.protocol.ProtocolExceptionHandler.ProtocolException;
import it.se4as.warehouse.protocol.ProtocolValidator;
import it.se4as.warehouse.protocol.ProtocolValidator.CommandValidation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

@Service
@Profile("!simulator")
public class CoordinatorService {

    private final SimulatorClient simulatorClient;
    private final ProtocolValidator validator;
    private final int pickingTicks;
    private final ConcurrentHashMap<String, CoordinatorRunState> runs = new ConcurrentHashMap<>();

    @Autowired
    public CoordinatorService(SimulatorClient simulatorClient, ProtocolValidator validator, Scenario scenario) {
        this(simulatorClient, validator, scenario.getPickingTicks());
    }

    CoordinatorService(SimulatorClient simulatorClient, ProtocolValidator validator, int pickingTicks) {
        this.simulatorClient = simulatorClient;
        this.validator = validator;
        this.pickingTicks = pickingTicks;
    }

    public enum ReconciliationStatus {
        PENDING,
        CONFIRMED,
        DISCREPANCY
    }

    public enum DiscrepancyType {
        ROBOT_MISSING,
        MISSING_LAST_RESULT,
        COMMAND_ID_MISMATCH,
        RESULT_STATUS_MISMATCH,
        PLAN_VERSION_MISMATCH,
        REJECTION_REASON_MISMATCH,
        POSITION_MISMATCH,
        LOAD_MISMATCH,
        STATUS_MISMATCH
    }

    public record ReconciliationDiscrepancy(DiscrepancyType type, String detail) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ReconciliationReportDto(
            String commandId,
            String runId,
            String robotId,
            CommandStatus declaredStatus,
            ReconciliationStatus status,
            Long observedTick,
            List<ReconciliationDiscrepancy> discrepancies
    ) {
        public ReconciliationReportDto {
            discrepancies = discrepancies == null ? List.of() : List.copyOf(discrepancies);
        }
    }

    public record SnapshotIngestionResponseDto(
            boolean accepted,
            String runId,
            long tick,
            long mapVersion,
            long sequence,
            boolean allSynchronized,
            List<ReconciliationReportDto> reconciliations
    ) {
        public SnapshotIngestionResponseDto {
            reconciliations = reconciliations == null ? List.of() : List.copyOf(reconciliations);
        }
    }

    public record CommandDispatchResponseDto(
            CommandResultDto result,
            ReconciliationStatus reconciliationStatus
    ) {
    }

    public SnapshotIngestionResponseDto ingestSnapshot(SnapshotDto snapshot) {
        return ingestSnapshot(snapshot, false);
    }

    void ingestTickSnapshot(SnapshotDto snapshot) {
        ingestSnapshot(snapshot, true);
    }

    private SnapshotIngestionResponseDto ingestSnapshot(SnapshotDto snapshot, boolean allowSameTick) {
        List<String> errors = validator.validateSnapshot(snapshot);
        if (!errors.isEmpty()) {
            throw ProtocolException.badRequest("MALFORMED_SNAPSHOT", "Snapshot malformato rifiutato", errors);
        }

        CoordinatorRunState runState = runs.computeIfAbsent(snapshot.runId(), id -> new CoordinatorRunState());
        runState.lock.writeLock().lock();
        try {
            if (runState.latestSnapshot != null) {
                validateMonotonicOrdering(runState.latestSnapshot, snapshot, allowSameTick);
            }

            runState.latestSnapshot = snapshot;

            List<ReconciliationReportDto> reports = new ArrayList<>();
            for (TrackedCommand tracked : runState.trackedCommands.values()) {
                if (tracked.status == ReconciliationStatus.PENDING && isReadyForReconciliation(tracked, snapshot)) {
                    reports.add(reconcile(tracked, snapshot));
                }
            }

            boolean allSynchronized = reports.stream()
                    .allMatch(report -> report.status() == ReconciliationStatus.CONFIRMED);

            return new SnapshotIngestionResponseDto(
                    true, snapshot.runId(), snapshot.tick(), snapshot.mapVersion(),
                    snapshot.sequence(), allSynchronized, reports
            );
        } finally {
            runState.lock.writeLock().unlock();
        }
    }

    public SnapshotDto latestSnapshot(String runId) {
        CoordinatorRunState runState = requireRun(runId);
        runState.lock.readLock().lock();
        try {
            if (runState.latestSnapshot == null) {
                throw ProtocolException.notFound("RUN_NOT_FOUND", "Nessuno stato trovato per runId: " + runId);
            }
            return runState.latestSnapshot;
        } finally {
            runState.lock.readLock().unlock();
        }
    }

    public CommandDispatchResponseDto dispatchCommand(CommandDto command) {
        validateCommandOrThrow(command);
        RobotTelemetryDto before = currentRobotTelemetry(command.runId(), command.robotId());
        CommandResultDto declaredResult = simulatorClient.sendCommand(command);
        TrackedCommand tracked = trackCommand(command, declaredResult, before);
        return new CommandDispatchResponseDto(declaredResult, tracked.status);
    }

    public ReconciliationReportDto recordDispatchedCommand(CommandDto command, CommandResultDto declaredResult) {
        validateCommandOrThrow(command);
        if (declaredResult == null || declaredResult.status() == null) {
            throw ProtocolException.badRequest("INVALID_COMMAND_RESULT",
                    "Esito comando obbligatorio per il tracciamento", List.of());
        }
        RobotTelemetryDto before = currentRobotTelemetry(command.runId(), command.robotId());
        return trackCommand(command, declaredResult, before).toReportDto();
    }

    public SnapshotIngestionResponseDto syncFromSimulator() {
        return ingestSnapshot(simulatorClient.fetchSnapshot());
    }

    public List<ReconciliationReportDto> reconciliations(String runId) {
        CoordinatorRunState runState = requireRun(runId);
        runState.lock.readLock().lock();
        try {
            return runState.trackedCommands.values().stream()
                    .map(TrackedCommand::toReportDto)
                    .toList();
        } finally {
            runState.lock.readLock().unlock();
        }
    }

    public ReconciliationReportDto reconciliation(String runId, String commandId) {
        CoordinatorRunState runState = requireRun(runId);
        runState.lock.readLock().lock();
        try {
            TrackedCommand tracked = runState.trackedCommands.get(commandId);
            if (tracked == null) {
                throw ProtocolException.notFound("COMMAND_NOT_FOUND",
                        "Comando " + commandId + " non tracciato nella run " + runId);
            }
            return tracked.toReportDto();
        } finally {
            runState.lock.readLock().unlock();
        }
    }

    public void clearAll() {
        runs.clear();
    }

    public void clearRun(String runId) {
        runs.remove(runId);
    }

    private void validateCommandOrThrow(CommandDto command) {
        CommandValidation validation = validator.validateCommand(command);
        if (!validation.valid()) {
            RejectionReason reason = validation.primaryReason();
            String code = reason != null ? reason.name() : RejectionReason.INVALID_FIELD.name();
            throw ProtocolException.badRequest(code, "Comando non valido", validation.errors());
        }
    }

    private TrackedCommand trackCommand(CommandDto command,
                                        CommandResultDto declaredResult,
                                        RobotTelemetryDto before) {
        CoordinatorRunState runState = runs.computeIfAbsent(command.runId(), id -> new CoordinatorRunState());
        runState.lock.writeLock().lock();
        try {
            return runState.trackedCommands.computeIfAbsent(
                    command.commandId(),
                    id -> new TrackedCommand(command, declaredResult, before)
            );
        } finally {
            runState.lock.writeLock().unlock();
        }
    }

    private RobotTelemetryDto currentRobotTelemetry(String runId, String robotId) {
        CoordinatorRunState runState = runs.get(runId);
        if (runState == null) {
            return null;
        }
        runState.lock.readLock().lock();
        try {
            return runState.latestSnapshot == null ? null : runState.latestSnapshot.robotsById().get(robotId);
        } finally {
            runState.lock.readLock().unlock();
        }
    }

    private CoordinatorRunState requireRun(String runId) {
        CoordinatorRunState runState = runs.get(runId);
        if (runState == null) {
            throw ProtocolException.notFound("RUN_NOT_FOUND", "Nessuno stato trovato per runId: " + runId);
        }
        return runState;
    }

    private static void validateMonotonicOrdering(SnapshotDto latest, SnapshotDto incoming, boolean allowSameTick) {
        if (incoming.sequence() < latest.sequence()
                || incoming.tick() < latest.tick()
                || incoming.mapVersion() < latest.mapVersion()) {
            throw ProtocolException.conflict(
                    "OUT_OF_ORDER_SNAPSHOT",
                    "Snapshot fuori ordine per runId=" + incoming.runId()
                            + ": ricevuto (sequence=" + incoming.sequence()
                            + ", tick=" + incoming.tick() + ", mapVersion=" + incoming.mapVersion()
                            + "), ultimo accettato (sequence=" + latest.sequence()
                            + ", tick=" + latest.tick() + ", mapVersion=" + latest.mapVersion() + ")"
            );
        }
        boolean sameSequence = incoming.sequence().equals(latest.sequence());
        boolean sameTick = incoming.tick().equals(latest.tick());
        if ((sameSequence || sameTick) && !(allowSameTick && sameSequence && sameTick)) {
            throw ProtocolException.conflict(
                    "DUPLICATE_SNAPSHOT",
                    "Snapshot duplicato per runId=" + incoming.runId()
                            + ": ricevuto (sequence=" + incoming.sequence() + ", tick=" + incoming.tick()
                            + "), ultimo accettato (sequence=" + latest.sequence() + ", tick=" + latest.tick() + ")"
            );
        }
    }

    private static boolean isReadyForReconciliation(TrackedCommand tracked, SnapshotDto snapshot) {
        Long declaredTick = tracked.declaredResult.tick();
        return declaredTick == null || snapshot.tick() >= declaredTick;
    }

    private ReconciliationReportDto reconcile(TrackedCommand tracked, SnapshotDto snapshot) {
        CommandDto command = tracked.command;
        CommandResultDto declared = tracked.declaredResult;
        RobotTelemetryDto before = tracked.telemetryBeforeCommand;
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

        tracked.status = discrepancies.isEmpty() ? ReconciliationStatus.CONFIRMED : ReconciliationStatus.DISCREPANCY;
        tracked.observedTick = snapshot.tick();
        tracked.discrepancies = List.copyOf(discrepancies);
        return tracked.toReportDto();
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

    private static final class CoordinatorRunState {
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        private final Map<String, TrackedCommand> trackedCommands = new LinkedHashMap<>();
        private SnapshotDto latestSnapshot;
    }

    private static final class TrackedCommand {
        private final CommandDto command;
        private final CommandResultDto declaredResult;
        private final RobotTelemetryDto telemetryBeforeCommand;
        private ReconciliationStatus status = ReconciliationStatus.PENDING;
        private Long observedTick;
        private List<ReconciliationDiscrepancy> discrepancies = List.of();

        TrackedCommand(CommandDto command, CommandResultDto declaredResult, RobotTelemetryDto telemetryBeforeCommand) {
            this.command = command;
            this.declaredResult = declaredResult;
            this.telemetryBeforeCommand = telemetryBeforeCommand;
        }

        ReconciliationReportDto toReportDto() {
            return new ReconciliationReportDto(
                    command.commandId(), command.runId(), command.robotId(),
                    declaredResult.status(), status, observedTick, discrepancies
            );
        }
    }
}
