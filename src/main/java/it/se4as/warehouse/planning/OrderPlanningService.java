package it.se4as.warehouse.planning;

import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Depot;
import it.se4as.warehouse.components.Edge;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.components.Station;
import it.se4as.warehouse.coordinator.CoordinatorService;
import it.se4as.warehouse.orders.OrderModels.MissionDto;
import it.se4as.warehouse.orders.OrderModels.MissionStatus;
import it.se4as.warehouse.orders.OrderModels.OrderDto;
import it.se4as.warehouse.orders.OrderModels.OrderPriority;
import it.se4as.warehouse.orders.OrderModels.OrderRequest;
import it.se4as.warehouse.orders.OrderModels.OrderStatus;
import it.se4as.warehouse.orders.OrderModels.OrderSubmissionResponse;
import it.se4as.warehouse.orders.OrderModels.PlanRequest;
import it.se4as.warehouse.orders.OrderModels.PlanResponse;
import it.se4as.warehouse.planning.EnergyEstimator.EnergyEstimate;
import it.se4as.warehouse.planning.MissionExecution.StepProposal;
import it.se4as.warehouse.planning.MovementArbitrator.ArbitratedCommand;
import it.se4as.warehouse.planning.MovementArbitrator.ArbitrationResult;
import it.se4as.warehouse.protocol.Protocol.CommandAction;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.PositionDto;
import it.se4as.warehouse.protocol.Protocol.RobotStatus;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import it.se4as.warehouse.protocol.ProtocolExceptionHandler.ProtocolException;
import it.se4as.warehouse.protocol.ProtocolValidator;
import it.se4as.warehouse.routing.GridRouter;
import it.se4as.warehouse.routing.GridRouter.MapConstraints;
import it.se4as.warehouse.simulator.SimulatorService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;

@Service
@Profile("!simulator")
public class OrderPlanningService {

    public static final long STARVATION_THRESHOLD_TICKS = 12L;
    private static final int RECOVERY_WAIT_TICKS = 3;

    private final Scenario scenario;
    private final Map<String, Depot> depotsByContainer;
    private final EnergyEstimator energyEstimator;
    private final CoordinatorService coordinatorService;
    private final ProtocolValidator protocolValidator;
    private final MovementArbitrator movementArbitrator;
    private final ConcurrentHashMap<String, RunPlanningState> runs = new ConcurrentHashMap<>();
    private final GridRouter gridRouter;

    @Autowired
    public OrderPlanningService(Scenario scenario,
                                EnergyEstimator energyEstimator,
                                CoordinatorService coordinatorService,
                                ProtocolValidator protocolValidator,
                                MovementArbitrator movementArbitrator, GridRouter gridRouter) {
        this.scenario = scenario;
        this.energyEstimator = energyEstimator;
        this.coordinatorService = coordinatorService;
        this.protocolValidator = protocolValidator;
        this.movementArbitrator = movementArbitrator;

        Map<String, Depot> index = new LinkedHashMap<>();
        for (Depot depot : scenario.getDepots()) {
            index.put(depot.container(), depot);
        }
        this.depotsByContainer = Map.copyOf(index);
        this.gridRouter = gridRouter;
    }

    public OrderPlanningService(Scenario scenario,
                                EnergyEstimator energyEstimator,
                                CoordinatorService coordinatorService,
                                ProtocolValidator protocolValidator,
                                MovementArbitrator movementArbitrator) {
        this(scenario, energyEstimator, coordinatorService, protocolValidator,
                movementArbitrator, new GridRouter(scenario));
    }

    public OrderPlanningService(Scenario scenario,
                                EnergyEstimator energyEstimator,
                                CoordinatorService coordinatorService,
                                ProtocolValidator protocolValidator) {
        this(scenario, energyEstimator, coordinatorService, protocolValidator,
                new MovementArbitrator(scenario));
    }

