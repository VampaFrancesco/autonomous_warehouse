package it.se4as.warehouse;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.se4as.warehouse.coordinator.CoordinatorService;
import it.se4as.warehouse.orders.OrderModels.OrderPriority;
import it.se4as.warehouse.orders.OrderModels.OrderRequest;
import it.se4as.warehouse.orders.OrderModels.PlanRequest;
import it.se4as.warehouse.planning.OrderPlanningService;
import it.se4as.warehouse.simulator.SimulatorController;
import it.se4as.warehouse.simulator.SimulatorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Set;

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
    private SimulatorService simulatorService;

    @Autowired
    private CoordinatorService coordinatorService;

    @Autowired
    private OrderPlanningService orderPlanningService;

    @BeforeEach
    void resetAll() {
        simulatorService.reset("run-1");
        coordinatorService.clearAll();
        orderPlanningService.clearAll();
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
        // Acquisisce lo snapshot iniziale del simulatore nel coordinatore
        String snapshotJson = mockMvc.perform(get("/api/simulator/snapshot"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        mockMvc.perform(post("/api/coordinator/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(snapshotJson))
                .andExpect(status().isOk());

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

        // Completando M-O-urg-A, contenitore A + R1 + P1 si liberano e la pianificazione successiva assegna O-ord-A
        mockMvc.perform(post("/api/orders/missions/M-O-urg-A/complete").param("runId", "run-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));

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
}
