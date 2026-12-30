package it.se4as.warehouse.fleetmanager.mape;

import it.se4as.warehouse.fleetmanager.knowledge.Knowledge;
import it.se4as.warehouse.fleetmanager.planning.GridRouter;
import it.se4as.warehouse.model.Cell;
import it.se4as.warehouse.model.MapConstraints;
import it.se4as.warehouse.model.OrderModels.MissionDto;
import it.se4as.warehouse.model.OrderModels.MissionStatus;
import it.se4as.warehouse.model.Protocol.RobotStatus;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Rileva le condizioni che impediscono di seguire il piano corrente. */
public final class Analyzer {
    private static final int RECOVERY_WAIT_TICKS = 3;
    private final GridRouter router;

    public Analyzer(GridRouter router) {
        this.router = router;
    }

    public record Analysis(MapConstraints constraints, Set<Cell> occupied, List<Assessment> missions) {}
    record Assessment(MissionDto mission, RobotTelemetryDto robot, Problem problem) {}
    enum Problem { NONE, NO_TELEMETRY, UNCHANGED, STATION_CLOSED, BLOCKED_PATH, WAIT_LIMIT }

    public Analysis analyze(Knowledge state) {
        var snapshot = state.snapshot();
        var constraints = state.constraints().withSnapshot(snapshot);
        var robots = snapshot.robotsById();
        Set<Cell> occupied = new HashSet<>();
        robots.values().forEach(robot -> occupied.add(robot.position().toCell()));

        List<Assessment> assessments = new ArrayList<>();
        for (MissionDto mission : state.missions()) {
            if (!mission.status().isActive()) continue;
            var robot = robots.get(mission.robotId());
            var suspension = state.suspension(mission.missionId());
            Set<String> busyStations = otherBusyStations(state, mission.missionId());
            if (robot == null || robot.status() == RobotStatus.ERROR) {
                assessments.add(new Assessment(mission, robot, Problem.NO_TELEMETRY));
            } else if (suspension != null && suspension.matches(constraints, occupied, busyStations, robot)) {
                assessments.add(new Assessment(mission, robot, Problem.UNCHANGED));
            } else {
                if (suspension != null) mission = mission.withProgress(suspension.phase(), mission.events());
                assessments.add(new Assessment(mission, robot, check(state, mission, robot, constraints)));
            }
        }
        return new Analysis(constraints, occupied, assessments);
    }

    static Set<String> otherBusyStations(Knowledge state, String excludedMissionId) {
        Set<String> busy = new HashSet<>();
        for (MissionDto other : state.missions()) {
            if (other.status().isActive() && !other.missionId().equals(excludedMissionId)) {
                busy.add(other.stationId());
            }
        }
        return Set.copyOf(busy);
    }

    private Problem check(Knowledge state, MissionDto mission, RobotTelemetryDto robot, MapConstraints constraints) {
        if ((mission.status() == MissionStatus.ASSIGNED || mission.status() == MissionStatus.TO_DEPOT
                || mission.status() == MissionStatus.TO_STATION)
                && constraints.unavailableStations().contains(mission.stationId())) {
            return Problem.STATION_CLOSED;
        }
        List<Cell> path = MissionExecution.currentPath(mission);
        Cell current = robot.position().toCell();
        if (path.isEmpty() || current.equals(path.getLast())) return Problem.NONE;
        if (state.waitTicks(robot.robotId()) >= RECOVERY_WAIT_TICKS) {
            return Problem.WAIT_LIMIT;
        }
        int index = path.indexOf(current);
        return index < 0 || !router.canTraverse(current, path.get(index + 1), constraints)
                ? Problem.BLOCKED_PATH : Problem.NONE;
    }
}