    public OrderSubmissionResponse submitOrder(OrderRequest request) {
        validateOrderRequest(request);
        String runId = resolveRunId(request.runId());
        RunPlanningState state = runs.computeIfAbsent(runId, id -> new RunPlanningState());

        state.lock.writeLock().lock();
        try {
            OrderDto existing = state.orders.get(request.orderId());
            if (existing != null) {
                verifyIdempotentPayload(existing, request);
                MissionDto existingMission = existing.missionId() == null ? null : state.missions.get(existing.missionId());
                return new OrderSubmissionResponse(existing, existingMission, true);
            }

            long arrivalTick = request.arrivalTick() != null ? request.arrivalTick() : currentTickOrZero(runId);
            OrderDto created = new OrderDto(
                    runId,
                    request.orderId(),
                    request.containerId(),
                    request.priority(),
                    request.deadline(),
                    arrivalTick,
                    OrderStatus.QUEUED,
                    null
            );
            state.orders.put(created.orderId(), created);
            return new OrderSubmissionResponse(created, null, false);
        } finally {
            state.lock.writeLock().unlock();
        }
    }

    public List<OrderDto> prioritizedQueue(String requestedRunId, Long requestedTick) {
        String runId = resolveRunId(requestedRunId);
        RunPlanningState state = runs.get(runId);
        if (state == null) {
            return List.of();
        }
        long tick = requestedTick != null ? requestedTick : currentTickOrZero(runId);
        if (tick < 0) {
            throw ProtocolException.badRequest("INVALID_TICK", "currentTick non può essere negativo", List.of());
        }

        state.lock.readLock().lock();
        try {
            return state.orders.values().stream()
                    .filter(order -> order.status() == OrderStatus.QUEUED)
                    .sorted(orderComparatorAt(tick))
                    .toList();
        } finally {
            state.lock.readLock().unlock();
        }
    }

    public OrderSubmissionResponse getOrder(String requestedRunId, String orderId) {
        String runId = resolveRunId(requestedRunId);
        RunPlanningState state = runs.get(runId);
        if (state == null) {
            throw ProtocolException.notFound("ORDER_NOT_FOUND", "Ordine " + orderId + " non trovato nella run " + runId);
        }
        state.lock.readLock().lock();
        try {
            OrderDto order = state.orders.get(orderId);
            if (order == null) {
                throw ProtocolException.notFound("ORDER_NOT_FOUND", "Ordine " + orderId + " non trovato nella run " + runId);
            }
            MissionDto mission = order.missionId() == null ? null : state.missions.get(order.missionId());
            return new OrderSubmissionResponse(order, mission, false);
        } finally {
            state.lock.readLock().unlock();
        }
    }

    public List<MissionDto> missions(String requestedRunId) {
        String runId = resolveRunId(requestedRunId);
        RunPlanningState state = runs.get(runId);
        if (state == null) {
            return List.of();
        }
        state.lock.readLock().lock();
        try {
            return List.copyOf(state.missions.values());
        } finally {
            state.lock.readLock().unlock();
        }
    }

    public Map<String, Integer> waitTicks(String requestedRunId) {
        String runId = resolveRunId(requestedRunId);
        RunPlanningState state = runs.get(runId);
        if (state == null) {
            return Map.of();
        }
        state.lock.readLock().lock();
        try {
            return Map.copyOf(state.robotWaitTicks);
        } finally {
            state.lock.readLock().unlock();
        }
    }

    public int waitTicks(String requestedRunId, String robotId) {
        return waitTicks(requestedRunId).getOrDefault(robotId, 0);
    }

    public void setConstraints(String requestedRunId, MapConstraints constraints) {
        String runId = resolveRunId(requestedRunId);
        RunPlanningState state = runs.computeIfAbsent(runId, id -> new RunPlanningState());
        state.lock.writeLock().lock();
        try {
            // I vincoli dello snapshot si rinnovano a ogni tick, quelli della richiesta restano nella run.
            state.constraints = constraints == null ? MapConstraints.NONE : constraints;
        } finally {
            state.lock.writeLock().unlock();
        }
    }

    public MapConstraints constraints(String requestedRunId) {
        String runId = resolveRunId(requestedRunId);
        RunPlanningState state = runs.get(runId);
        if (state == null) {
            return MapConstraints.NONE;
        }
        state.lock.readLock().lock();
        try {
            return state.constraints;
        } finally {
            state.lock.readLock().unlock();
        }
    }

    public PlanResponse planForRun(PlanRequest request) {
        return planForRun(request, null);
    }

