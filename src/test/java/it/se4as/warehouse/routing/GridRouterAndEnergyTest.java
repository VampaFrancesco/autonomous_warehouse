package it.se4as.warehouse.routing;

import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Depot;
import it.se4as.warehouse.components.Edge;
import it.se4as.warehouse.components.Robot;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.components.Station;
import it.se4as.warehouse.planning.EnergyEstimator;
import it.se4as.warehouse.planning.EnergyEstimator.EnergyEstimate;
import it.se4as.warehouse.routing.GridRouter.MapConstraints;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class GridRouterAndEnergyTest {

    private GridRouter router;
    private EnergyEstimator energyEstimator;

    @BeforeEach
    void setUp() {
        // Stessa topologia dello scenario demo: 4x3, archi chiusi (0,0)-(0,1) e (2,0)-(2,1)
        Scenario demoScenario = new Scenario(
                4, 3, 1, 30, 1, 3, 5, 2,
                new Cell(0, 0),
                new Cell(0, 2),
                List.of(new Robot("R1", new Cell(0, 1)), new Robot("R2", new Cell(0, 0))),
                List.of(new Depot("D-A", "A", new Cell(1, 1)), new Depot("D-B", "B", new Cell(1, 0))),
                List.of(new Station("P1", new Cell(3, 1)), new Station("P2", new Cell(3, 0))),
                List.of(
                        new Edge(new Cell(0, 0), new Cell(0, 1)),
                        new Edge(new Cell(2, 0), new Cell(2, 1))
                )
        );
        router = new GridRouter(demoScenario);
        energyEstimator = new EnergyEstimator(demoScenario, router);
    }

    @Test
    void bfsRespectsBidirectionalBlockedEdgesAndCellObstacles() {
        // (0,0)-(0,1) è bloccato: il percorso minimo deve aggirare via (1,0)->(1,1)->(0,1) (3 passi)
        Optional<List<Cell>> detour = router.shortestPath(new Cell(0, 0), new Cell(0, 1));
        assertThat(detour).isPresent();
        assertThat(detour.get()).hasSize(4); // 3 passi = 4 celle
        assertThat(detour.get().getFirst()).isEqualTo(new Cell(0, 0));
        assertThat(detour.get().getLast()).isEqualTo(new Cell(0, 1));

        // Verifica bidirezionalità: anche (0,1)->(0,0) richiede 3 passi
        assertThat(router.shortestDistance(new Cell(0, 1), new Cell(0, 0), MapConstraints.NONE))
                .hasValue(3);

        // Con cella bloccata (2,1), da (1,1) a (3,1) deve aggirare passando per y=2 o y=0 (4 passi)
        MapConstraints blockedMiddle = new MapConstraints(Set.of(new Cell(2, 1)), Set.of(), Set.of());
        assertThat(router.shortestDistance(new Cell(1, 1), new Cell(3, 1), blockedMiddle))
                .hasValue(4);
    }

    @Test
    void bfsReturnsEmptyWhenTargetIsUnreachable() {
        // Isola (0,0) bloccando (1,0) oltre all'arco statico (0,0)-(0,1)
        MapConstraints isolated = new MapConstraints(Set.of(new Cell(1, 0)), Set.of(), Set.of());
        assertThat(router.shortestPath(new Cell(0, 0), new Cell(3, 1), isolated)).isEmpty();

        // Destinazione stessa bloccata o fuori griglia
        assertThat(router.shortestPath(new Cell(0, 1), new Cell(1, 0), isolated)).isEmpty();
        assertThat(router.shortestPath(new Cell(0, 1), new Cell(9, 9), MapConstraints.NONE)).isEmpty();
    }

    @Test
    void energyEstimatorComputesFullCycleAndChecksExactBoundary() {
        // R1 (0,1) -> D-A (1,1) [1] -> P1 (3,1) [2] -> D-A (1,1) [2] -> Charger (0,2) [2] = 7 passi + riserva 3 = 10
        Optional<EnergyEstimate> estimateOpt = energyEstimator.estimateCycle(
                new Cell(0, 1), new Cell(1, 1), new Cell(3, 1), new Cell(1, 1), MapConstraints.NONE
        );
        assertThat(estimateOpt).isPresent();
        EnergyEstimate estimate = estimateOpt.get();

        assertThat(estimate.pickupSteps()).isEqualTo(1);
        assertThat(estimate.deliverySteps()).isEqualTo(2);
        assertThat(estimate.returnSteps()).isEqualTo(2);
        assertThat(estimate.chargeSteps()).isEqualTo(2);
        assertThat(estimate.estimatedDeliverySteps()).isEqualTo(3);
        assertThat(estimate.totalSteps()).isEqualTo(7);
        assertThat(estimate.requiredEnergy()).isEqualTo(10);

        // Valori limite: esattamente sufficiente (10) -> true; 1 unità sotto soglia (9) -> false
        assertThat(estimate.isFeasibleFor(10)).isTrue();
        assertThat(estimate.isFeasibleFor(9)).isFalse();
    }

    @Test
    void energyEstimatorRejectsCycleWhenChargerIsUnreachable() {
        // Isola la ricarica (0,2) bloccando (0,1) e (1,2)
        MapConstraints chargerUnreachable = new MapConstraints(
                Set.of(new Cell(0, 1), new Cell(1, 2)), Set.of(), Set.of()
        );
        Optional<EnergyEstimate> estimate = energyEstimator.estimateCycle(
                new Cell(1, 0), new Cell(1, 1), new Cell(3, 1), new Cell(1, 1), chargerUnreachable
        );
        assertThat(estimate).isEmpty();
    }
}
