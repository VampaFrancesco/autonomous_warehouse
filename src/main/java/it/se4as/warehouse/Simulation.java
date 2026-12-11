package it.se4as.warehouse;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static it.se4as.warehouse.Protocol.*;
import static it.se4as.warehouse.Warehouse.*;

final class Simulation {
    private final Scenario scenario;
    private final Map<String, Robot> robots = new LinkedHashMap<>();
    private final Map<String, Execution> executed = new HashMap<>();
    private final String runId = UUID.randomUUID().toString();
    private long tick;
    private Step lastRequest;
    private StepResult lastResponse;

    Simulation(Scenario scenario) {
        this.scenario = scenario;
        scenario.robots().forEach(site -> robots.put(site.id(), new Robot(site, scenario.capacity())));
    }

    Snapshot snapshot() {
        var states = robots.values().stream().map(robot -> new RobotState(robot.id, tick, robot.cell,
                robot.energy, robot.mode, robot.container, robot.mission, robot.latest)).toList();
        return new Snapshot(runId, tick, 1, states, Set.of(), Set.of());
    }

    StepResult step(Step request) {
        if (request.equals(lastRequest)) {
            return lastResponse;
        }
        if (!runId.equals(request.runId()) || tick != request.tick() || request.commands() == null
                || request.commands().stream().anyMatch(c -> c == null || c.commandId() == null
                    || c.commandId().isBlank() || c.robotId() == null)) {
            throw new IllegalArgumentException("Invalid run, tick or commands");
        }
        var occupied = new HashSet<Cell>();
        robots.values().forEach(robot -> occupied.add(robot.cell));
        var acted = new HashSet<String>();
        var receipts = new ArrayList<Receipt>();
        for (Command command : request.commands()) {
            Execution original = executed.get(command.commandId());
            if (original != null) {
                receipts.add(original.command().equals(command) ? original.receipt()
                        : receipt(command, false, "COMMAND_ID_CONFLICT"));
                continue;
            }

            Robot robot = robots.get(command.robotId());
            String result;
            if (robot == null || command.action() == null || !runId.equals(command.runId())
                    || command.validTick() != tick || command.planVersion() <= 0) {
                result = "INVALID_COMMAND";
            } else if (command.planVersion() < robot.planVersion) {
                result = "STALE_PLAN";
            } else if (!acted.add(robot.id)) {
                result = "ROBOT_ALREADY_COMMANDED";
            } else {
                robot.planVersion = command.planVersion();
                result = apply(robot, command, occupied);
            }
            Receipt response = receipt(command, result.equals("OK"), result);
            executed.put(command.commandId(), new Execution(command, response));
            if (robot != null) {
                robot.latest = response;
            }
            receipts.add(response);
        }

        tick++;
        robots.values().stream()
                .filter(robot -> robot.mode == Mode.PICKING && robot.serviceEndsAt <= tick)
                .forEach(robot -> robot.mode = Mode.SERVED);
        lastRequest = request;
        lastResponse = new StepResult(snapshot(), java.util.List.copyOf(receipts));
        return lastResponse;
    }

    private Receipt receipt(Command command, boolean applied, String detail) {
        return new Receipt(command.robotId(), command.commandId(), command.planVersion(), tick, applied, detail);
    }

    private String apply(Robot robot, Command command, Set<Cell> occupied) {
        if (robot.mode == Mode.PICKING) {
            return "SERVICE_IN_PROGRESS";
        }
        if (robot.container != null && !robot.mission.equals(command.missionId())) {
            return "MISSION_MISMATCH";
        }
        return switch (command.action()) {
            case MOVE -> move(robot, command.destination(), occupied);
            case PICK -> pick(robot, command);
            case START_SERVICE -> startService(robot);
            case RETURN_CONTAINER -> deposit(robot);
            case CHARGE -> charge(robot);
        };
    }

    private String move(Robot robot, Cell destination, Set<Cell> occupied) {
        if (!scenario.connected(robot.cell, destination) || occupied.contains(destination)) {
            return "CELL_UNAVAILABLE";
        }
        if (robot.energy < scenario.costPerStep()) {
            return "INSUFFICIENT_ENERGY";
        }
        occupied.add(destination);
        robot.cell = destination;
        robot.energy -= scenario.costPerStep();
        if (robot.mode == Mode.CHARGING) {
            robot.mode = Mode.IDLE;
        }
        return "OK";
    }

    private String pick(Robot robot, Command command) {
        if (robot.container != null || command.missionId() == null || command.missionId().isBlank()
                || scenario.depotFor(command.container()).filter(depot -> depot.cell().equals(robot.cell)).isEmpty()
                || robots.values().stream().anyMatch(other -> command.container().equals(other.container))) {
            return "PICK_UNAVAILABLE";
        }
        robot.container = command.container();
        robot.mission = command.missionId();
        robot.mode = Mode.CARRYING;
        return "OK";
    }

    private String startService(Robot robot) {
        if (robot.mode != Mode.CARRYING
                || scenario.stations().stream().noneMatch(station -> station.cell().equals(robot.cell))) {
            return "STATION_UNAVAILABLE";
        }
        robot.mode = Mode.PICKING;
        robot.serviceEndsAt = tick + scenario.pickingTicks();
        return "OK";
    }

    private String deposit(Robot robot) {
        if (robot.mode != Mode.SERVED
                || scenario.depotFor(robot.container).filter(depot -> depot.cell().equals(robot.cell)).isEmpty()) {
            return "RETURN_UNAVAILABLE";
        }
        robot.container = null;
        robot.mission = null;
        robot.mode = Mode.IDLE;
        return "OK";
    }

    private String charge(Robot robot) {
        if (robot.container != null || !robot.cell.equals(scenario.charger())) {
            return "CHARGE_UNAVAILABLE";
        }
        robot.mode = Mode.CHARGING;
        robot.energy = (int) Math.min(scenario.capacity(), (long) robot.energy + scenario.chargePerTick());
        return "OK";
    }

    private record Execution(Command command, Receipt receipt) {}

    private static final class Robot {
        final String id;
        Cell cell;
        int energy;
        long planVersion;
        String container;
        String mission;
        Mode mode = Mode.IDLE;
        long serviceEndsAt;
        Receipt latest;

        Robot(Site site, int capacity) {
            this.id = site.id();
            this.cell = site.cell();
            this.energy = capacity;
        }
    }
}