    public PlanResponse planForRun(PlanRequest request, SnapshotDto localSnapshot) {
        String runId = resolveRunId(request != null ? request.runId() : null);
        MapConstraints constraints = request != null ? request.toConstraints() : MapConstraints.NONE;
        boolean dispatch = request != null && request.dispatchCommands();

        SnapshotDto snapshot = localSnapshot != null && runId.equals(localSnapshot.runId())
                ? localSnapshot : resolveSnapshotForRun(runId);
        PlanResponse plan = planAssignments(snapshot, constraints);

        if (dispatch) {
            for (MissionDto mission : plan.newlyAssigned()) {
                coordinatorService.dispatchCommand(mission.initialCommand());
            }
        }
        return plan;
    }

    public PlanResponse planAssignments(SnapshotDto snapshot) {
        return planAssignments(snapshot, MapConstraints.NONE);
    }

    public PlanResponse planAssignments(SnapshotDto snapshot, MapConstraints constraints) {
        List<String> snapshotErrors = protocolValidator.validateSnapshot(snapshot);
        if (!snapshotErrors.isEmpty()) {
            throw ProtocolException.badRequest("MALFORMED_SNAPSHOT", "Snapshot malformato per pianificazione", snapshotErrors);
        }

        MapConstraints effectiveConstraints = snapshotConstraints(snapshot, constraints);
        String runId = snapshot.runId();
        long currentTick = snapshot.tick();
        RunPlanningState state = runs.computeIfAbsent(runId, id -> new RunPlanningState());

        state.lock.writeLock().lock();
        try {
            state.constraints = constraints == null ? MapConstraints.NONE : constraints;
            Set<String> busyRobots = new HashSet<>();
            Set<String> busyStations = new HashSet<>();
            Set<String> reservedContainers = new HashSet<>();

            for (MissionDto mission : state.missions.values()) {
                if (mission.status().isActive()) {
                    busyRobots.add(mission.robotId());
                    busyStations.add(mission.stationId());
                    reservedContainers.add(mission.containerId());
                }
            }
            for (RobotTelemetryDto robot : snapshot.robots()) {
                if (robot.load() != null) {
                    reservedContainers.add(robot.load());
                }
            }

            List<OrderDto> candidates = state.orders.values().stream()
                    .filter(order -> order.status() == OrderStatus.QUEUED)
                    .sorted(orderComparatorAt(currentTick))
                    .toList();

            List<MissionDto> newlyAssigned = new ArrayList<>();
            for (OrderDto order : candidates) {
                if (reservedContainers.contains(order.containerId())) {
                    continue;
                }
                Depot depot = depotsByContainer.get(order.containerId());
                if (depot == null) {
                    continue;
                }

                Optional<AssignmentCandidate> best = selectBestPair(
                        snapshot, depot, busyRobots, busyStations, effectiveConstraints
                );
                if (best.isEmpty()) {
                    continue;
                }

                AssignmentCandidate chosen = best.get();
                long nextPlanVersion = ++state.planVersion;
                String missionId = "M-" + order.orderId();
                CommandDto initialCommand = new CommandDto(
                        runId,
                        chosen.robotId(),
                        "cmd-assign-" + missionId + "-v" + nextPlanVersion,
                        nextPlanVersion,
                        currentTick,
                        CommandAction.ASSIGN_MISSION,
                        missionId,
                        PositionDto.fromCell(depot.cell())
                );

                MissionDto mission = new MissionDto(
                        missionId,
                        runId,
                        order.orderId(),
                        order.containerId(),
                        chosen.robotId(),
                        chosen.stationId(),
                        depot.id(),
                        MissionStatus.ASSIGNED,
                        nextPlanVersion,
                        currentTick,
                        chosen.estimate().estimatedDeliverySteps(),
                        chosen.estimate().requiredEnergy(),
                        chosen.estimate().pickupPath(),
                        chosen.estimate().deliveryPath(),
                        initialCommand,
                        List.of()
                );

                state.missions.put(missionId, mission);
                state.orders.put(order.orderId(), order.withStatus(OrderStatus.ASSIGNED, missionId));
                busyRobots.add(chosen.robotId());
                busyStations.add(chosen.stationId());
                reservedContainers.add(order.containerId());
                newlyAssigned.add(mission);
            }

            List<OrderDto> remaining = state.orders.values().stream()
                    .filter(order -> order.status() == OrderStatus.QUEUED)
                    .sorted(orderComparatorAt(currentTick))
                    .toList();

            return new PlanResponse(runId, currentTick, state.planVersion, newlyAssigned, remaining);
        } finally {
            state.lock.writeLock().unlock();
        }
    }

