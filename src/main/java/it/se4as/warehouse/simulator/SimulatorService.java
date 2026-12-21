package it.se4as.warehouse.simulator;

import it.se4as.warehouse.components.Robot;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.PositionDto;
import it.se4as.warehouse.protocol.Protocol.RejectionReason;
import it.se4as.warehouse.protocol.Protocol.RobotStatus;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import it.se4as.warehouse.protocol.ProtocolValidator;
import it.se4as.warehouse.protocol.ProtocolValidator.CommandValidation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;

@Service
@Profile("!coordinator")
public class SimulatorService {

    public static final String DEFAULT_RUN_ID = "run-1";

    private final Scenario scenario;
    private final ProtocolValidator validator;
    private final CommandExecutor commandExecutor;
    private final ConcurrentHashMap<String, SimulationRunState> runs = new ConcurrentHashMap<>();
    private final AtomicReference<String> activeRunId = new AtomicReference<>();

    @Autowired
    public SimulatorService(Scenario scenario,
                            ProtocolValidator validator,
                            ObjectProvider<CommandExecutor> executorProvider) {
        this(scenario, validator, executorProvider.getIfAvailable(CommandExecutor::defaultExecutor));
    }

    public SimulatorService(Scenario scenario,
                            ProtocolValidator validator,
                            CommandExecutor commandExecutor) {
        this.scenario = scenario;
        this.validator = validator;
        this.commandExecutor = commandExecutor;
        reset(DEFAULT_RUN_ID);
    }

    public record CommandSubmissionOutcome(CommandResultDto result, boolean replayed) {
    }

    @FunctionalInterface
    public interface TickAction {
        void advance(SnapshotDto snapshot, long planVersion, Function<CommandDto, CommandResultDto> execute);
    }

    public String activeRunId() {
        return activeRunId.get();
    }

    public SnapshotDto currentSnapshot() {
        SimulationRunState run = activeRun();
        run.readLock().lock();
        try {
            return run.toSnapshotDto();
        } finally {
            run.readLock().unlock();
        }
    }

    public SnapshotDto advanceTick() {
        return advanceTick((snapshot, version, execute) -> {});
    }

    public synchronized SnapshotDto advanceTick(TickAction tickAction) {
        SimulationRunState run = activeRun();
        run.writeLock().lock();
        try {
            run.advanceTick();
            tickAction.advance(run.toSnapshotDto(), run.latestPlanVersion(), command -> submitCommand(command).result());
            return run.toSnapshotDto();
        } finally {
            run.writeLock().unlock();
        }
    }

    public void setLatestPlanVersion(long planVersion) {
        if (planVersion < 0) {
            throw new IllegalArgumentException("planVersion non può essere negativo");
        }
        SimulationRunState run = activeRun();
        run.writeLock().lock();
        try {
            run.updateLatestPlanVersion(planVersion);
        } finally {
            run.writeLock().unlock();
        }
    }

    public SnapshotDto reset(String requestedRunId) {
        return reset(requestedRunId, runId -> {});
    }

    public synchronized SnapshotDto reset(String requestedRunId, Consumer<String> clearRun) {
        String runId = (requestedRunId == null || requestedRunId.isBlank())
                ? DEFAULT_RUN_ID
                : requestedRunId.trim();
        SimulationRunState fresh = new SimulationRunState(runId, scenario);
        clearRun.accept(runId);
        runs.put(runId, fresh);
        activeRunId.set(runId);
        return fresh.toSnapshotDto();
    }

    public synchronized CommandSubmissionOutcome submitCommand(CommandDto command) {
        SimulationRunState run = activeRun();

        CommandValidation validation = validator.validateCommand(command);
        if (!validation.valid()) {
            CommandResultDto rejected = CommandResultDto.rejected(
                    command, readCurrentTick(run), validation.primaryReason(), validation.joinedErrors()
            );
            return new CommandSubmissionOutcome(rejected, false);
        }

        if (!run.runId().equals(command.runId())) {
            CommandResultDto rejected = CommandResultDto.rejected(
                    command, readCurrentTick(run), RejectionReason.RUN_ID_MISMATCH,
                    "runId incoerente: atteso " + run.runId() + ", ricevuto " + command.runId()
            );
            return new CommandSubmissionOutcome(rejected, false);
        }

        run.writeLock().lock();
        try {
            CommandResultDto existing = run.findCommandResult(command.commandId());
            if (existing != null) {
                return new CommandSubmissionOutcome(existing, true);
            }

            CommandResultDto result = evaluateAndExecute(run, command);
            run.recordCommandResult(command.commandId(), result);
            return new CommandSubmissionOutcome(result, false);
        } finally {
            run.writeLock().unlock();
        }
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

        CommandResultDto result = commandExecutor.execute(run, command);
        if (result.status() == CommandStatus.EXECUTED || result.status() == CommandStatus.ACCEPTED) {
            run.updateLatestPlanVersion(command.planVersion());
        }
        return result;
    }

