package it.se4as.warehouse.simulator;

import it.se4as.warehouse.model.Cell;
import it.se4as.warehouse.model.Edge;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.PositionDto;
import it.se4as.warehouse.model.Protocol.RobotStatus;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.model.Protocol.SimulationEventDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import it.se4as.warehouse.model.Robot;
import it.se4as.warehouse.model.Scenario;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class SimulationRunState {
    private final String runId;
    private final Scenario scenario;
    private final Set<Edge> staticBlockedEdges;
    private final Map<String, MutableRobotState> robots = new LinkedHashMap<>();
    private final Map<String, CommandResultDto> idempotencyStore = new HashMap<>();

    private final Set<Cell> blockedCells = new HashSet<>();
    private final Set<Edge> dynamicBlockedEdges = new HashSet<>();

    private Map<Cell, String> tickStartOccupants = Map.of();
    private final Map<Cell, String> reservedTargetCells = new HashMap<>();
    private final Map<Edge, String> requestedMoves = new HashMap<>();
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
        this.staticBlockedEdges = Edge.bothDirections(scenario.getBlockedEdges());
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
        return requestedBy != null && !requestedBy.equals(robotId);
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
        Set<Edge> next = edges == null ? Set.of() : Edge.bothDirections(edges);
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


    void updateLatestPlanVersion(long planVersion) {
        if (planVersion > this.latestPlanVersion) {
            this.latestPlanVersion = planVersion;
        }
    }

    void schedule(SimulationEventDto event) {
        scheduledEvents.computeIfAbsent(event.tick(), ignored -> new ArrayList<>()).add(event);
    }

    boolean isOffline(String robotId) {
        return unavailableTelemetry.contains(robotId);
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
        Map<Cell, String> occupants = new HashMap<>();
        for (MutableRobotState robot : robots.values()) {
            Cell cell = robot.position().toCell();
            occupants.put(cell, robot.robotId());
        }
        this.tickStartOccupants = Collections.unmodifiableMap(occupants);
        this.reservedTargetCells.clear();
        this.requestedMoves.clear();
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
}