    public void advanceMissions(SnapshotDto snapshot, long simulatorPlanVersion,
                                Function<CommandDto, CommandResultDto> execute) {
        advanceMissions(snapshot, simulatorPlanVersion, null, execute);
    }

    public void advanceMissions(SnapshotDto snapshot, long simulatorPlanVersion, MapConstraints overrideConstraints,
                                Function<CommandDto, CommandResultDto> execute) {

        RunPlanningState state = runs.get(snapshot.runId());
        if (state == null) {
            return;
        }

        state.lock.writeLock().lock();
        try {
            if (snapshot.tick() < state.executionTick) {
                return;
            }
            if (snapshot.tick() > state.executionTick) {
                state.executionTick = snapshot.tick();
                state.processedMissions.clear();
                state.tickReservedCells.clear();
            }

            MapConstraints effectiveConstraints = snapshotConstraints(snapshot,
                    overrideConstraints != null ? overrideConstraints : state.constraints);
            Map<String, RobotTelemetryDto> robots = snapshot.robotsById();
            Set<Cell> occupied = new HashSet<>();
            robots.values().forEach(robot -> occupied.add(robot.position().toCell()));
            long planVersion = Math.max(state.planVersion, simulatorPlanVersion);

            List<CommandDto> proposals = new ArrayList<>();
            Map<String, StepProposal> proposalByRobot = new HashMap<>();

            for (var entry : state.missions.entrySet()) {
                MissionDto mission = entry.getValue();
                if (!mission.status().isActive() || state.processedMissions.contains(mission.missionId())) {
                    continue;
                }
                StepProposal proposal = prepareMissionStep(state, mission, robots.get(mission.robotId()),
                        snapshot.tick(), planVersion, effectiveConstraints, occupied);
                if (proposal.command() == null) {
                    entry.setValue(proposal.mission());
                    state.processedMissions.add(mission.missionId());
                } else {
                    proposals.add(proposal.command());
                    proposalByRobot.put(mission.robotId(), proposal);
                }
            }

            if (proposals.isEmpty()) {
                return;
            }

            ArbitrationResult arbitration = movementArbitrator.arbitrate(
                    snapshot, proposals, state.robotWaitTicks, effectiveConstraints, state.tickReservedCells
            );

            for (ArbitratedCommand decision : arbitration.decisions()) {
                StepProposal proposal = proposalByRobot.get(decision.robotId());
                if (proposal == null) {
                    continue;
                }
                CommandDto cmd = decision.resolvedCommand();
                CommandResultDto result = execute.apply(cmd);

                MissionDto mission = proposal.mission();
                if (cmd.action() == CommandAction.WAIT) {
                    state.robotWaitTicks.merge(decision.robotId(), 1, Integer::sum);
                } else if (result.status() == CommandStatus.EXECUTED) {
                    Set<Cell> retreat = state.retreats.get(mission.missionId());
                    if (cmd.action() == CommandAction.MOVE && cmd.destination() != null) {
                        state.tickReservedCells.add(cmd.destination().toCell());
                        if (retreat != null) {
                            retreat.add(proposal.currentCell());
                        }
                    }
                    if (retreat == null) {
                        // L'arretramento è parte del recupero e mantiene la priorità maturata.
                        state.robotWaitTicks.put(decision.robotId(), 0);
                    }
                    mission = MissionExecution.applyOutcome(mission, cmd, result, snapshot.tick(), proposal.currentCell());
                } else if (cmd.action() == CommandAction.MOVE) {
                    state.robotWaitTicks.merge(decision.robotId(), 1, Integer::sum);
                }

                state.missions.put(mission.missionId(), mission);
                state.processedMissions.add(mission.missionId());
                if (mission.status() == MissionStatus.COMPLETED) {
                    OrderDto order = state.orders.get(mission.orderId());
                    if (order != null) {
                        state.orders.put(order.orderId(), order.withStatus(OrderStatus.COMPLETED, mission.missionId()));
                    }
                }
            }
        } finally {
            state.lock.writeLock().unlock();
        }
    }

