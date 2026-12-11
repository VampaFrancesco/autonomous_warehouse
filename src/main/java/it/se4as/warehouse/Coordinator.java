package it.se4as.warehouse;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static it.se4as.warehouse.Protocol.*;
import static it.se4as.warehouse.Warehouse.*;

final class Coordinator {
    enum Status { QUEUED, TO_DEPOT, TO_STATION, PICKING, DELIVERED, RETURNING, COMPLETE }

    record Order(String id, String container, boolean urgent, int deadlineTicks) {}
    record MissionView(String orderId, String container, Status status, String robotId,
                       String stationId, long arrivalTick, long deadlineTick, Long deliveredAt, Long returnedAt) {}
    record Event(long tick, String orderId, String robotId, String type) {}

    private record Candidate(RobotState robot, Site station, int eta) {}
    private record Planned(Mission mission, Command command) {}
    private record Pending(Step step, List<Planned> plans) {}

    private final Scenario scenario;
    private final Map<String, Mission> missions = new LinkedHashMap<>();
    private final List<Event> events = new ArrayList<>();
    private Snapshot latest;
    private Pending pending;

    Coordinator(Scenario scenario) {
        this.scenario = scenario;
    }

    MissionView submit(Order order, Snapshot observation) {
        if (order.id() == null || order.id().isBlank() || order.deadlineTicks() <= 0
                || scenario.depotFor(order.container()).isEmpty()) {
            throw new IllegalArgumentException("Invalid order ID, container or deadline");
        }
        observe(observation);
        Mission current = missions.get(order.id());
        if (current != null) {
            if (!current.order.equals(order)) {
                throw new IllegalStateException("Order ID already used with different data");
            }
            return current.view();
        }
        Mission mission = new Mission(order, observation.tick());
        missions.put(order.id(), mission);
        return mission.view();
    }

    void reset(Snapshot observation) {
        validate(observation);
        pending = null;
        missions.clear();
        events.clear();
        latest = observation;
    }

    List<MissionView> missions() {
        return missions.values().stream().map(Mission::view).toList();
    }

    List<Event> events() {
        return List.copyOf(events);
    }

    Step pendingStep() {
        return pending == null ? null : pending.step();
    }

    void observe(Snapshot snapshot) {
        validate(snapshot);
        if (latest != null && (!latest.runId().equals(snapshot.runId()) || snapshot.tick() < latest.tick()
                || snapshot.tick() == latest.tick() && !latest.equals(snapshot))) {
            throw new IllegalStateException("Unexpected simulator run or snapshot");
        }
        latest = snapshot;
    }

    Step prepare(Snapshot snapshot) {
        if (pending != null) {
            return pending.step();
        }
        observe(snapshot);
        assign(snapshot);
        var occupied = new HashSet<>(snapshot.closedCells());
        snapshot.robots().forEach(robot -> occupied.add(robot.cell()));
        Map<String, Mission> byRobot = activeByRobot();
        var plans = new ArrayList<Planned>();
        var ready = snapshot.robots().stream().filter(robot -> byRobot.containsKey(robot.id()))
                .sorted(Comparator.<RobotState>comparingInt(robot -> byRobot.get(robot.id()).waitTicks)
                        .reversed().thenComparing(RobotState::id)).toList();
        for (RobotState robot : ready) {
            Mission mission = byRobot.get(robot.id());
            Command command = plan(snapshot, robot, mission, occupied);
            if (command != null) {
                plans.add(new Planned(mission, command));
                if (command.action() == Action.MOVE) {
                    occupied.add(command.destination());
                }
            }
        }
        Step step = new Step(snapshot.runId(), snapshot.tick(), plans.stream().map(Planned::command).toList());
        pending = new Pending(step, List.copyOf(plans));
        return step;
    }

