package it.se4as.warehouse.fleetmanager.mape;

import it.se4as.warehouse.fleetmanager.knowledge.Knowledge;
import it.se4as.warehouse.fleetmanager.mape.Analyzer.Analysis;
import it.se4as.warehouse.fleetmanager.mape.Analyzer.Assessment;
import it.se4as.warehouse.fleetmanager.mape.Analyzer.Problem;
import it.se4as.warehouse.fleetmanager.planning.GridRouter;
import it.se4as.warehouse.fleetmanager.planning.MovementArbitrator;
import it.se4as.warehouse.model.Cell;
import it.se4as.warehouse.model.MapConstraints;
import it.se4as.warehouse.model.OrderModels.MissionDto;
import it.se4as.warehouse.model.OrderModels.MissionStatus;
import it.se4as.warehouse.model.Protocol.CommandAction;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.model.Scenario;

import java.util.ArrayList;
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

    private final Scenario scenario;
    private final GridRouter gridRouter;
    private final MovementArbitrator movementArbitrator;

    public Planner(Scenario scenario, GridRouter gridRouter) {
        this.scenario = scenario;
        this.gridRouter = gridRouter;
        this.movementArbitrator = new MovementArbitrator(scenario);
    }

    public List<StepProposal> plan(Knowledge state, Analysis analysis) {
        Map<String, StepProposal> proposals = new LinkedHashMap<>();
        for (Assessment assessment : analysis.missions()) {
            StepProposal step = propose(state, analysis, assessment);
            if (step.command() == null) {
                state.saveMission(step.mission());
            } else {
                proposals.put(step.mission().robotId(), step);
            }
        }

        var commands = proposals.values().stream().map(StepProposal::command).toList();
        var result = movementArbitrator.arbitrate(state.snapshot(), commands, state.waitTicks(), analysis.constraints());
        List<StepProposal> plan = new ArrayList<>();
        for (var decision : result.decisions()) {
            StepProposal step = proposals.get(decision.robotId());
            plan.add(new StepProposal(step.mission(), decision.resolvedCommand(), step.currentCell()));
        }
        return plan;
    }

    private StepProposal propose(Knowledge state, Analysis analysis, Assessment assessment) {
        MissionDto mission = assessment.mission();
        RobotTelemetryDto robot = assessment.robot();
        if (assessment.problem() == Problem.NO_TELEMETRY || assessment.problem() == Problem.UNCHANGED) {
            return new StepProposal(mission, null, null);
        }
        state.resume(mission.missionId());
        if (assessment.problem() == Problem.STATION_CLOSED) {
            return suspend(state, mission, robot, analysis.constraints(), analysis.occupied());
        }
        if (assessment.problem() == Problem.NONE) {
            state.clearRetreat(mission.missionId());
            return MissionExecution.prepareStep(mission, robot, state.tick(), state.planVersion());
        }
        return recover(state, mission, robot, analysis, assessment.problem() == Problem.WAIT_LIMIT);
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
            return suspend(state, mission, robot, constraints, occupied);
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

    private static StepProposal suspend(Knowledge state, MissionDto mission, RobotTelemetryDto robot,
                                        MapConstraints constraints, Set<Cell> occupied) {
        state.suspend(mission.missionId(),
                new Knowledge.Suspension(mission.status(), constraints, Set.copyOf(occupied), robot.energy(), robot.status()));
        return new StepProposal(mission.withProgress(MissionStatus.SUSPENDED, mission.events()), null,
                robot.position().toCell());
    }
}