    private static MapConstraints snapshotConstraints(SnapshotDto snapshot, MapConstraints constraints) {
        MapConstraints base = constraints == null ? MapConstraints.NONE : constraints;
        Set<Cell> blocked = new HashSet<>(base.blockedCells());
        blocked.addAll(snapshot.blockedCells());
        blocked.addAll(snapshot.unavailableRobotPositions().values());
        Set<Edge> edges = new HashSet<>(base.blockedEdges());
        edges.addAll(snapshot.blockedEdges());
        Set<String> stations = new HashSet<>(base.unavailableStations());
        stations.addAll(snapshot.unavailableStations());
        return new MapConstraints(blocked, edges, stations);
    }

    private StepProposal prepareMissionStep(RunPlanningState state, MissionDto mission, RobotTelemetryDto robot,
                                            long tick, long planVersion, MapConstraints constraints,
                                            Set<Cell> occupied) {
        if (robot == null || robot.status() == RobotStatus.ERROR) {
            return new StepProposal(mission, null, null);
        }

        Cell current = robot.position().toCell();
        Suspension suspended = state.suspensions.get(mission.missionId());
        if (suspended != null) {
            // Rivalutiamo il percorso quando cambiano le condizioni di viaggio.
            if (suspended.matches(constraints, occupied, robot)) {
                return new StepProposal(mission, null, current);
            }
            state.suspensions.remove(mission.missionId());
            state.retreats.remove(mission.missionId());
            mission = mission.withProgress(suspended.phase(), mission.events());
        }

        if ((mission.status() == MissionStatus.ASSIGNED || mission.status() == MissionStatus.TO_DEPOT
                || mission.status() == MissionStatus.TO_STATION)
                && constraints.unavailableStations().contains(mission.stationId())) {
            return suspend(state, mission, robot, constraints, occupied);
        }

        StepProposal step = MissionExecution.prepareStep(mission, robot, tick, planVersion);
        List<Cell> path = MissionExecution.currentPath(mission);
        if (path.isEmpty() || (step.command() != null && step.command().action() != CommandAction.MOVE)) {
            state.retreats.remove(mission.missionId());
            return step;
        }

        boolean waited = state.robotWaitTicks.getOrDefault(robot.robotId(), 0) >= RECOVERY_WAIT_TICKS;
        Cell next = step.command() == null ? null : step.command().destination().toCell();
        if (!waited && next != null && canTraverse(current, next, constraints)) {
            return step;
        }

        Set<Cell> obstacles = new HashSet<>(constraints.blockedCells());
        obstacles.addAll(occupied);
        obstacles.addAll(state.tickReservedCells);
        // Il robot può uscire dalla sua cella anche se è stata chiusa in questo tick.
        obstacles.remove(current);
        MapConstraints recoveryConstraints = new MapConstraints(obstacles, constraints.blockedEdges(),
                constraints.unavailableStations());

        if (robot.energy() >= scenario.getCostPerStep()) {
            Optional<List<Cell>> route = gridRouter.shortestPath(current, path.getLast(), recoveryConstraints);
            if (route.isPresent()) {
                state.retreats.remove(mission.missionId());
                MissionDto replanned = mission.withPathForCurrentPhase(route.get());
                return MissionExecution.prepareStep(replanned, robot, tick, planVersion);
            }

            if (waited) {
                Set<Cell> visited = state.retreats.computeIfAbsent(mission.missionId(), id -> new HashSet<>());
                Optional<Cell> retreat = findRetreat(current, path, recoveryConstraints, visited);
                if (retreat.isPresent()) {
                    return MissionExecution.travelStep(mission, tick, planVersion, current,
                            CommandAction.MOVE, retreat.get());
                }
            }
        }
        if (waited) {
            return suspend(state, mission, robot, constraints, occupied);
        }
        return MissionExecution.travelStep(mission, tick, planVersion, current, CommandAction.WAIT, null);
    }

    private Optional<Cell> findRetreat(Cell current, List<Cell> path, MapConstraints constraints, Set<Cell> visited) {
        int index = path.indexOf(current);
        if (index > 0) {
            Cell previous = path.get(index - 1);
            if (!visited.contains(previous) && canTraverse(current, previous, constraints)) {
                return Optional.of(previous);
            }
        }
        return List.of(new Cell(current.x() + 1, current.y()), new Cell(current.x() - 1, current.y()),
                        new Cell(current.x(), current.y() + 1), new Cell(current.x(), current.y() - 1)).stream()
                .filter(cell -> !visited.contains(cell) && canTraverse(current, cell, constraints))
                .findFirst();
    }