    Snapshot confirm(StepResult result) {
        if (pending == null) {
            throw new IllegalStateException("No step to confirm");
        }
        Step step = pending.step();
        Snapshot after = result.observed();
        validate(after);
        if (!after.runId().equals(step.runId()) || after.tick() != step.tick() + 1
                || result.receipts() == null || result.receipts().size() != pending.plans().size()) {
            throw new IllegalStateException("Simulator response does not match the requested step");
        }

        for (int i = 0; i < pending.plans().size(); i++) {
            Command command = pending.plans().get(i).command();
            Receipt receipt = result.receipts().get(i);
            RobotState state = robot(after, command.robotId());
            if (receipt == null || !command.commandId().equals(receipt.commandId())
                    || !command.robotId().equals(receipt.robotId()) || receipt.planVersion() != command.planVersion()
                    || receipt.tick() != step.tick() || !receipt.equals(state.latest())
                    || receipt.applied() && !consistent(command, state)) {
                throw new IllegalStateException("Command response does not match observed robot state");
            }
        }

        observe(after);
        var advanced = new HashSet<String>();
        for (int i = 0; i < pending.plans().size(); i++) {
            Planned plan = pending.plans().get(i);
            if (!result.receipts().get(i).applied()) {
                continue;
            }
            Mission mission = plan.mission();
            advanced.add(mission.robotId);
            switch (plan.command().action()) {
                case PICK -> mission.status = Status.TO_STATION;
                case START_SERVICE -> mission.status = Status.PICKING;
                case RETURN_CONTAINER -> {
                    mission.status = Status.COMPLETE;
                    mission.returnedAt = after.tick();
                    events.add(new Event(after.tick(), mission.order.id(), mission.robotId, "RETURNED"));
                }
                case MOVE -> {
                    if (mission.status == Status.DELIVERED) {
                        mission.status = Status.RETURNING;
                    }
                }
                case CHARGE -> { }
            }
        }
        for (var entry : activeByRobot().entrySet()) {
            Mission mission = entry.getValue();
            if (mission.status == Status.PICKING && robot(after, entry.getKey()).mode() == Mode.SERVED) {
                mission.status = Status.DELIVERED;
                mission.deliveredAt = after.tick();
                events.add(new Event(after.tick(), mission.order.id(), mission.robotId, "DELIVERED"));
            }
            mission.waitTicks = advanced.contains(entry.getKey()) ? 0 : mission.waitTicks + 1;
        }
        pending = null;
        return after;
    }

    private boolean consistent(Command command, RobotState observed) {
        return switch (command.action()) {
            case MOVE -> command.destination().equals(observed.cell());
            case PICK -> observed.mode() == Mode.CARRYING && command.missionId().equals(observed.missionId())
                    && command.container().equals(observed.container());
            case START_SERVICE -> observed.mode() == Mode.PICKING || observed.mode() == Mode.SERVED;
            case RETURN_CONTAINER -> observed.mode() == Mode.IDLE && observed.container() == null
                    && observed.missionId() == null;
            case CHARGE -> observed.mode() == Mode.CHARGING;
        };
    }

    private RobotState robot(Snapshot snapshot, String id) {
        return snapshot.robots().stream().filter(state -> id.equals(state.id())).findFirst().orElseThrow();
    }

    private void validate(Snapshot snapshot) {
        if (snapshot == null || snapshot.runId() == null || snapshot.runId().isBlank()
                || snapshot.tick() < 0 || snapshot.mapVersion() < 1 || snapshot.robots() == null
                || snapshot.closedCells() == null || snapshot.closedStations() == null) {
            throw new IllegalStateException("Malformed snapshot");
        }
        var seen = new HashSet<String>();
        var cells = new HashSet<Cell>();
        var ids = scenario.robots().stream().map(Site::id).collect(java.util.stream.Collectors.toSet());
        var stations = scenario.stations().stream().map(Site::id).collect(java.util.stream.Collectors.toSet());
        for (RobotState robot : snapshot.robots()) {
            if (robot == null || !ids.contains(robot.id()) || !seen.add(robot.id())
                    || robot.sequence() != snapshot.tick() || !scenario.contains(robot.cell())
                    || !cells.add(robot.cell()) || robot.energy() < 0 || robot.energy() > scenario.capacity()
                    || robot.mode() == null || (robot.container() == null) != (robot.missionId() == null)) {
                throw new IllegalStateException("Malformed robot reading");
            }
        }
        if (!seen.equals(ids) || !snapshot.closedCells().stream().allMatch(scenario::contains)
                || !stations.containsAll(snapshot.closedStations())) {
            throw new IllegalStateException("Incomplete snapshot or invalid map state");
        }
    }

    private Map<String, Mission> activeByRobot() {
        var assigned = new LinkedHashMap<String, Mission>();
        for (Mission mission : missions.values()) {
            if (mission.active()) {
                assigned.put(mission.robotId, mission);
            }
        }
        return assigned;
    }

