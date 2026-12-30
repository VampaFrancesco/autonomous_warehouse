package it.se4as.warehouse.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.se4as.warehouse.model.Cell;
import it.se4as.warehouse.model.Edge;
import it.se4as.warehouse.model.OrderModels.MissionDto;
import it.se4as.warehouse.model.OrderModels.MissionEvent;
import it.se4as.warehouse.model.OrderModels.MissionEventType;
import it.se4as.warehouse.model.OrderModels.MissionStatus;
import it.se4as.warehouse.model.OrderModels.OrderPriority;
import it.se4as.warehouse.model.OrderModels.OrderRequest;
import it.se4as.warehouse.model.OrderModels.PlanRequest;
import it.se4as.warehouse.model.Protocol.CommandAction;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.CommandStatus;
import it.se4as.warehouse.model.Protocol.RobotStatus;
import it.se4as.warehouse.model.Protocol.SimulationEventDto;
import it.se4as.warehouse.model.Protocol.SimulationEventType;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import it.se4as.warehouse.simulator.SimulatorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class OrderPlanningIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SimulatorService simulator;

    @BeforeEach
    void resetRun() throws Exception {
        mockMvc.perform(post("/api/coordinator/reset").param("runId", "run-1"))
                .andExpect(status().isOk());
    }

    @Test
    void orderIngestionIdempotencyConflictAndValidationOverRest() throws Exception {
        OrderRequest order = new OrderRequest("run-1", "O-100", "A", OrderPriority.URGENT, 25L, 0L);
        String json = objectMapper.writeValueAsString(order);

        // Creazione iniziale -> 201 Created
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(SimulatorController.IDEMPOTENT_REPLAY_HEADER))
                .andExpect(jsonPath("$.replayed").value(false))
                .andExpect(jsonPath("$.order.orderId").value("O-100"))
                .andExpect(jsonPath("$.order.status").value("QUEUED"));

        // Invio identico -> 200 OK idempotente con X-Idempotent-Replay
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk())
                .andExpect(header().string(SimulatorController.IDEMPOTENT_REPLAY_HEADER, "true"))
                .andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.order.orderId").value("O-100"));

        // Stesso orderId con dati diversi -> 409 Conflict
        OrderRequest conflicting = new OrderRequest("run-1", "O-100", "B", OrderPriority.URGENT, 25L, 0L);
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(conflicting)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORDER_CONFLICT"));

        // Contenitore inesistente -> 400 Bad Request
        OrderRequest unknownContainer = new OrderRequest("run-1", "O-bad", "NOPE", OrderPriority.ORDINARY, 20L, 0L);
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(unknownContainer)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ORDER"));
    }

    @Test
    void fullRestOrderQueueingPriorityPlanningAndContainerReleaseFlow() throws Exception {
        verifySnapshotSync();

        // Accoda 3 ordini: 2 su A (conflitto contenitore), 1 su B
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new OrderRequest("run-1", "O-ord-A", "A", OrderPriority.ORDINARY, 15L, 0L))))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new OrderRequest("run-1", "O-urg-A", "A", OrderPriority.URGENT, 30L, 0L))))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new OrderRequest("run-1", "O-ord-B", "B", OrderPriority.ORDINARY, 20L, 5L))))
                .andExpect(status().isCreated());

        // Verifica ordinamento dinamico coda al tick 0 (urgente prima) e al tick 12 (O-ord-A promosso, O-ord-B no perché attende solo 7 tick)
        mockMvc.perform(get("/api/orders").param("runId", "run-1").param("currentTick", "0"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].orderId").value("O-urg-A"))
                .andExpect(jsonPath("$[1].orderId").value("O-ord-A"))
                .andExpect(jsonPath("$[2].orderId").value("O-ord-B"));

        mockMvc.perform(get("/api/orders").param("runId", "run-1").param("currentTick", "12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].orderId").value("O-ord-A"))
                .andExpect(jsonPath("$[1].orderId").value("O-urg-A"))
                .andExpect(jsonPath("$[2].orderId").value("O-ord-B"));

        // Pianifica al tick 0: assegna O-urg-A -> (R1, P1) e O-ord-B -> (R2, P2); O-ord-A resta in coda per mutua esclusione su A
        PlanRequest planReq = new PlanRequest("run-1", Set.of(), Set.of(), Set.of(), false);
        mockMvc.perform(post("/api/orders/plan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(planReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newlyAssigned", hasSize(2)))
                .andExpect(jsonPath("$.newlyAssigned[0].orderId").value("O-urg-A"))
                .andExpect(jsonPath("$.newlyAssigned[0].robotId").value("R1"))
                .andExpect(jsonPath("$.newlyAssigned[0].stationId").value("P1"))
                .andExpect(jsonPath("$.newlyAssigned[0].initialCommand.action").value("ASSIGN_MISSION"))
                .andExpect(jsonPath("$.newlyAssigned[1].orderId").value("O-ord-B"))
                .andExpect(jsonPath("$.newlyAssigned[1].robotId").value("R2"))
                .andExpect(jsonPath("$.newlyAssigned[1].stationId").value("P2"))
                .andExpect(jsonPath("$.remainingQueue", hasSize(1)))
                .andExpect(jsonPath("$.remainingQueue[0].orderId").value("O-ord-A"));

        // Retry identico di O-urg-A dopo assegnazione restituisce la stessa missione senza crearne una seconda
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new OrderRequest("run-1", "O-urg-A", "A", OrderPriority.URGENT, 30L, 0L))))
                .andExpect(status().isOk())
                .andExpect(header().string(SimulatorController.IDEMPOTENT_REPLAY_HEADER, "true"))
                .andExpect(jsonPath("$.mission.missionId").value("M-O-urg-A"));

        mockMvc.perform(get("/api/orders/missions").param("runId", "run-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));

        mockMvc.perform(post("/api/orders/missions/M-O-urg-A/complete").param("runId", "run-1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MISSION_NOT_RETURNED"));

        for (int tick = 0; tick < 15; tick++) {
            advanceTick();
        }
        mockMvc.perform(post("/api/orders/missions/M-O-urg-A/complete").param("runId", "run-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        verifySnapshotSync();
        mockMvc.perform(post("/api/orders/plan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(planReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newlyAssigned", hasSize(1)))
                .andExpect(jsonPath("$.newlyAssigned[0].orderId").value("O-ord-A"))
                .andExpect(jsonPath("$.newlyAssigned[0].robotId").value("R1"))
                .andExpect(jsonPath("$.newlyAssigned[0].stationId").value("P1"))
                .andExpect(jsonPath("$.remainingQueue", hasSize(0)));
    }

    @Test
    void duplicateOrderForACompletesOneMissionWithOneDeliveryAndOneReturn() throws Exception {
        verifySnapshotSync();
        String payload = objectMapper.writeValueAsString(
                new OrderRequest("run-1", "O-A", "A", OrderPriority.ORDINARY, 20L, 0L));
        mockMvc.perform(post("/api/orders").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/orders").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk())
                .andExpect(header().string(SimulatorController.IDEMPOTENT_REPLAY_HEADER, "true"));
        mockMvc.perform(post("/api/orders/plan"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newlyAssigned", hasSize(1)))
                .andExpect(jsonPath("$.newlyAssigned[0].missionId").value("M-O-A"));

        List<MissionStatus> phases = new ArrayList<>();
        List<Long> pickingTicks = new ArrayList<>();
        SnapshotDto snapshot = null;
        MissionDto mission = onlyMission();
        for (int tick = 0; tick < 15 && mission.status().isActive(); tick++) {
            snapshot = advanceTick();
            mission = onlyMission();
            phases.add(mission.status());
            var robot = snapshot.robotsById().get(mission.robotId());
            if (mission.status() == MissionStatus.PICKING) {
                pickingTicks.add(snapshot.tick());
                assertThat(robot.status()).isEqualTo(RobotStatus.PICKING);
                assertThat(robot.load()).isEqualTo("A");
                assertThat(mission.events()).isEmpty();
            }
        }

        assertThat(phases).containsSubsequence(MissionStatus.TO_DEPOT, MissionStatus.TO_STATION,
                MissionStatus.PICKING, MissionStatus.RETURNING, MissionStatus.COMPLETED);
        assertThat(pickingTicks).hasSize(2);
        assertThat(mission.status()).isEqualTo(MissionStatus.COMPLETED);
        assertThat(mission.events()).containsExactly(
                new MissionEvent(MissionEventType.DELIVERY_CONFIRMED, pickingTicks.getFirst() + 2, new Cell(3, 1)),
                new MissionEvent(MissionEventType.CONTAINER_RETURNED, snapshot.tick(), new Cell(1, 1)));
        var robot = snapshot.robotsById().get(mission.robotId());
        assertThat(robot.position().toCell()).isEqualTo(new Cell(1, 1));
        assertThat(robot.load()).isNull();

        mockMvc.perform(post("/api/orders").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order.status").value("COMPLETED"))
                .andExpect(jsonPath("$.mission.missionId").value("M-O-A"));
        advanceTick();
        assertThat(onlyMission()).isEqualTo(mission);
    }

    @Test
    void scheduledCellClosureChangesRouteBeforeTheTickCommandsRun() throws Exception {
        orderAAndPlan("P1");
        var closed = new Cell(2, 1);
        schedule(new SimulationEventDto(SimulationEventType.CELL_CLOSURE, 3L, closed, null, null, null));

        advanceTick();
        var before = advanceTick();
        assertThat(before.blockedCells()).isEmpty();
        assertThat(before.robotsById().get("R1").load()).isEqualTo("A");

        var detour = List.of(new Cell(1, 2), new Cell(2, 2), new Cell(3, 2), new Cell(3, 1));
        for (Cell expected : detour) {
            var snapshot = advanceTick();
            var robot = snapshot.robotsById().get("R1");
            assertThat(snapshot.blockedCells()).containsExactly(closed);
            assertThat(robot.position().toCell()).isEqualTo(expected);
            assertThat(robot.lastResult().status()).isEqualTo(CommandStatus.EXECUTED);
            assertThat(robot.lastResult().tick()).isEqualTo(snapshot.tick());
        }
        assertThat(onlyMission().deliveryPath()).containsExactly(
                new Cell(1, 1), new Cell(1, 2), new Cell(2, 2), new Cell(3, 2), new Cell(3, 1));

        for (int tick = 7; tick <= 14; tick++) {
            advanceTick();
        }
        MissionDto completed = onlyMission();
        assertThat(completed.status()).isEqualTo(MissionStatus.COMPLETED);
        assertThat(completed.events()).containsExactly(
                new MissionEvent(MissionEventType.DELIVERY_CONFIRMED, 9L, new Cell(3, 1)),
                new MissionEvent(MissionEventType.CONTAINER_RETURNED, 14L, new Cell(1, 1)));
    }

    @Test
    void closingStationBeforePickingPreventsServiceAndNewAssignmentsThere() throws Exception {
        orderAAndPlan("P1");
        schedule(new SimulationEventDto(SimulationEventType.STATION_CLOSURE, 5L, null, "P1", null, null));
        for (int tick = 1; tick <= 4; tick++) {
            assertThat(advanceTick().unavailableStations()).isEmpty();
        }
        assertThat(advanceTick().unavailableStations()).containsExactly("P1");
        assertThat(onlyMission().status()).isEqualTo(MissionStatus.SUSPENDED);
        var serviceCommand = new CommandDto("run-1", "R1", "closed-station", 1L, 5L,
                CommandAction.START_SERVICE, "M-O-A", null);
        mockMvc.perform(post("/api/simulator/commands").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(serviceCommand)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        resetRun();
        schedule(new SimulationEventDto(SimulationEventType.STATION_CLOSURE, 1L, null, "P1", null, null));
        advanceTick();
        orderAAndPlan("P2");
    }

    @Test
    void suspendsAfterThreeWaitsAndResumesWhenAPathOpens() throws Exception {
        orderAAndPlan("P1");
        advanceTick();
        advanceTick();
        Set<Cell> closed = Set.of(new Cell(0, 1), new Cell(2, 1), new Cell(1, 0), new Cell(1, 2));
        for (Cell cell : closed) {
            schedule(new SimulationEventDto(SimulationEventType.CELL_CLOSURE, 3L, cell, null, null, null));
        }
        for (int tick = 3; tick <= 5; tick++) {
            var robot = advanceTick().robotsById().get("R1");
            assertThat(robot.status()).isEqualTo(RobotStatus.WAITING);
            assertThat(onlyMission().status()).isEqualTo(MissionStatus.TO_STATION);
        }
        var suspended = advanceTick().robotsById().get("R1");
        assertThat(onlyMission().status()).isEqualTo(MissionStatus.SUSPENDED);
        assertThat(advanceTick().robotsById().get("R1").lastResult()).isEqualTo(suspended.lastResult());

        simulator.setBlockedCells(Set.of(new Cell(0, 1), new Cell(2, 1), new Cell(1, 0)));
        assertThat(advanceTick().robotsById().get("R1").position().toCell()).isEqualTo(new Cell(1, 2));
        assertThat(onlyMission().status()).isEqualTo(MissionStatus.TO_STATION);
    }

    @Test
    void retreatsWhenThereIsRoomToMoveButTheDestinationIsCutOff() throws Exception {
        orderAAndPlan("P1");
        advanceTick();
        advanceTick();
        simulator.setBlockedCells(Set.of(new Cell(2, 1), new Cell(3, 0), new Cell(3, 2)));
        for (int tick = 3; tick <= 5; tick++) {
            assertThat(advanceTick().robotsById().get("R1").position().toCell()).isEqualTo(new Cell(1, 1));
        }
        assertThat(advanceTick().robotsById().get("R1").position().toCell()).isEqualTo(new Cell(0, 1));
        assertThat(onlyMission().status()).isEqualTo(MissionStatus.TO_STATION);
    }

    @Test
    void keepsTheDepotAsTheReturnTargetAfterReroutingFromMidJourney() throws Exception {
        orderAAndPlan("P1");
        advanceTick();
        advanceTick();
        assertThat(advanceTick().robotsById().get("R1").position().toCell()).isEqualTo(new Cell(2, 1));
        simulator.setBlockedEdges(Set.of(new Edge(new Cell(2, 1), new Cell(3, 1))));
        assertThat(advanceTick().robotsById().get("R1").position().toCell()).isEqualTo(new Cell(2, 2));
        assertThat(onlyMission().deliveryPath().getFirst()).isEqualTo(new Cell(2, 1));
        for (int tick = 5; tick <= 14; tick++) {
            advanceTick();
        }
        assertThat(onlyMission().status()).isEqualTo(MissionStatus.COMPLETED);
        assertThat(onlyMission().events().getLast().cell()).isEqualTo(new Cell(1, 1));
    }

    private void orderAAndPlan(String stationId) throws Exception {
        var order = new OrderRequest("run-1", "O-A", "A", OrderPriority.ORDINARY, 30L, 0L);
        mockMvc.perform(post("/api/orders").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(order)))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/orders/plan"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newlyAssigned[0].stationId").value(stationId));
    }

    private void schedule(SimulationEventDto event) throws Exception {
        mockMvc.perform(post("/api/coordinator/events").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(event)))
                .andExpect(status().isNoContent());
    }

    private void verifySnapshotSync() throws Exception {
        byte[] snapshot = mockMvc.perform(get("/api/simulator/snapshot"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        mockMvc.perform(get("/api/coordinator/runs/run-1/snapshot"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().json(
                        new String(snapshot, java.nio.charset.StandardCharsets.UTF_8)));
    }

    private SnapshotDto advanceTick() throws Exception {
        byte[] response = mockMvc.perform(post("/api/coordinator/tick"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        return objectMapper.readValue(response, SnapshotDto.class);
    }

    private MissionDto onlyMission() throws Exception {
        byte[] response = mockMvc.perform(get("/api/orders/missions"))
                .andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(1)))
                .andReturn().getResponse().getContentAsByteArray();
        return objectMapper.readValue(response, MissionDto[].class)[0];
    }
}