    private boolean canTraverse(Cell from, Cell to, MapConstraints constraints) {
        return scenario.contains(to.x(), to.y()) && !constraints.blockedCells().contains(to)
                && !constraints.blockedEdges().contains(new Edge(from, to))
                && !constraints.blockedEdges().contains(new Edge(to, from))
                && !scenario.getBlockedEdges().contains(new Edge(from, to))
                && !scenario.getBlockedEdges().contains(new Edge(to, from));
    }

    private static StepProposal suspend(RunPlanningState state, MissionDto mission, RobotTelemetryDto robot,
                                        MapConstraints constraints, Set<Cell> occupied) {
        state.suspensions.put(mission.missionId(),
                new Suspension(mission.status(), constraints, Set.copyOf(occupied), robot.energy(), robot.status()));
        return new StepProposal(mission.withProgress(MissionStatus.SUSPENDED, mission.events()), null,
                robot.position().toCell());
    }

    public MissionDto completeMission(String requestedRunId, String missionId) {
        String runId = resolveRunId(requestedRunId);
        RunPlanningState state = runs.get(runId);
        if (state == null) {
            throw ProtocolException.notFound("MISSION_NOT_FOUND", "Missione " + missionId + " non trovata nella run " + runId);
        }
        state.lock.readLock().lock();
        try {
            MissionDto existing = state.missions.get(missionId);
            if (existing == null) {
                throw ProtocolException.notFound("MISSION_NOT_FOUND", "Missione " + missionId + " non trovata nella run " + runId);
            }
            if (existing.status() != MissionStatus.COMPLETED) {
                throw ProtocolException.conflict("MISSION_NOT_RETURNED",
                        "La missione " + missionId + " si completa al rientro del contenitore a deposito");
            }
            return existing;
        } finally {
            state.lock.readLock().unlock();
        }
    }

    public void clearRun(String runId) {
        runs.remove(runId);
    }

    public void clearAll() {
        runs.clear();
    }

    public static boolean isHighPriority(OrderDto order, long currentTick) {
        return order.priority() == OrderPriority.URGENT
                || (currentTick - order.arrivalTick()) >= STARVATION_THRESHOLD_TICKS;
    }

    public static Comparator<OrderDto> orderComparatorAt(long currentTick) {
        return Comparator
                .comparing((OrderDto o) -> !isHighPriority(o, currentTick))
                .thenComparingLong(OrderDto::deadline)
                .thenComparingLong(OrderDto::arrivalTick)
                .thenComparing(OrderDto::orderId);
    }

