package it.se4as.warehouse.planning;

import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Depot;
import it.se4as.warehouse.components.Edge;
import it.se4as.warehouse.components.Robot;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.components.Station;
import it.se4as.warehouse.coordinator.CoordinatorService;
import it.se4as.warehouse.coordinator.SimulatorClient;
import it.se4as.warehouse.orders.OrderModels.MissionDto;
import it.se4as.warehouse.orders.OrderModels.OrderDto;
import it.se4as.warehouse.orders.OrderModels.OrderPriority;
import it.se4as.warehouse.orders.OrderModels.OrderRequest;
import it.se4as.warehouse.orders.OrderModels.OrderSubmissionResponse;
import it.se4as.warehouse.orders.OrderModels.PlanResponse;
import it.se4as.warehouse.protocol.Protocol.CommandAction;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.PositionDto;
import it.se4as.warehouse.protocol.Protocol.RobotStatus;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import it.se4as.warehouse.protocol.ProtocolExceptionHandler.ProtocolException;
import it.se4as.warehouse.protocol.ProtocolValidator;
import it.se4as.warehouse.routing.GridRouter;
import it.se4as.warehouse.routing.GridRouter.MapConstraints;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderPlanningServiceTest {

    private Scenario scenario;
    private OrderPlanningService service;

    @BeforeEach
    void setUp() {
        scenario = new Scenario(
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
        service = createService(scenario);
    }

    private static OrderPlanningService createService(Scenario s) {
        ProtocolValidator validator = new ProtocolValidator();
        GridRouter router = new GridRouter(s);
        EnergyEstimator estimator = new EnergyEstimator(s, router);
        SimulatorClient unusedClient = new SimulatorClient() {
            @Override
            public SnapshotDto fetchSnapshot() { throw new UnsupportedOperationException(); }
            @Override
            public SnapshotDto advanceTick() { throw new UnsupportedOperationException(); }
            @Override
            public SnapshotDto reset(String runId) { throw new UnsupportedOperationException(); }
            @Override
            public CommandResultDto sendCommand(CommandDto command) { throw new UnsupportedOperationException(); }
        };
        CoordinatorService coordinator = new CoordinatorService(unusedClient, validator, s);
        return new OrderPlanningService(s, estimator, coordinator, validator);
    }

    @Test
    void identicalDuplicateOrderIsIdempotentAndProducesSingleMission() {
        OrderRequest req = new OrderRequest("run-1", "O1", "A", OrderPriority.URGENT, 20L, 0L);

        OrderSubmissionResponse first = service.submitOrder(req);
        OrderSubmissionResponse duplicateBeforePlan = service.submitOrder(req);
        assertThat(first.replayed()).isFalse();
        assertThat(duplicateBeforePlan.replayed()).isTrue();
        assertThat(duplicateBeforePlan.order()).isEqualTo(first.order());

        PlanResponse plan = service.planAssignments(demoSnapshot("run-1", 0L, 30, 30));
        assertThat(plan.newlyAssigned()).hasSize(1);
        MissionDto mission = plan.newlyAssigned().getFirst();

        // Retry identico anche dopo l'assegnazione (anche con arrivalTick omesso) -> stessa missione, nessun duplicato
        OrderSubmissionResponse duplicateAfterPlan = service.submitOrder(
                new OrderRequest("run-1", "O1", "A", OrderPriority.URGENT, 20L, null)
        );
        assertThat(duplicateAfterPlan.replayed()).isTrue();
        assertThat(duplicateAfterPlan.mission()).isEqualTo(mission);
        assertThat(service.missions("run-1")).hasSize(1);
    }

    @Test
    void rejectsOrderIdReuseWithDifferentDataAndMalformedOrders() {
        service.submitOrder(new OrderRequest("run-1", "O1", "A", OrderPriority.ORDINARY, 20L, 0L));

        // Contenitore diverso -> 409
        assertThatThrownBy(() -> service.submitOrder(
                new OrderRequest("run-1", "O1", "B", OrderPriority.ORDINARY, 20L, 0L)))
                .isInstanceOf(ProtocolException.class)
                .extracting("code").isEqualTo("ORDER_CONFLICT");

        // Priorità diversa -> 409
        assertThatThrownBy(() -> service.submitOrder(
                new OrderRequest("run-1", "O1", "A", OrderPriority.URGENT, 20L, 0L)))
                .isInstanceOf(ProtocolException.class)
                .extracting("code").isEqualTo("ORDER_CONFLICT");

        // Scadenza diversa -> 409
        assertThatThrownBy(() -> service.submitOrder(
                new OrderRequest("run-1", "O1", "A", OrderPriority.ORDINARY, 15L, 0L)))
                .isInstanceOf(ProtocolException.class)
                .extracting("code").isEqualTo("ORDER_CONFLICT");

        // Contenitore inesistente -> 400
        assertThatThrownBy(() -> service.submitOrder(
                new OrderRequest("run-1", "O-bad-container", "Z", OrderPriority.ORDINARY, 20L, 0L)))
                .isInstanceOf(ProtocolException.class)
                .extracting("code").isEqualTo("INVALID_ORDER");

        // Campi obbligatori mancanti / negativi -> 400
        assertThatThrownBy(() -> service.submitOrder(
                new OrderRequest("run-1", " ", "A", null, -1L, -2L)))
                .isInstanceOf(ProtocolException.class)
                .extracting("code").isEqualTo("INVALID_ORDER");
    }

    @Test
    void prioritizesUrgentAndAntiStarvationOrdinaryDynamicallyWithTieBreakers() {
        // O-old-ord: ordinario arrivato a tick 0, deadline 15 -> a tick 11 NON promosso, a tick 12 PROMOSSO!
        service.submitOrder(new OrderRequest("run-1", "O-old-ord", "A", OrderPriority.ORDINARY, 15L, 0L));
        // O-urgent-late: urgente arrivato a tick 5, deadline 30
        service.submitOrder(new OrderRequest("run-1", "O-urgent-late", "B", OrderPriority.URGENT, 30L, 5L));
        // Spareggi: stessa priorità ORDINARY, stessa deadline 25, arrivalTick diversi / uguali
        service.submitOrder(new OrderRequest("run-1", "O-tie-b", "A", OrderPriority.ORDINARY, 25L, 4L));
        service.submitOrder(new OrderRequest("run-1", "O-tie-a", "B", OrderPriority.ORDINARY, 25L, 4L));
        service.submitOrder(new OrderRequest("run-1", "O-tie-older", "A", OrderPriority.ORDINARY, 25L, 3L));

        // Al tick 11: O-old-ord ha atteso 11 tick (< 12) -> O-urgent-late precede tutti
        List<OrderDto> atTick11 = service.prioritizedQueue("run-1", 11L);
        assertThat(atTick11).extracting(OrderDto::orderId)
                .containsExactly("O-urgent-late", "O-old-ord", "O-tie-older", "O-tie-a", "O-tie-b");

        // Al tick 12: O-old-ord ha atteso 12 tick (>= 12) -> entra in fascia alta e batte O-urgent-late per scadenza (15 < 30)!
        List<OrderDto> atTick12 = service.prioritizedQueue("run-1", 12L);
        assertThat(atTick12).extracting(OrderDto::orderId)
                .containsExactly("O-old-ord", "O-urgent-late", "O-tie-older", "O-tie-a", "O-tie-b");
    }

    @Test
    void enforcesContainerMutualExclusionAcrossOrdersTelemetryAndConcurrency() throws Exception {
        // Due ordini distinti sullo stesso contenitore A + un ordine sul contenitore B
        service.submitOrder(new OrderRequest("run-1", "O-A1", "A", OrderPriority.URGENT, 10L, 0L));
        service.submitOrder(new OrderRequest("run-1", "O-A2", "A", OrderPriority.URGENT, 15L, 0L));
        service.submitOrder(new OrderRequest("run-1", "O-B1", "B", OrderPriority.ORDINARY, 20L, 0L));

        SnapshotDto snap = demoSnapshot("run-1", 0L, 30, 30);

        // Esecuzione concorrente della pianificazione: un solo robot può prenotare A, l'altro prende B
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<PlanResponse>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                Callable<PlanResponse> task = () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return service.planAssignments(snap);
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<PlanResponse> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
        }

        List<MissionDto> missions = service.missions("run-1");
        assertThat(missions).hasSize(2);
        assertThat(missions).extracting(MissionDto::orderId).containsExactlyInAnyOrder("O-A1", "O-B1");
        assertThat(missions).extracting(MissionDto::containerId).doesNotHaveDuplicates();
        assertThat(service.prioritizedQueue("run-1", 0L)).extracting(OrderDto::orderId).containsExactly("O-A2");

        // Anche un contenitore già trasportato da un robot in telemetria (load="A") non può essere assegnato
        service.clearAll();
        service.submitOrder(new OrderRequest("run-2", "O-A-carried", "A", OrderPriority.URGENT, 10L, 0L));
        SnapshotDto carryingA = new SnapshotDto("run-2", 1L, 1L, 2L, List.of(
                new RobotTelemetryDto("R1", new PositionDto(2, 1), 25, RobotStatus.CARRYING, "A", null),
                new RobotTelemetryDto("R2", new PositionDto(0, 0), 30, RobotStatus.IDLE, null, null)
        ));
        PlanResponse blockedByLoad = service.planAssignments(carryingA);
        assertThat(blockedByLoad.newlyAssigned()).isEmpty();
        assertThat(blockedByLoad.remainingQueue()).extracting(OrderDto::orderId).containsExactly("O-A-carried");
    }

    @Test
    void selectsClosestDeliveryPairAndBreaksTiesDeterministicallyByRobotAndStationId() {
        // Caso 1: su scenario demo, per A (1,1): (R1,P1) ha consegna=3 vs (R2,P1)=4, (R1,P2)=4
        service.submitOrder(new OrderRequest("run-1", "O-A", "A", OrderPriority.URGENT, 20L, 0L));
        PlanResponse demoPlan = service.planAssignments(demoSnapshot("run-1", 0L, 30, 30));
        MissionDto assigned = demoPlan.newlyAssigned().getFirst();
        assertThat(assigned.robotId()).isEqualTo("R1");
        assertThat(assigned.stationId()).isEqualTo("P1");
        assertThat(assigned.estimatedDeliverySteps()).isEqualTo(3);
        assertThat(assigned.estimatedTotalEnergy()).isEqualTo(10);
        assertThat(assigned.initialCommand().action()).isEqualTo(CommandAction.ASSIGN_MISSION);
        assertThat(assigned.initialCommand().planVersion()).isEqualTo(1L);

        // Caso 2: spareggio deterministico su robotId e stationId (anche se R2 e P2 compaiono prima!)
        Scenario symmetric = new Scenario(
                4, 4, 1, 30, 1, 3, 5, 2,
                new Cell(0, 0),
                new Cell(0, 3),
                List.of(new Robot("R2", new Cell(1, 0)), new Robot("R1", new Cell(0, 1))),
                List.of(new Depot("D-A", "A", new Cell(1, 1))),
                List.of(new Station("P2", new Cell(1, 2)), new Station("P1", new Cell(2, 1))),
                List.of()
        );
        OrderPlanningService symService = createService(symmetric);
        symService.submitOrder(new OrderRequest("run-sym", "O-tie", "A", OrderPriority.URGENT, 10L, 0L));

        // Sia R2 (1,0) sia R1 (0,1) distano 1 da D-A (1,1); sia P2 (1,2) sia P1 (2,1) distano 1 da D-A (1,1) -> tutti consegna=2
        SnapshotDto symSnap = new SnapshotDto("run-sym", 0L, 1L, 1L, List.of(
                new RobotTelemetryDto("R2", new PositionDto(1, 0), 30, RobotStatus.IDLE, null, null),
                new RobotTelemetryDto("R1", new PositionDto(0, 1), 30, RobotStatus.IDLE, null, null)
        ));
        MissionDto tieWinner = symService.planAssignments(symSnap).newlyAssigned().getFirst();
        assertThat(tieWinner.robotId()).isEqualTo("R1");
        assertThat(tieWinner.stationId()).isEqualTo("P1");
        assertThat(tieWinner.estimatedDeliverySteps()).isEqualTo(2);
    }

    @Test
    void enforcesEnergyBoundaryIncludingReturnChargerAndReserve() {
        // Per A (1,1), coppia (R1(0,1), P1(3,1)): 1 + 2 + 2 + 2 = 7 passi + riserva 3 = 10
        // Coppia (R2(0,0), P1(3,1)): 2 + 2 + 2 + 2 = 8 passi + riserva 3 = 11
        service.submitOrder(new OrderRequest("run-1", "O-energy", "A", OrderPriority.URGENT, 20L, 0L));

        // 1 unità sotto la soglia per entrambi (R1=9 < 10, R2=10 < 11) -> rifiutato / resta in coda
        PlanResponse insufficient = service.planAssignments(demoSnapshot("run-1", 0L, 9, 10));
        assertThat(insufficient.newlyAssigned()).isEmpty();
        assertThat(insufficient.remainingQueue()).extracting(OrderDto::orderId).containsExactly("O-energy");

        // Esattamente alla soglia per R1 (R1=10 == 10, R2=10 < 11) -> accettato per (R1, P1)
        PlanResponse exactBoundary = service.planAssignments(demoSnapshot("run-1", 1L, 10, 10));
        assertThat(exactBoundary.newlyAssigned()).hasSize(1);
        assertThat(exactBoundary.newlyAssigned().getFirst().robotId()).isEqualTo("R1");
        assertThat(exactBoundary.newlyAssigned().getFirst().stationId()).isEqualTo("P1");
        assertThat(exactBoundary.newlyAssigned().getFirst().estimatedTotalEnergy()).isEqualTo(10);

        // Postazione P1 indisponibile -> R1 su P2 richiede 12; con energia 11 non basta, con 12 sì
        service.clearAll();
        service.submitOrder(new OrderRequest("run-1", "O-p2", "A", OrderPriority.URGENT, 20L, 0L));
        MapConstraints p1Down = new MapConstraints(Set.of(), Set.of(), Set.of("P1"));
        assertThat(service.planAssignments(demoSnapshot("run-1", 0L, 11, 11), p1Down).newlyAssigned()).isEmpty();
        MissionDto onP2 = service.planAssignments(demoSnapshot("run-1", 1L, 12, 11), p1Down).newlyAssigned().getFirst();
        assertThat(onP2.robotId()).isEqualTo("R1");
        assertThat(onP2.stationId()).isEqualTo("P2");
        assertThat(onP2.estimatedTotalEnergy()).isEqualTo(12);
    }

    private static SnapshotDto demoSnapshot(String runId, long tick, int energyR1, int energyR2) {
        return new SnapshotDto(runId, tick, 1L, tick + 1, List.of(
                new RobotTelemetryDto("R1", new PositionDto(0, 1), energyR1, RobotStatus.IDLE, null, null),
                new RobotTelemetryDto("R2", new PositionDto(0, 0), energyR2, RobotStatus.IDLE, null, null)
        ));
    }
}
