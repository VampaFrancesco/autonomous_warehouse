package it.se4as.warehouse.fleetmanager.mape;

import it.se4as.warehouse.fleetmanager.knowledge.Knowledge;
import it.se4as.warehouse.fleetmanager.mape.Analyzer.Analysis;
import it.se4as.warehouse.fleetmanager.mape.Analyzer.Assessment;
import it.se4as.warehouse.fleetmanager.mape.Analyzer.Problem;
import it.se4as.warehouse.fleetmanager.planning.EnergyEstimator;
import it.se4as.warehouse.fleetmanager.planning.EnergyEstimator.EnergyEstimate;
import it.se4as.warehouse.fleetmanager.planning.GridRouter;
import it.se4as.warehouse.fleetmanager.planning.MovementArbitrator;
import it.se4as.warehouse.model.Cell;
import it.se4as.warehouse.model.Depot;
import it.se4as.warehouse.model.MapConstraints;
import it.se4as.warehouse.model.OrderModels.MissionDto;
import it.se4as.warehouse.model.OrderModels.MissionStatus;
import it.se4as.warehouse.model.Protocol.CommandAction;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.model.Scenario;
import it.se4as.warehouse.model.Station;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Pianifica un passo per missione, poi risolve i conflitti dell'intera flotta. */
public final class Planner {
    public record StepProposal(MissionDto mission, CommandDto command, Cell currentCell) {
    }

    private record StationCandidate(Station station, EnergyEstimate estimate, List<Cell> returnPath) {
    }

    private static final Comparator<StationCandidate> STATION_COMPARATOR = Comparator
            .comparingInt((StationCandidate c) -> c.estimate().estimatedDeliverySteps())
            .thenComparing(c -> c.station().id());

    private final Scenario scenario;
    private final GridRouter gridRouter;
    private final EnergyEstimator energyEstimator;
    private final MovementArbitrator movementArbitrator;

    public Planner(Scenario scenario, GridRouter gridRouter, EnergyEstimator energyEstimator) {
        this.scenario = scenario;
        this.gridRouter = gridRouter;
        this.energyEstimator = energyEstimator;
        this.movementArbitrator = new MovementArbitrator(scenario);
    }

    public List<StepProposal> plan(Knowledge state, Analysis analysis) {
        Map<String, StepProposal> proposals = new LinkedHashMap<>();
        Set<String> claimedStations = new HashSet<>();
        for (Assessment assessment : analysis.missions()) {
            StepProposal step = propose(state, analysis, assessment, claimedStations);
            if (step.command() == null) {
                state.saveMission(step.mission());
            } else {
                proposals.put(step.mission().robotId(), step);
            }
        }

        long tickPlanVersion = state.planVersion();
        var commands = proposals.values().stream()
                .map(step -> alignPlanVersion(step.command(), tickPlanVersion))
                .toList();
        var result = movementArbitrator.arbitrate(state.snapshot(), commands, state.waitTicks(), analysis.constraints());
        List<StepProposal> plan = new ArrayList<>();
        for (var decision : result.decisions()) {
            StepProposal step = proposals.get(decision.robotId());
            plan.add(new StepProposal(step.mission(), decision.resolvedCommand(), step.currentCell()));
        }
        return plan;
    }

    private StepProposal propose(Knowledge state, Analysis analysis, Assessment assessment, Set<String> claimedStations) {
        MissionDto mission = assessment.mission();
        RobotTelemetryDto robot = assessment.robot();
        if (assessment.problem() == Problem.NO_TELEMETRY || assessment.problem() == Problem.UNCHANGED) {
            return new StepProposal(mission, null, null);
        }
        state.resume(mission.missionId());
        if (assessment.problem() == Problem.STATION_CLOSED) {
            return replaceStation(state, mission, robot, analysis, claimedStations);
        }
        if (assessment.problem() == Problem.NONE) {
            state.clearRetreat(mission.missionId());
            return MissionExecution.prepareStep(mission, robot, state.tick(), state.planVersion());
        }
        return recover(state, mission, robot, analysis, assessment.problem() == Problem.WAIT_LIMIT);
    }

