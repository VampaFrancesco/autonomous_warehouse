package it.se4as.warehouse;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.coordinator.CoordinatedSimulation;
import it.se4as.warehouse.coordinator.CoordinatedSimulationController;
import it.se4as.warehouse.coordinator.CoordinatorService;
import it.se4as.warehouse.coordinator.CoordinatorService.CommandDispatchResponseDto;
import it.se4as.warehouse.coordinator.CoordinatorService.DiscrepancyType;
import it.se4as.warehouse.coordinator.CoordinatorService.ReconciliationStatus;
import it.se4as.warehouse.coordinator.CoordinatorService.SnapshotIngestionResponseDto;
import it.se4as.warehouse.coordinator.RestSimulatorClient;
import it.se4as.warehouse.orders.OrderModels.OrderPriority;
import it.se4as.warehouse.orders.OrderModels.OrderRequest;
import it.se4as.warehouse.planning.EnergyEstimator;
import it.se4as.warehouse.planning.OrderPlanningService;
import it.se4as.warehouse.protocol.Protocol.CommandAction;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.PositionDto;
import it.se4as.warehouse.protocol.Protocol.RejectionReason;
import it.se4as.warehouse.protocol.Protocol.RobotStatus;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.protocol.Protocol.SimulationEventDto;
import it.se4as.warehouse.protocol.Protocol.SimulationEventType;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import it.se4as.warehouse.protocol.ProtocolValidator;
import it.se4as.warehouse.routing.GridRouter;
import it.se4as.warehouse.simulator.SimulatorController;
import it.se4as.warehouse.simulator.SimulatorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
class WarehouseProtocolIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SimulatorService simulatorService;

    @Autowired
    private CoordinatorService coordinatorService;

    @Autowired
    private Scenario scenario;

    @BeforeEach
    void resetState() {
        simulatorService.reset("run-1");
        coordinatorService.clearAll();
    }

    @Test
    void simulatorExposesInitialSnapshotAndEnforcesIdempotentCommandsOverRest() throws Exception {
        mockMvc.perform(get("/api/simulator/snapshot"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").value("run-1"))
                .andExpect(jsonPath("$.tick").value(0))
                .andExpect(jsonPath("$.mapVersion").value(1))
                .andExpect(jsonPath("$.sequence").value(1))
                .andExpect(jsonPath("$.robots", hasSize(2)))
                .andExpect(jsonPath("$.robots[0].robotId").value("R1"))
                .andExpect(jsonPath("$.robots[0].position.x").value(0))
                .andExpect(jsonPath("$.robots[0].position.y").value(1))
                .andExpect(jsonPath("$.robots[0].energy").value(30));

        CommandDto move = new CommandDto(
                "run-1", "R1", "cmd-move-1", 1L, 0L, CommandAction.MOVE, "M-1", new PositionDto(1, 1)
        );
        String payload = objectMapper.writeValueAsString(move);

        MvcResult firstResponse = mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(SimulatorController.IDEMPOTENT_REPLAY_HEADER))
                .andExpect(jsonPath("$.commandId").value("cmd-move-1"))
                .andExpect(jsonPath("$.status").value("EXECUTED"))
                .andReturn();

        MvcResult replayResponse = mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(header().string(SimulatorController.IDEMPOTENT_REPLAY_HEADER, "true"))
                .andReturn();

        assertThat(replayResponse.getResponse().getContentAsString())
                .isEqualTo(firstResponse.getResponse().getContentAsString());

        mockMvc.perform(get("/api/simulator/snapshot"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.robots[0].position.x").value(1))
                .andExpect(jsonPath("$.robots[0].position.y").value(1))
                .andExpect(jsonPath("$.robots[0].energy").value(29))
                .andExpect(jsonPath("$.robots[0].lastResult.commandId").value("cmd-move-1"));
    }

    @Test
    void simulatorRejectsExpiredTickStalePlanAndInvalidCommandsWithUniformStatuses() throws Exception {
        CommandDto plan2 = new CommandDto("run-1", "R1", "cmd-v2", 2L, 0L, CommandAction.WAIT, null, null);
        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(plan2)))
                .andExpect(status().isOk());

        CommandDto stalePlan = new CommandDto("run-1", "R2", "cmd-v1", 1L, 0L, CommandAction.WAIT, null, null);
        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(stalePlan)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value(RejectionReason.STALE_PLAN_VERSION.name()));

        mockMvc.perform(post("/api/simulator/tick"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tick").value(1))
                .andExpect(jsonPath("$.sequence").value(2));

        CommandDto expired = new CommandDto("run-1", "R1", "cmd-expired", 2L, 0L, CommandAction.WAIT, null, null);
        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(expired)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value(RejectionReason.EXPIRED_TICK.name()));

        CommandDto missingDest = new CommandDto("run-1", "R1", "cmd-missing-dest", 2L, 1L, CommandAction.MOVE, null, null);
        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(missingDest)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value(RejectionReason.MISSING_DESTINATION.name()));

        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"runId\":\"run-1\",\"action\":\"MOVE\""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_JSON"));
    }

    @Test
    void coordinatorRejectsMalformedDuplicateAndOutOfOrderSnapshotsOverRest() throws Exception {
        SnapshotDto first = new SnapshotDto(
                "run-1", 1L, 1L, 2L,
                List.of(new RobotTelemetryDto("R1", new PositionDto(1, 1), 29, RobotStatus.MOVING, null, null))
        );
        mockMvc.perform(post("/api/coordinator/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(first)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(true))
                .andExpect(jsonPath("$.sequence").value(2));

        mockMvc.perform(post("/api/coordinator/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"runId\":\"run-1\",\"tick\":"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_JSON"));

        SnapshotDto negativeEnergy = new SnapshotDto(
                "run-1", 2L, 1L, 3L,
                List.of(new RobotTelemetryDto("R1", new PositionDto(2, 1), -1, RobotStatus.MOVING, null, null))
        );
        mockMvc.perform(post("/api/coordinator/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(negativeEnergy)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MALFORMED_SNAPSHOT"))
                .andExpect(jsonPath("$.details[0]", containsString("energy")));

        mockMvc.perform(post("/api/coordinator/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(first)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUPLICATE_SNAPSHOT"));

        SnapshotDto outOfOrder = new SnapshotDto(
                "run-1", 2L, 1L, 1L,
                List.of(new RobotTelemetryDto("R1", new PositionDto(0, 1), 30, RobotStatus.IDLE, null, null))
        );
        mockMvc.perform(post("/api/coordinator/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(outOfOrder)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OUT_OF_ORDER_SNAPSHOT"));

        mockMvc.perform(get("/api/coordinator/runs/run-1/snapshot"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tick").value(1))
                .andExpect(jsonPath("$.sequence").value(2))
                .andExpect(jsonPath("$.robots[0].position.x").value(1))
                .andExpect(jsonPath("$.robots[0].energy").value(29));

        mockMvc.perform(get("/api/coordinator/runs/run-inesistente/snapshot"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RUN_NOT_FOUND"));

        CommandDto invalidPick = new CommandDto("run-1", "R1", "cmd-bad-pick", 1L, 1L, CommandAction.PICK, null, null);
        mockMvc.perform(post("/api/coordinator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(invalidPick)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(RejectionReason.MISSING_MISSION_ID.name()));
    }

    @Test
    void coordinatorReconcilesCommandResultWithSubsequentSnapshotOverRest() throws Exception {
        String initialJson = mockMvc.perform(get("/api/simulator/snapshot"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        mockMvc.perform(post("/api/coordinator/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(initialJson))
                .andExpect(status().isOk());

        CommandDto move = new CommandDto("run-1", "R1", "cmd-sync-1", 1L, 0L, CommandAction.MOVE, "M-1", new PositionDto(1, 1));
        String resultJson = mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(move)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        coordinatorService.recordDispatchedCommand(move, objectMapper.readValue(resultJson, CommandResultDto.class));

        String nextSnapshotJson = mockMvc.perform(post("/api/simulator/tick"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        mockMvc.perform(post("/api/coordinator/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(nextSnapshotJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allSynchronized").value(true))
                .andExpect(jsonPath("$.reconciliations", hasSize(1)))
                .andExpect(jsonPath("$.reconciliations[0].status").value(ReconciliationStatus.CONFIRMED.name()));

        mockMvc.perform(get("/api/coordinator/runs/run-1/reconciliations/cmd-sync-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.observedTick").value(1));

        CommandDto secondMove = new CommandDto("run-1", "R1", "cmd-sync-2", 1L, 1L, CommandAction.MOVE, "M-1", new PositionDto(2, 1));
        CommandResultDto declaredSecond = CommandResultDto.executed(secondMove, 1L, "Robot spostato");
        coordinatorService.recordDispatchedCommand(secondMove, declaredSecond);

        SnapshotDto inconsistentSnapshot = new SnapshotDto(
                "run-1", 2L, 1L, 3L,
                List.of(new RobotTelemetryDto("R1", new PositionDto(1, 1), 29, RobotStatus.MOVING, null, declaredSecond))
        );
        mockMvc.perform(post("/api/coordinator/snapshots")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(inconsistentSnapshot)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.allSynchronized").value(false))
                .andExpect(jsonPath("$.reconciliations[0].status").value(ReconciliationStatus.DISCREPANCY.name()))
                .andExpect(jsonPath("$.reconciliations[0].discrepancies[0].type")
                        .value(DiscrepancyType.POSITION_MISMATCH.name()));
    }

    @Test
    void coordinatorApiForwardsScheduledClosureBeforePlanningTheRemoteTick() throws Exception {
        var client = new RestSimulatorClient(RestClient.builder().baseUrl("http://localhost:" + port).build(), objectMapper);
        var validator = new ProtocolValidator();
        var coordinator = new CoordinatorService(client, validator, scenario);
        var planning = new OrderPlanningService(scenario, new EnergyEstimator(scenario, new GridRouter(scenario)),
                coordinator, validator);
        var simulation = new CoordinatedSimulation(client, coordinator, planning);
        var api = MockMvcBuilders.standaloneSetup(new CoordinatedSimulationController(simulation)).build();

        simulation.reset("run-e2e");
        planning.submitOrder(new OrderRequest("run-e2e", "O-A", "A", OrderPriority.ORDINARY, 20L, 0L));
        planning.planAssignments(client.fetchSnapshot());

        var event = new SimulationEventDto(SimulationEventType.CELL_CLOSURE, 3L,
                new Cell(2, 1), null, null, null);
        api.perform(post("/api/coordinator/events").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(event)))
                .andExpect(status().isNoContent());

        assertThat(simulation.advanceTick().blockedCells()).isEmpty();
        assertThat(simulation.advanceTick().robotsById().get("R1").load()).isEqualTo("A");
        var tick = simulation.advanceTick();
        assertThat(tick.tick()).isEqualTo(3L);
        assertThat(tick.blockedCells()).containsExactly(new Cell(2, 1));
        var robot = tick.robotsById().get("R1");
        assertThat(robot.position().toCell()).isEqualTo(new Cell(1, 2));
        assertThat(robot.lastResult().status()).isEqualTo(CommandStatus.EXECUTED);
    }

    @Test
    void coordinatorAndSimulatorSynchronizeEndToEndOverHttpJson() {
        simulatorService.reset("run-e2e");
        RestClient restClient = RestClient.builder().baseUrl("http://localhost:" + port).build();
        CoordinatorService remoteCoordinator = new CoordinatorService(
                new RestSimulatorClient(restClient, objectMapper),
                new ProtocolValidator(),
                scenario
        );

        SnapshotIngestionResponseDto initialSync = remoteCoordinator.syncFromSimulator();
        assertThat(initialSync.accepted()).isTrue();
        assertThat(initialSync.runId()).isEqualTo("run-e2e");

        CommandDto move = new CommandDto("run-e2e", "R1", "cmd-e2e-1", 1L, 0L, CommandAction.MOVE, "M-1", new PositionDto(1, 1));
        CommandDispatchResponseDto firstDispatch = remoteCoordinator.dispatchCommand(move);
        CommandDispatchResponseDto retryDispatch = remoteCoordinator.dispatchCommand(move);
        assertThat(firstDispatch.result().status()).isEqualTo(CommandStatus.EXECUTED);
        assertThat(retryDispatch.result()).isEqualTo(firstDispatch.result());

        simulatorService.advanceTick();
        SnapshotIngestionResponseDto synced = remoteCoordinator.syncFromSimulator();
        assertThat(synced.allSynchronized()).isTrue();
        assertThat(synced.reconciliations().getFirst().status()).isEqualTo(ReconciliationStatus.CONFIRMED);
        assertThat(remoteCoordinator.latestSnapshot("run-e2e").robotsById().get("R1").energy()).isEqualTo(29);
    }
}