    private void assign(Snapshot snapshot) {
        var active = activeByRobot();
        var containers = new HashSet<String>();
        var stations = new HashSet<String>();
        active.values().forEach(mission -> {
            containers.add(mission.order.container());
            stations.add(mission.station.id());
        });
        snapshot.robots().stream().map(RobotState::container).filter(Objects::nonNull).forEach(containers::add);

        var queue = missions.values().stream().filter(mission -> mission.status == Status.QUEUED)
                .sorted(Comparator.<Mission, Boolean>comparing(
                                mission -> !mission.order.urgent() && snapshot.tick() - mission.arrival < 12)
                        .thenComparingLong(mission -> mission.deadline).thenComparingLong(mission -> mission.arrival)
                        .thenComparing(mission -> mission.order.id())).toList();
        for (Mission mission : queue) {
            String container = mission.order.container();
            if (containers.contains(container)) {
                continue;
            }
            var candidates = new ArrayList<Candidate>();
            Cell depot = scenario.depotFor(container).orElseThrow().cell();
            int chargeLeg = distance(depot, scenario.charger(), snapshot.closedCells());
            for (RobotState robot : snapshot.robots()) {
                if (active.containsKey(robot.id()) || robot.container() != null) {
                    continue;
                }
                int pickup = distance(robot.cell(), depot, snapshot.closedCells());
                for (Site station : scenario.stations()) {
                    if (stations.contains(station.id()) || snapshot.closedStations().contains(station.id())) {
                        continue;
                    }
                    int outbound = distance(depot, station.cell(), snapshot.closedCells());
                    int inbound = distance(station.cell(), depot, snapshot.closedCells());
                    if (pickup < 0 || outbound < 0 || inbound < 0 || chargeLeg < 0) {
                        continue;
                    }
                    long cost = ((long) pickup + outbound + inbound + chargeLeg) * scenario.costPerStep()
                            + scenario.reserve();
                    if (robot.energy() >= cost) {
                        candidates.add(new Candidate(robot, station, pickup + outbound));
                    }
                }
            }
            candidates.stream().min(Comparator.comparingInt(Candidate::eta)
                    .thenComparing(candidate -> candidate.robot().id())
                    .thenComparing(candidate -> candidate.station().id())).ifPresent(choice -> {
                mission.robotId = choice.robot().id();
                mission.station = choice.station();
                mission.status = Status.TO_DEPOT;
                active.put(mission.robotId, mission);
                containers.add(container);
                stations.add(mission.station.id());
                events.add(new Event(snapshot.tick(), mission.order.id(), mission.robotId, "ASSIGNED"));
            });
        }
    }

    private int distance(Cell start, Cell goal, Set<Cell> excluded) {
        return route(scenario, start, goal, excluded).map(path -> path.size() - 1).orElse(-1);
    }

    private Command plan(Snapshot snapshot, RobotState robot, Mission mission, Set<Cell> occupied) {
        Cell depot = scenario.depotFor(mission.order.container()).orElseThrow().cell();
        Cell goal;
        Action atGoal;
        switch (mission.status) {
            case TO_DEPOT -> { goal = depot; atGoal = Action.PICK; }
            case TO_STATION -> { goal = mission.station.cell(); atGoal = Action.START_SERVICE; }
            case DELIVERED, RETURNING -> { goal = depot; atGoal = Action.RETURN_CONTAINER; }
            default -> { return null; }
        }

        Action action = atGoal;
        Cell destination = goal;
        if (!robot.cell().equals(goal)) {
            var route = route(scenario, robot.cell(), goal, occupied);
            if (route.isEmpty()) {
                return null;
            }
            action = Action.MOVE;
            destination = route.orElseThrow().get(1);
        }
        return new Command(snapshot.runId(), robot.id(), snapshot.tick() + ":" + robot.id(), 1,
                snapshot.tick(), action, mission.order.id(), mission.order.container(), destination);
    }

    private static final class Mission {
        final Order order;
        final long arrival;
        final long deadline;
        String robotId;
        Site station;
        Status status = Status.QUEUED;
        Long deliveredAt;
        Long returnedAt;
        int waitTicks;

        Mission(Order order, long arrival) {
            this.order = order;
            this.arrival = arrival;
            this.deadline = arrival + order.deadlineTicks();
        }

        boolean active() {
            return status != Status.QUEUED && status != Status.COMPLETE;
        }

        MissionView view() {
            return new MissionView(order.id(), order.container(), status, robotId,
                    station == null ? null : station.id(), arrival, deadline, deliveredAt, returnedAt);
        }
    }
}