    private StepProposal replaceStation(Knowledge state, MissionDto mission, RobotTelemetryDto robot,
                                        Analysis analysis, Set<String> claimedStations) {
        Cell current = robot.position().toCell();
        Cell depotCell = depotCellOf(mission);
        MapConstraints constraints = analysis.constraints();
        Set<String> busyStations = new HashSet<>(Analyzer.otherBusyStations(state, mission.missionId()));
        busyStations.addAll(claimedStations);

        // Il robot può comunque lasciare la cella in cui si trova anche se fosse interdetta.
        Set<Cell> blocked = new HashSet<>(constraints.blockedCells());
        blocked.remove(current);
        MapConstraints routingConstraints = new MapConstraints(blocked, constraints.blockedEdges(),
                constraints.unavailableStations());
        Cell containerCell = mission.status() == MissionStatus.TO_STATION ? current : depotCell;

        StationCandidate best = null;
        for (Station candidate : scenario.getStations()) {
            if (constraints.unavailableStations().contains(candidate.id()) || busyStations.contains(candidate.id())) {
                continue;
            }
            Optional<EnergyEstimate> estimateOpt = energyEstimator.estimateCycle(
                    current, containerCell, candidate.cell(), depotCell, routingConstraints);
            if (estimateOpt.isEmpty() || !estimateOpt.get().isFeasibleFor(robot.energy())) {
                continue;
            }
            Optional<List<Cell>> returnPathOpt = gridRouter.shortestPath(candidate.cell(), depotCell, routingConstraints);
            if (returnPathOpt.isEmpty()) {
                continue;
            }
            StationCandidate option = new StationCandidate(candidate, estimateOpt.get(), returnPathOpt.get());
            if (best == null || STATION_COMPARATOR.compare(option, best) < 0) {
                best = option;
            }
        }

        if (best == null) {
            return suspend(state, mission, robot, constraints, analysis.occupied(), busyStations);
        }

        claimedStations.add(best.station().id());
        state.clearRetreat(mission.missionId());
        long version = state.nextPlanVersion();
        List<Cell> nextPickup = mission.status() == MissionStatus.TO_STATION
                ? mission.pickupPath() : best.estimate().pickupPath();
        MissionDto reassigned = mission.withStation(
                best.station().id(), version, best.estimate().estimatedDeliverySteps(),
                best.estimate().requiredEnergy(), nextPickup, best.estimate().deliveryPath(), best.returnPath());
        return MissionExecution.prepareStep(reassigned, robot, state.tick(), version);
    }

    private Cell depotCellOf(MissionDto mission) {
        return scenario.getDepots().stream()
                .filter(depot -> depot.id().equals(mission.depotId()))
                .map(Depot::cell)
                .findFirst()
                .orElseGet(() -> mission.returnPath().getLast());
    }

    private StepProposal recover(Knowledge state, MissionDto mission, RobotTelemetryDto robot,
                                 Analysis analysis, boolean waited) {
        Cell current = robot.position().toCell();
        List<Cell> path = MissionExecution.currentPath(mission);
        MapConstraints constraints = analysis.constraints();
        Set<Cell> occupied = analysis.occupied();
        long tick = state.tick();
        long planVersion = state.planVersion();
        Set<Cell> obstacles = new HashSet<>(constraints.blockedCells());
        obstacles.addAll(occupied);
        // Il robot può uscire dalla sua cella anche se è stata chiusa in questo tick.
        obstacles.remove(current);
        MapConstraints recoveryConstraints = new MapConstraints(obstacles, constraints.blockedEdges(),
                constraints.unavailableStations());

        if (robot.energy() >= scenario.getCostPerStep()) {
            Optional<List<Cell>> route = gridRouter.shortestPath(current, path.getLast(), recoveryConstraints);
            if (route.isPresent()) {
                state.clearRetreat(mission.missionId());
                MissionDto replanned = mission.withPathForCurrentPhase(route.get());
                return MissionExecution.prepareStep(replanned, robot, tick, planVersion);
            }

            if (waited) {
                Set<Cell> visited = state.beginRetreat(mission.missionId());
                Optional<Cell> retreat = findRetreat(current, path, recoveryConstraints, visited);
                if (retreat.isPresent()) {
                    return MissionExecution.travelStep(mission, tick, planVersion, current,
                            CommandAction.MOVE, retreat.get());
                }
            }
        }
        if (waited) {
            return suspend(state, mission, robot, constraints, occupied,
                    Analyzer.otherBusyStations(state, mission.missionId()));
        }
        return MissionExecution.travelStep(mission, tick, planVersion, current, CommandAction.WAIT, null);
    }

    private Optional<Cell> findRetreat(Cell current, List<Cell> path, MapConstraints constraints, Set<Cell> visited) {
        int index = path.indexOf(current);
        if (index > 0) {
            Cell previous = path.get(index - 1);
            if (!visited.contains(previous) && gridRouter.canTraverse(current, previous, constraints)) {
                return Optional.of(previous);
            }
        }
        return List.of(new Cell(current.x() + 1, current.y()), new Cell(current.x() - 1, current.y()),
                        new Cell(current.x(), current.y() + 1), new Cell(current.x(), current.y() - 1)).stream()
                .filter(cell -> !visited.contains(cell) && gridRouter.canTraverse(current, cell, constraints))
                .findFirst();
    }

    private static CommandDto alignPlanVersion(CommandDto command, long planVersion) {
        if (command.planVersion() != null && command.planVersion() == planVersion) {
            return command;
        }
        return new CommandDto(command.runId(), command.robotId(), command.commandId(), planVersion,
                command.validTick(), command.action(), command.missionId(), command.destination());
    }

    private static StepProposal suspend(Knowledge state, MissionDto mission, RobotTelemetryDto robot,
                                        MapConstraints constraints, Set<Cell> occupied, Set<String> busyStations) {
        state.suspend(mission.missionId(), new Knowledge.Suspension(
                mission.status(), constraints, Set.copyOf(occupied), Set.copyOf(busyStations),
                robot.energy(), robot.status()));
        return new StepProposal(mission.withProgress(MissionStatus.SUSPENDED, mission.events()), null,
                robot.position().toCell());
    }
}
