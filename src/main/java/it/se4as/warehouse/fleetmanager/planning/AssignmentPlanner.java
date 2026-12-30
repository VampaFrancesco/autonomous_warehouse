package it.se4as.warehouse.fleetmanager.planning;

import it.se4as.warehouse.fleetmanager.knowledge.Knowledge;
import it.se4as.warehouse.fleetmanager.planning.EnergyEstimator.EnergyEstimate;
import it.se4as.warehouse.model.Cell;
import it.se4as.warehouse.model.Depot;
import it.se4as.warehouse.model.MapConstraints;
import it.se4as.warehouse.model.OrderModels.MissionDto;
import it.se4as.warehouse.model.OrderModels.MissionStatus;
import it.se4as.warehouse.model.OrderModels.OrderDto;
import it.se4as.warehouse.model.OrderModels.PlanResponse;
import it.se4as.warehouse.model.Protocol.CommandAction;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.PositionDto;
import it.se4as.warehouse.model.Protocol.RobotStatus;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import it.se4as.warehouse.model.Scenario;
import it.se4as.warehouse.model.Station;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Assegna ogni contenitore a una sola coppia robot-postazione ammissibile. */
public final class AssignmentPlanner {
    private final Scenario scenario;
    private final EnergyEstimator energyEstimator;
    private final OrderBook orders;

    public AssignmentPlanner(Scenario scenario, EnergyEstimator energyEstimator, OrderBook orders) {
        this.scenario = scenario;
        this.energyEstimator = energyEstimator;
        this.orders = orders;
    }

    public PlanResponse assign(Knowledge state, SnapshotDto snapshot) {
        String runId = snapshot.runId();
        long currentTick = snapshot.tick();
        var effectiveConstraints = state.constraints().withSnapshot(snapshot);
        Set<String> busyRobots = new HashSet<>();
        Set<String> busyStations = new HashSet<>();
        Set<String> reservedContainers = new HashSet<>();

        for (MissionDto mission : state.missions()) {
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

        List<MissionDto> newlyAssigned = new ArrayList<>();
        for (OrderDto order : OrderBook.queue(state, currentTick)) {
            if (reservedContainers.contains(order.containerId())) {
                continue;
            }
            Depot depot = orders.depotsByContainer.get(order.containerId());
            if (depot == null) {
                continue;
            }

            Optional<AssignmentCandidate> best = selectBestPair(
                    snapshot, depot, busyRobots, busyStations, effectiveConstraints
            );
            if (best.isEmpty()) {
                continue;
            }

            MissionDto mission = createMission(order, depot, best.get(), currentTick, state.nextPlanVersion());
            state.assign(order, mission);
            busyRobots.add(mission.robotId());
            busyStations.add(mission.stationId());
            reservedContainers.add(order.containerId());
            newlyAssigned.add(mission);
        }

        return new PlanResponse(runId, currentTick, state.planVersion(), newlyAssigned, OrderBook.queue(state, currentTick));
    }

    private MissionDto createMission(OrderDto order, Depot depot, AssignmentCandidate chosen, long tick, long version) {
        String id = "M-" + order.orderId();
        var estimate = chosen.estimate();
        var command = new CommandDto(order.runId(), chosen.robotId(), "cmd-assign-" + id + "-v" + version,
                version, tick, CommandAction.ASSIGN_MISSION, id, PositionDto.fromCell(depot.cell()));
        return new MissionDto(id, order.runId(), order.orderId(), order.containerId(), chosen.robotId(),
                chosen.stationId(), depot.id(), MissionStatus.ASSIGNED, version, tick,
                estimate.estimatedDeliverySteps(), estimate.requiredEnergy(), estimate.pickupPath(),
                estimate.deliveryPath(), command, List.of());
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

    private record AssignmentCandidate(String robotId, String stationId, EnergyEstimate estimate) {
    }

    private static final Comparator<AssignmentCandidate> CANDIDATE_COMPARATOR = Comparator
            .comparingInt((AssignmentCandidate c) -> c.estimate().estimatedDeliverySteps())
            .thenComparing(AssignmentCandidate::robotId)
            .thenComparing(AssignmentCandidate::stationId);
}
