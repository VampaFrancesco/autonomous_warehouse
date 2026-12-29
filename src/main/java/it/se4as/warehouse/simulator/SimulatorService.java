package it.se4as.warehouse.simulator;

import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Edge;
import it.se4as.warehouse.components.Robot;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.PositionDto;
import it.se4as.warehouse.protocol.Protocol.RejectionReason;
import it.se4as.warehouse.protocol.Protocol.RobotStatus;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.protocol.Protocol.SimulationEventDto;
import it.se4as.warehouse.protocol.Protocol.SimulationEventType;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import it.se4as.warehouse.protocol.ProtocolValidator;
import it.se4as.warehouse.protocol.ProtocolValidator.CommandValidation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    public SnapshotDto setBlockedCells(Set<Cell> blockedCells) {
        SimulationRunState run = activeRun();
        run.writeLock().lock();
        try {
            run.setBlockedCells(blockedCells);
            return run.toSnapshotDto();
        } finally {
            run.writeLock().unlock();
        }
    }

    public Set<Cell> blockedCells() {
        SimulationRunState run = activeRun();
        run.readLock().lock();
        try {
            return run.blockedCells();
        } finally {
            run.readLock().unlock();
        }
    }

    public SnapshotDto setBlockedEdges(Set<Edge> blockedEdges) {
        SimulationRunState run = activeRun();
        run.writeLock().lock();
        try {
            run.setDynamicBlockedEdges(blockedEdges);
            return run.toSnapshotDto();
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
            // Idempotenza prima di qualsiasi controllo di conflitto o stato del tick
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

    public void scheduleCellClosure(long atTick, Cell cell) {
        scheduleEvent(new SimulationEventDto(SimulationEventType.CELL_CLOSURE, atTick, cell, null, null, null));
    }

    public void scheduleStationClosure(long atTick, String stationId) {
        scheduleEvent(new SimulationEventDto(SimulationEventType.STATION_CLOSURE, atTick, null, stationId, null, null));
    }

    public synchronized void scheduleEvent(SimulationEventDto event) {
        SimulationRunState run = activeRun();
        run.writeLock().lock();
        try {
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
            run.scheduledEvents.computeIfAbsent(event.tick(), ignored -> new ArrayList<>()).add(event);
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
        if (run.unavailableTelemetry.contains(command.robotId())) {
            return CommandResultDto.rejected(command, run.tick(), RejectionReason.EXECUTION_REJECTED,
                    "Telemetria del robot indisponibile");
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
        private final Set<Edge> staticBlockedEdges;
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        private final Map<String, MutableRobotState> robots = new LinkedHashMap<>();
        private final ConcurrentHashMap<String, CommandResultDto> idempotencyStore = new ConcurrentHashMap<>();

        private final Set<Cell> blockedCells = new HashSet<>();
        private final Set<Edge> dynamicBlockedEdges = new HashSet<>();

        private Map<String, Cell> tickStartPositions = Map.of();
        private Map<Cell, String> tickStartOccupants = Map.of();
        private final Map<Cell, String> reservedTargetCells = new HashMap<>();
        private final Map<Edge, String> requestedMoves = new HashMap<>();
        private final Map<Edge, String> executedMoves = new HashMap<>();
        private final Set<String> movedRobotsThisTick = new HashSet<>();
        private final Map<Long, List<SimulationEventDto>> scheduledEvents = new HashMap<>();
        private final Set<String> unavailableStations = new HashSet<>();
        private final Set<String> unavailableTelemetry = new HashSet<>();

        private long tick = 0L;
        private long mapVersion = 1L;
        private long sequence = 1L;
        private long latestPlanVersion = 0L;

        SimulationRunState(String runId, Scenario scenario) {
            this.runId = runId;
            this.scenario = scenario;
            this.staticBlockedEdges = expandUndirected(scenario.getBlockedEdges());
            for (Robot robot : scenario.getRobots()) {
                this.robots.put(
                        robot.id(),
                        new MutableRobotState(robot.id(), PositionDto.fromCell(robot.cell()),
                                scenario.getCapacity(), RobotStatus.IDLE)
                );
            }
            resetTickTracking();
        }

        public String runId() { return runId; }
        public Scenario scenario() { return scenario; }
        public long tick() { return tick; }
        public long mapVersion() { return mapVersion; }
        public long sequence() { return sequence; }
        public long latestPlanVersion() { return latestPlanVersion; }
        public MutableRobotState robot(String robotId) { return robots.get(robotId); }
        public Map<String, Cell> tickStartPositions() { return tickStartPositions; }
        public Set<Cell> blockedCells() { return Set.copyOf(blockedCells); }

        boolean isBlockedCell(Cell cell) {
            return blockedCells.contains(cell);
        }

        boolean isStationUnavailable(String stationId) {
            return unavailableStations.contains(stationId);
        }

        boolean isBlockedEdge(Cell from, Cell to) {
            Edge step = new Edge(from, to);
            return staticBlockedEdges.contains(step) || dynamicBlockedEdges.contains(step);
        }

        boolean isOccupiedAtTickStartByOther(String robotId, Cell cell) {
            String occupant = tickStartOccupants.get(cell);
            return occupant != null && !occupant.equals(robotId);
        }

        boolean isTargetReservedByOther(String robotId, Cell cell) {
            String reserver = reservedTargetCells.get(cell);
            return reserver != null && !reserver.equals(robotId);
        }

        boolean isOppositeMoveRequestedOrExecuted(String robotId, Cell from, Cell to) {
            Edge opposite = new Edge(to, from);
            String requestedBy = requestedMoves.get(opposite);
            if (requestedBy != null && !requestedBy.equals(robotId)) {
                return true;
            }
            String executedBy = executedMoves.get(opposite);
            return executedBy != null && !executedBy.equals(robotId);
        }

        boolean hasMovedThisTick(String robotId) {
            return movedRobotsThisTick.contains(robotId);
        }

        void recordMoveAttempt(String robotId, Cell from, Cell to) {
            requestedMoves.putIfAbsent(new Edge(from, to), robotId);
        }

        void recordExecutedMove(String robotId, Cell from, Cell to) {
            Edge move = new Edge(from, to);
            requestedMoves.put(move, robotId);
            executedMoves.put(move, robotId);
            reservedTargetCells.put(to, robotId);
            movedRobotsThisTick.add(robotId);
        }

        void setBlockedCells(Set<Cell> cells) {
            Set<Cell> next = cells == null ? Set.of() : Set.copyOf(cells);
            if (!blockedCells.equals(next)) {
                blockedCells.clear();
                blockedCells.addAll(next);
                mapVersion++;
                sequence++;
            }
        }

        void setDynamicBlockedEdges(Set<Edge> edges) {
            Set<Edge> next = edges == null ? Set.of() : expandUndirected(edges);
            if (!dynamicBlockedEdges.equals(next)) {
                dynamicBlockedEdges.clear();
                dynamicBlockedEdges.addAll(next);
                mapVersion++;
                sequence++;
            }
        }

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
            // Il planner deve decidere sulle condizioni aggiornate del tick.
            applyScheduledEvents();
            for (MutableRobotState robot : robots.values()) {
                robot.finishPicking(tick);
            }
            resetTickTracking();
        }

        private void applyScheduledEvents() {
            List<SimulationEventDto> events = scheduledEvents.remove(tick);
            if (events == null) {
                return;
            }
            Set<Cell> cells = new HashSet<>(blockedCells);
            Set<String> stations = new HashSet<>(unavailableStations);
            for (SimulationEventDto event : events) {
                switch (event.type()) {
                    case CELL_CLOSURE -> cells.add(event.cell());
                    case STATION_CLOSURE -> stations.add(event.stationId());
                    case BATTERY_CHANGE -> robot(event.robotId()).setEnergy(event.energy());
                    case TELEMETRY_LOSS -> unavailableTelemetry.add(event.robotId());
                    case TELEMETRY_RESTORE -> unavailableTelemetry.remove(event.robotId());
                }
            }
            setBlockedCells(cells);
            if (unavailableStations.addAll(stations)) {
                mapVersion++;
                sequence++;
            }
        }

        private void resetTickTracking() {
            Map<String, Cell> positions = new LinkedHashMap<>();
            Map<Cell, String> occupants = new HashMap<>();
            for (MutableRobotState robot : robots.values()) {
                Cell cell = robot.position().toCell();
                positions.put(robot.robotId(), cell);
                occupants.put(cell, robot.robotId());
            }
            this.tickStartPositions = Collections.unmodifiableMap(positions);
            this.tickStartOccupants = Collections.unmodifiableMap(occupants);
            this.reservedTargetCells.clear();
            this.requestedMoves.clear();
            this.executedMoves.clear();
            this.movedRobotsThisTick.clear();
        }

        CommandResultDto findCommandResult(String commandId) {
            return idempotencyStore.get(commandId);
        }

        void recordCommandResult(String commandId, CommandResultDto result) {
            idempotencyStore.putIfAbsent(commandId, result);
        }

        SnapshotDto toSnapshotDto() {
            List<RobotTelemetryDto> telemetry = new ArrayList<>(robots.size());
            Map<String, Cell> unavailablePositions = new LinkedHashMap<>();
            for (MutableRobotState robot : robots.values()) {
                if (unavailableTelemetry.contains(robot.robotId())) {
                    // Durante l'interruzione il robot resta fermo e continua a occupare la sua cella.
                    unavailablePositions.put(robot.robotId(), robot.position().toCell());
                } else {
                    telemetry.add(robot.toTelemetryDto());
                }
            }
            return new SnapshotDto(runId, tick, mapVersion, sequence,
                    telemetry, blockedCells(), unavailableStations, dynamicBlockedEdges, unavailablePositions);
        }

        private static Set<Edge> expandUndirected(Iterable<Edge> edges) {
            Set<Edge> expanded = new HashSet<>();
            for (Edge edge : edges) {
                if (edge != null && edge.first() != null && edge.second() != null) {
                    expanded.add(edge);
                    expanded.add(new Edge(edge.second(), edge.first()));
                }
            }
            return Set.copyOf(expanded);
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