    private Optional<AssignmentCandidate> selectBestPair(SnapshotDto snapshot,
                                                         Depot depot,
                                                         Set<String> busyRobots,
                                                         Set<String> busyStations,
                                                         MapConstraints constraints) {
        AssignmentCandidate best = null;
        for (RobotTelemetryDto robot : snapshot.robots()) {
            if (!isRobotEligible(robot, busyRobots)) {
                continue;
            }
            Cell robotCell = robot.position().toCell();
            for (Station station : scenario.getStations()) {
                if (busyStations.contains(station.id())
                        || constraints.unavailableStations().contains(station.id())) {
                    continue;
                }
                Optional<EnergyEstimate> estimateOpt = energyEstimator.estimateCycle(
                        robotCell, depot.cell(), station.cell(), depot.cell(), constraints
                );
                if (estimateOpt.isEmpty() || !estimateOpt.get().isFeasibleFor(robot.energy())) {
                    continue;
                }
                AssignmentCandidate candidate = new AssignmentCandidate(
                        robot.robotId(), station.id(), estimateOpt.get()
                );
                if (best == null || CANDIDATE_COMPARATOR.compare(candidate, best) < 0) {
                    best = candidate;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    private static boolean isRobotEligible(RobotTelemetryDto robot, Set<String> busyRobots) {
        return !busyRobots.contains(robot.robotId())
                && robot.load() == null
                && (robot.status() == RobotStatus.IDLE || robot.status() == RobotStatus.WAITING);
    }

    private void validateOrderRequest(OrderRequest request) {
        if (request == null) {
            throw ProtocolException.badRequest("INVALID_ORDER", "Payload ordine obbligatorio", List.of());
        }
        List<String> errors = new ArrayList<>();
        if (request.runId() != null && request.runId().isBlank()) {
            errors.add("runId non può essere vuoto");
        }
        if (request.orderId() == null || request.orderId().isBlank()) {
            errors.add("orderId è obbligatorio");
        }
        if (request.containerId() == null || request.containerId().isBlank()) {
            errors.add("containerId è obbligatorio");
        } else if (!depotsByContainer.containsKey(request.containerId())) {
            errors.add("Contenitore inesistente nello scenario: " + request.containerId());
        }
        if (request.priority() == null) {
            errors.add("priority è obbligatoria (URGENT o ORDINARY)");
        }
        if (request.deadline() == null || request.deadline() < 0) {
            errors.add("deadline è obbligatoria e deve essere >= 0");
        }
        if (request.arrivalTick() != null && request.arrivalTick() < 0) {
            errors.add("arrivalTick deve essere >= 0");
        }
        if (!errors.isEmpty()) {
            throw ProtocolException.badRequest("INVALID_ORDER", "Ordine malformato o invalido", errors);
        }
    }

    private static void verifyIdempotentPayload(OrderDto existing, OrderRequest incoming) {
        boolean sameContainer = Objects.equals(existing.containerId(), incoming.containerId());
        boolean samePriority = existing.priority() == incoming.priority();
        boolean sameDeadline = existing.deadline() == incoming.deadline();
        boolean sameArrival = incoming.arrivalTick() == null || existing.arrivalTick() == incoming.arrivalTick();

        if (!sameContainer || !samePriority || !sameDeadline || !sameArrival) {
            throw ProtocolException.conflict(
                    "ORDER_CONFLICT",
                    "orderId '" + existing.orderId() + "' già registrato nella run " + existing.runId()
                            + " con dati diversi (contenitore=" + existing.containerId()
                            + ", priorità=" + existing.priority()
                            + ", scadenza=" + existing.deadline()
                            + ", arrivalTick=" + existing.arrivalTick() + ")"
            );
        }
    }

    private SnapshotDto resolveSnapshotForRun(String runId) {
        try {
            return coordinatorService.latestSnapshot(runId);
        } catch (ProtocolException notFound) {
            coordinatorService.syncFromSimulator();
            return coordinatorService.latestSnapshot(runId);
        }
    }

    private long currentTickOrZero(String runId) {
        try {
            return coordinatorService.latestSnapshot(runId).tick();
        } catch (ProtocolException ignored) {
            return 0L;
        }
    }

    private static String resolveRunId(String runId) {
        return (runId == null || runId.isBlank()) ? SimulatorService.DEFAULT_RUN_ID : runId.trim();
    }

    private record AssignmentCandidate(String robotId, String stationId, EnergyEstimate estimate) {
    }

    private static final Comparator<AssignmentCandidate> CANDIDATE_COMPARATOR = Comparator
            .comparingInt((AssignmentCandidate c) -> c.estimate().estimatedDeliverySteps())
            .thenComparing(AssignmentCandidate::robotId)
            .thenComparing(AssignmentCandidate::stationId);

    private record Suspension(MissionStatus phase, MapConstraints constraints, Set<Cell> occupied,
                              int energy, RobotStatus robotStatus) {
        boolean matches(MapConstraints currentConstraints, Set<Cell> currentOccupied, RobotTelemetryDto robot) {
            return constraints.equals(currentConstraints) && occupied.equals(currentOccupied)
                    && energy == robot.energy() && robotStatus == robot.status();
        }
    }

    private static final class RunPlanningState {
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        private final Map<String, OrderDto> orders = new LinkedHashMap<>();
        private final Map<String, MissionDto> missions = new LinkedHashMap<>();
        private final Set<String> processedMissions = new HashSet<>();
        private final Map<String, Integer> robotWaitTicks = new LinkedHashMap<>();
        private final Map<String, Suspension> suspensions = new HashMap<>();
        private final Map<String, Set<Cell>> retreats = new HashMap<>();
        private final Set<Cell> tickReservedCells = new HashSet<>();
        private MapConstraints constraints = MapConstraints.NONE;
        private long planVersion = 0L;
        private long executionTick = -1L;
    }

}
