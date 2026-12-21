package it.se4as.warehouse.planning;

import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.routing.GridRouter;
import it.se4as.warehouse.routing.GridRouter.MapConstraints;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

@Component
@Profile("!simulator")
public class EnergyEstimator {

    private final Scenario scenario;
    private final GridRouter router;

    public EnergyEstimator(Scenario scenario, GridRouter router) {
        this.scenario = scenario;
        this.router = router;
    }

    public record EnergyEstimate(
            int pickupSteps,
            int deliverySteps,
            int returnSteps,
            int chargeSteps,
            int requiredEnergy,
            List<Cell> pickupPath,
            List<Cell> deliveryPath
    ) {
        public int estimatedDeliverySteps() {
            return pickupSteps + deliverySteps;
        }

        public int totalSteps() {
            return pickupSteps + deliverySteps + returnSteps + chargeSteps;
        }

        public boolean isFeasibleFor(int currentRobotEnergy) {
            return requiredEnergy <= currentRobotEnergy;
        }
    }

    public Optional<EnergyEstimate> estimateCycle(Cell robotCell,
                                                  Cell containerCell,
                                                  Cell stationCell,
                                                  Cell returnDepotCell,
                                                  MapConstraints constraints) {
        return estimateCycle(robotCell, containerCell, stationCell, returnDepotCell,
                List.of(scenario.getCharger()), constraints);
    }

    public Optional<EnergyEstimate> estimateCycle(Cell robotCell,
                                                  Cell containerCell,
                                                  Cell stationCell,
                                                  Cell returnDepotCell,
                                                  Collection<Cell> chargers,
                                                  MapConstraints constraints) {
        Optional<List<Cell>> pickupPath = router.shortestPath(robotCell, containerCell, constraints);
        if (pickupPath.isEmpty()) {
            return Optional.empty();
        }
        Optional<List<Cell>> deliveryPath = router.shortestPath(containerCell, stationCell, constraints);
        if (deliveryPath.isEmpty()) {
            return Optional.empty();
        }
        OptionalInt returnSteps = router.shortestDistance(stationCell, returnDepotCell, constraints);
        if (returnSteps.isEmpty()) {
            return Optional.empty();
        }

        OptionalInt nearestChargeSteps = findNearestChargerSteps(returnDepotCell, chargers, constraints);
        if (nearestChargeSteps.isEmpty()) {
            return Optional.empty();
        }

        int pickup = pickupPath.get().size() - 1;
        int delivery = deliveryPath.get().size() - 1;
        int ret = returnSteps.getAsInt();
        int charge = nearestChargeSteps.getAsInt();
        int totalSteps = pickup + delivery + ret + charge;
        int requiredEnergy = totalSteps * scenario.getCostPerStep() + scenario.getReserve();

        return Optional.of(new EnergyEstimate(
                pickup, delivery, ret, charge, requiredEnergy,
                pickupPath.get(), deliveryPath.get()
        ));
    }

    private OptionalInt findNearestChargerSteps(Cell from, Collection<Cell> chargers, MapConstraints constraints) {
        if (chargers == null || chargers.isEmpty()) {
            return OptionalInt.empty();
        }
        int best = Integer.MAX_VALUE;
        for (Cell charger : chargers) {
            OptionalInt dist = router.shortestDistance(from, charger, constraints);
            if (dist.isPresent() && dist.getAsInt() < best) {
                best = dist.getAsInt();
            }
        }
        return best == Integer.MAX_VALUE ? OptionalInt.empty() : OptionalInt.of(best);
    }
}