    private SimulationRunState activeRun() {
        return runs.get(activeRunId.get());
    }

    private long readCurrentTick(SimulationRunState run) {
        run.readLock().lock();
        try {
            return run.tick();
        } finally {
            run.readLock().unlock();
        }
    }

    public static final class SimulationRunState {
        private final String runId;
        private final Scenario scenario;
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        private final Map<String, MutableRobotState> robots = new LinkedHashMap<>();
        private final ConcurrentHashMap<String, CommandResultDto> idempotencyStore = new ConcurrentHashMap<>();

        private long tick = 0L;
        private long mapVersion = 1L;
        private long sequence = 1L;
        private long latestPlanVersion = 0L;

        SimulationRunState(String runId, Scenario scenario) {
            this.runId = runId;
            this.scenario = scenario;
            for (Robot robot : scenario.getRobots()) {
                this.robots.put(
                        robot.id(),
                        new MutableRobotState(robot.id(), PositionDto.fromCell(robot.cell()),
                                scenario.getCapacity(), RobotStatus.IDLE)
                );
            }
        }

        public String runId() { return runId; }
        public Scenario scenario() { return scenario; }
        public long tick() { return tick; }
        public long mapVersion() { return mapVersion; }
        public long sequence() { return sequence; }
        public long latestPlanVersion() { return latestPlanVersion; }
        public MutableRobotState robot(String robotId) { return robots.get(robotId); }

        boolean isContainerCarried(String container) {
            return robots.values().stream().anyMatch(robot -> container.equals(robot.load()));
        }

        boolean isPickingAt(PositionDto position) {
            return robots.values().stream().anyMatch(robot -> robot.status() == RobotStatus.PICKING
                    && position.equals(robot.position()));
        }

        Lock readLock() { return lock.readLock(); }
        Lock writeLock() { return lock.writeLock(); }

        void updateLatestPlanVersion(long planVersion) {
            if (planVersion > this.latestPlanVersion) {
                this.latestPlanVersion = planVersion;
            }
        }

        void advanceTick() {
            this.tick++;
            this.sequence++;
            for (MutableRobotState robot : robots.values()) {
                robot.finishPicking(tick);
            }
        }

        CommandResultDto findCommandResult(String commandId) {
            return idempotencyStore.get(commandId);
        }

        void recordCommandResult(String commandId, CommandResultDto result) {
            idempotencyStore.putIfAbsent(commandId, result);
        }

        SnapshotDto toSnapshotDto() {
            List<RobotTelemetryDto> telemetry = new ArrayList<>(robots.size());
            for (MutableRobotState robot : robots.values()) {
                telemetry.add(robot.toTelemetryDto());
            }
            return new SnapshotDto(runId, tick, mapVersion, sequence, telemetry);
        }
    }

    public static final class MutableRobotState {
        private final String robotId;
        private PositionDto position;
        private int energy;
        private RobotStatus status;
        private String load;
        private CommandResultDto lastResult;
        private long pickingUntilTick;

        MutableRobotState(String robotId, PositionDto position, int energy, RobotStatus status) {
            this.robotId = robotId;
            this.position = position;
            this.energy = energy;
            this.status = status;
        }

        public String robotId() { return robotId; }
        public PositionDto position() { return position; }
        public void setPosition(PositionDto position) { this.position = position; }
        public int energy() { return energy; }
        public void setEnergy(int energy) { this.energy = energy; }
        public RobotStatus status() { return status; }
        public void setStatus(RobotStatus status) { this.status = status; }
        public String load() { return load; }
        public void setLoad(String load) { this.load = load; }
        public CommandResultDto lastResult() { return lastResult; }
        public void setLastResult(CommandResultDto lastResult) { this.lastResult = lastResult; }

        void startPicking(long untilTick) {
            pickingUntilTick = untilTick;
            status = RobotStatus.PICKING;
        }

        void finishPicking(long tick) {
            if (status == RobotStatus.PICKING && tick >= pickingUntilTick) {
                status = RobotStatus.CARRYING;
            }
        }

        RobotTelemetryDto toTelemetryDto() {
            return new RobotTelemetryDto(robotId, position, energy, status, load, lastResult);
        }
    }
}
