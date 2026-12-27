package it.se4as.warehouse;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Depot;
import it.se4as.warehouse.components.Edge;
import it.se4as.warehouse.components.Robot;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.components.Station;
import it.se4as.warehouse.coordinator.CoordinatorService;
import it.se4as.warehouse.coordinator.SimulatorClient;
import it.se4as.warehouse.orders.OrderModels.MissionDto;
import it.se4as.warehouse.orders.OrderModels.MissionStatus;
import it.se4as.warehouse.orders.OrderModels.OrderPriority;
import it.se4as.warehouse.orders.OrderModels.OrderRequest;
import it.se4as.warehouse.planning.EnergyEstimator;
import it.se4as.warehouse.planning.MovementArbitrator;
import it.se4as.warehouse.planning.MovementArbitrator.ArbitratedCommand;
import it.se4as.warehouse.planning.MovementArbitrator.ArbitrationResult;
import it.se4as.warehouse.planning.OrderPlanningService;
import it.se4as.warehouse.protocol.Protocol.CommandAction;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.PositionDto;
import it.se4as.warehouse.protocol.Protocol.RejectionReason;
import it.se4as.warehouse.protocol.Protocol.RobotStatus;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import it.se4as.warehouse.protocol.ProtocolValidator;
import it.se4as.warehouse.routing.GridRouter;
import it.se4as.warehouse.routing.GridRouter.MapConstraints;
import it.se4as.warehouse.simulator.CommandExecutor;
import it.se4as.warehouse.simulator.SimulatorController;
import it.se4as.warehouse.simulator.SimulatorService;
import it.se4as.warehouse.simulator.SimulatorService.CommandSubmissionOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class MovementArbitrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SimulatorService springSimulator;

    @Autowired
    private Scenario demoScenario;

    private Scenario openGridScenario;
    private MovementArbitrator arbitrator;
    private SimulatorService openSimulator;

    @BeforeEach
    void setUp() {
        springSimulator.reset("run-1");
        openGridScenario = new Scenario(
                4, 3, 1, 30, 1, 3, 5, 2,
                new Cell(0, 0),
                new Cell(0, 2),
                List.of(new Robot("R1", new Cell(1, 1)), new Robot("R2", new Cell(1, 0))),
                List.of(new Depot("D-A", "A", new Cell(2, 1)), new Depot("D-B", "B", new Cell(2, 0))),
                List.of(new Station("P1", new Cell(3, 1)), new Station("P2", new Cell(3, 0))),
                List.of(new Edge(new Cell(0, 0), new Cell(0, 1)))
        );
        arbitrator = new MovementArbitrator(openGridScenario);
        openSimulator = new SimulatorService(openGridScenario, new ProtocolValidator(), CommandExecutor.defaultExecutor());
    }

    @Test
    void cellOccupiedAtTickStartStaysUnavailableForWholeTickInArbitratorAndSimulator() {
        // R1 è in C=(1,1) e si sposta in D=(2,1); R2 è in (1,0) e tenta di entrare in C=(1,1) nello stesso tick
        SnapshotDto snap = openSimulator.currentSnapshot();
        CommandDto r1Move = move("run-1", "R1", "cmd-r1", 1L, 0L, 2, 1);
        CommandDto r2Move = move("run-1", "R2", "cmd-r2", 1L, 0L, 1, 1);

        // Lato arbitro: R1 passa, R2 convertito in WAIT con CELL_OCCUPIED
        ArbitrationResult arb = arbitrator.arbitrate(snap, List.of(r1Move, r2Move), Map.of(), MapConstraints.NONE);
        ArbitratedCommand r1Dec = byRobot(arb, "R1");
        ArbitratedCommand r2Dec = byRobot(arb, "R2");
        assertThat(r1Dec.convertedToWait()).isFalse();
        assertThat(r1Dec.resolvedCommand()).isEqualTo(r1Move);
        assertThat(r2Dec.convertedToWait()).isTrue();
        assertThat(r2Dec.conflictReason()).isEqualTo(RejectionReason.CELL_OCCUPIED);
        assertThat(r2Dec.resolvedCommand().action()).isEqualTo(CommandAction.WAIT);
        assertThat(arb.updatedWaitTicks()).containsEntry("R1", 0).containsEntry("R2", 1);

        // Lato simulatore (chiamata diretta senza arbitro): R1 si sposta in (2,1), ma R2 in (1,1) viene rifiutato
        assertThat(openSimulator.submitCommand(r1Move).result().status()).isEqualTo(CommandStatus.EXECUTED);
        CommandResultDto r2Res = openSimulator.submitCommand(r2Move).result();
        assertThat(r2Res.status()).isEqualTo(CommandStatus.REJECTED);
        assertThat(r2Res.rejectionReason()).isEqualTo(RejectionReason.CELL_OCCUPIED);
        assertThat(openSimulator.currentSnapshot().robotsById().get("R2").position().toCell()).isEqualTo(new Cell(1, 0));
        assertThat(openSimulator.currentSnapshot().robotsById().get("R2").energy()).isEqualTo(30);
    }

    @Test
    void doubleEntryArbitratesByWaitTicksDescThenRobotIdAscAndSimulatorRejectsSecondMove() {
        // R1 in (0,1), R2 in (1,0): entrambi vogliono la cella libera C=(1,1)
        Scenario doubleEntryScenario = new Scenario(
                4, 3, 1, 30, 1, 3, 5, 2,
                new Cell(0, 0), new Cell(0, 2),
                List.of(new Robot("R1", new Cell(0, 1)), new Robot("R2", new Cell(1, 0))),
                List.of(new Depot("D-A", "A", new Cell(2, 1))),
                List.of(new Station("P1", new Cell(3, 1))),
                List.of()
        );
        MovementArbitrator arbService = new MovementArbitrator(doubleEntryScenario);
        SimulatorService sim = new SimulatorService(doubleEntryScenario, new ProtocolValidator(), CommandExecutor.defaultExecutor());
        SnapshotDto snap = sim.currentSnapshot();

        CommandDto r1Move = move("run-1", "R1", "cmd-r1-c", 1L, 0L, 1, 1);
        CommandDto r2Move = move("run-1", "R2", "cmd-r2-c", 1L, 0L, 1, 1);

        // A parità di attesa (0 vs 0), vince ID minore (R1 su R2), anche se R2 è proposto per primo
        ArbitrationResult tieBreak = arbService.arbitrate(snap, List.of(r2Move, r1Move), Map.of("R1", 0, "R2", 0), MapConstraints.NONE);
        assertThat(byRobot(tieBreak, "R1").convertedToWait()).isFalse();
        assertThat(byRobot(tieBreak, "R2").convertedToWait()).isTrue();
        assertThat(byRobot(tieBreak, "R2").conflictReason()).isEqualTo(RejectionReason.DOUBLE_ENTRY);
        assertThat(tieBreak.updatedWaitTicks()).containsEntry("R1", 0).containsEntry("R2", 1);

        // Se R2 aspetta da più tick di R1 (2 vs 0), vince R2 anche se R1 < R2
        ArbitrationResult waitPriority = arbService.arbitrate(snap, List.of(r1Move, r2Move), Map.of("R1", 0, "R2", 2), MapConstraints.NONE);
        assertThat(byRobot(waitPriority, "R2").convertedToWait()).isFalse();
        assertThat(byRobot(waitPriority, "R2").resolvedCommand()).isEqualTo(r2Move);
        assertThat(byRobot(waitPriority, "R1").convertedToWait()).isTrue();
        assertThat(byRobot(waitPriority, "R1").conflictReason()).isEqualTo(RejectionReason.DOUBLE_ENTRY);
        assertThat(waitPriority.updatedWaitTicks()).containsEntry("R2", 0).containsEntry("R1", 1);

        // Ricontrollo difensivo sul simulatore: se entrambi i MOVE arrivano direttamente, il secondo è DOUBLE_ENTRY
        assertThat(sim.submitCommand(r2Move).result().status()).isEqualTo(CommandStatus.EXECUTED);
        CommandResultDto second = sim.submitCommand(r1Move).result();
        assertThat(second.status()).isEqualTo(CommandStatus.REJECTED);
        assertThat(second.rejectionReason()).isEqualTo(RejectionReason.DOUBLE_ENTRY);
        assertThat(sim.currentSnapshot().robotsById().get("R1").position().toCell()).isEqualTo(new Cell(0, 1));
        assertThat(sim.currentSnapshot().robotsById().get("R1").energy()).isEqualTo(30);
    }

    @Test
    void oppositeCellSwapIsRejectedExplicitlyByArbitratorAndSimulator() {
        // R1=(1,1) -> (1,0) e R2=(1,0) -> (1,1) nello stesso tick
        SnapshotDto snap = openSimulator.currentSnapshot();
        CommandDto r1Swap = move("run-1", "R1", "cmd-swap-r1", 1L, 0L, 1, 0);
        CommandDto r2Swap = move("run-1", "R2", "cmd-swap-r2", 1L, 0L, 1, 1);

        // Lato arbitro: entrambi bloccati con CELL_SWAP e convertiti in WAIT
        ArbitrationResult arb = arbitrator.arbitrate(snap, List.of(r1Swap, r2Swap), Map.of(), MapConstraints.NONE);
        assertThat(byRobot(arb, "R1").convertedToWait()).isTrue();
        assertThat(byRobot(arb, "R1").conflictReason()).isEqualTo(RejectionReason.CELL_SWAP);
        assertThat(byRobot(arb, "R2").convertedToWait()).isTrue();
        assertThat(byRobot(arb, "R2").conflictReason()).isEqualTo(RejectionReason.CELL_SWAP);

        // Lato simulatore: nessun robot si sposta né consuma energia; il secondo comando riceve CELL_SWAP
        CommandResultDto first = openSimulator.submitCommand(r1Swap).result();
        CommandResultDto second = openSimulator.submitCommand(r2Swap).result();
        assertThat(first.status()).isEqualTo(CommandStatus.REJECTED);
        assertThat(first.rejectionReason()).isEqualTo(RejectionReason.CELL_OCCUPIED);
        assertThat(second.status()).isEqualTo(CommandStatus.REJECTED);
        assertThat(second.rejectionReason()).isEqualTo(RejectionReason.CELL_SWAP);

        SnapshotDto after = openSimulator.currentSnapshot();
        assertThat(after.robotsById().get("R1").position().toCell()).isEqualTo(new Cell(1, 1));
        assertThat(after.robotsById().get("R1").energy()).isEqualTo(30);
        assertThat(after.robotsById().get("R2").position().toCell()).isEqualTo(new Cell(1, 0));
        assertThat(after.robotsById().get("R2").energy()).isEqualTo(30);
    }

    @Test
    void forbiddenCellsBlockedEdgesAndNonAdjacentMovesAreRejectedWithoutEnergyCost() {
        // Cella interdetta (2,1)
        openSimulator.setBlockedCells(Set.of(new Cell(2, 1)));
        CommandDto intoForbidden = move("run-1", "R1", "cmd-forb", 1L, 0L, 2, 1);

        ArbitrationResult arbForb = arbitrator.arbitrate(
                openSimulator.currentSnapshot(), List.of(intoForbidden), Map.of(),
                new MapConstraints(Set.of(new Cell(2, 1)), Set.of(), Set.of()));
        assertThat(byRobot(arbForb, "R1").conflictReason()).isEqualTo(RejectionReason.FORBIDDEN_CELL);

        CommandResultDto simForb = openSimulator.submitCommand(intoForbidden).result();
        assertThat(simForb.status()).isEqualTo(CommandStatus.REJECTED);
        assertThat(simForb.rejectionReason()).isEqualTo(RejectionReason.FORBIDDEN_CELL);
        assertThat(openSimulator.currentSnapshot().robotsById().get("R1").energy()).isEqualTo(30);

        // Mossa non adiacente (1,1) -> (3,1)
        CommandDto nonAdj = move("run-1", "R1", "cmd-jump", 1L, 0L, 3, 1);
        assertThat(openSimulator.submitCommand(nonAdj).result().rejectionReason())
                .isEqualTo(RejectionReason.NON_ADJACENT_MOVE);

        // Arco bloccato sullo scenario demo: (0,1) -> (0,0) è in blockedEdges
        CommandDto blockedEdge = move("run-1", "R1", "cmd-edge", 1L, 0L, 0, 0);
        MovementArbitrator demoArb = new MovementArbitrator(demoScenario);
        ArbitrationResult arbEdge = demoArb.arbitrate(
                springSimulator.currentSnapshot(), List.of(blockedEdge), Map.of(), MapConstraints.NONE);
        assertThat(byRobot(arbEdge, "R1").conflictReason()).isEqualTo(RejectionReason.BLOCKED_EDGE);

        CommandResultDto simEdge = springSimulator.submitCommand(blockedEdge).result();
        assertThat(simEdge.status()).isEqualTo(CommandStatus.REJECTED);
        assertThat(simEdge.rejectionReason()).isEqualTo(RejectionReason.BLOCKED_EDGE);
        assertThat(springSimulator.currentSnapshot().robotsById().get("R1").energy()).isEqualTo(30);
    }

    @Test
    void winnerCommandReplayIsIdempotentAndAdvancesRobotStrictlyOnceOverRest() throws Exception {
        // Scenario demo: R1 (0,1) vince la cella libera (1,1); R2 (0,0) resta fermo
        CommandDto winnerMove = move("run-1", "R1", "cmd-winner-1", 1L, 0L, 1, 1);
        String payload = objectMapper.writeValueAsString(winnerMove);

        MvcResult first = mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(SimulatorController.IDEMPOTENT_REPLAY_HEADER))
                .andExpect(jsonPath("$.status").value("EXECUTED"))
                .andReturn();

        // Replay immediato del vincitore nello stesso tick -> identico esito, nessun falso DOUBLE_ENTRY/NON_ADJACENT
        MvcResult replaySameTick = mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(header().string(SimulatorController.IDEMPOTENT_REPLAY_HEADER, "true"))
                .andReturn();
        assertThat(replaySameTick.getResponse().getContentAsString())
                .isEqualTo(first.getResponse().getContentAsString());

        // Avanzamento tick e secondo replay -> ancora stesso esito, robot avanzato una sola volta
        mockMvc.perform(post("/api/simulator/tick")).andExpect(status().isOk());
        MvcResult replayNextTick = mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(header().string(SimulatorController.IDEMPOTENT_REPLAY_HEADER, "true"))
                .andReturn();
        assertThat(replayNextTick.getResponse().getContentAsString())
                .isEqualTo(first.getResponse().getContentAsString());

        mockMvc.perform(get("/api/simulator/snapshot"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.robots[0].position.x").value(1))
                .andExpect(jsonPath("$.robots[0].position.y").value(1))
                .andExpect(jsonPath("$.robots[0].energy").value(29));
    }

    @Test
    void simulatorRestEndpointReturns409ForBlockedEdgeForbiddenCellOccupiedDoubleEntryAndSwap() throws Exception {
        // Arco bloccato sullo scenario demo: (0,1)->(0,0) -> 409 BLOCKED_EDGE
        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(move("run-1", "R1", "rest-edge", 1L, 0L, 0, 0))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value(RejectionReason.BLOCKED_EDGE.name()));

        // Cella interdetta (1,1) -> 409 FORBIDDEN_CELL
        springSimulator.setBlockedCells(Set.of(new Cell(1, 1)));
        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(move("run-1", "R1", "rest-forb", 1L, 0L, 1, 1))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.rejectionReason").value(RejectionReason.FORBIDDEN_CELL.name()));
        springSimulator.setBlockedCells(Set.of());

        // Avanza R2 da (0,0)->(1,0) al tick 0, poi al tick 1 R1=(0,1) e R2=(1,0) puntano entrambi a (1,1) -> 409 DOUBLE_ENTRY
        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(move("run-1", "R2", "rest-r2-step", 1L, 0L, 1, 0))))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/simulator/tick")).andExpect(status().isOk());

        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(move("run-1", "R1", "rest-win-11", 1L, 1L, 1, 1))))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(move("run-1", "R2", "rest-lose-11", 1L, 1L, 1, 1))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.rejectionReason").value(RejectionReason.DOUBLE_ENTRY.name()));

        // Tick 2: R1=(1,1) e R2=(1,0) adiacenti tentano scambio opposto -> primo CELL_OCCUPIED, secondo CELL_SWAP (409)
        mockMvc.perform(post("/api/simulator/tick")).andExpect(status().isOk());
        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(move("run-1", "R1", "rest-swap-1", 1L, 2L, 1, 0))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.rejectionReason").value(RejectionReason.CELL_OCCUPIED.name()));
        mockMvc.perform(post("/api/simulator/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(move("run-1", "R2", "rest-swap-2", 1L, 2L, 1, 1))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.rejectionReason").value(RejectionReason.CELL_SWAP.name()));
    }

    @Test
    void scenario6ConvergingMissionsArbitrateWithoutCollisionsAndKeepMissionSynchronized() {
        // Scenario 6: R1=(0,1) e R2=(1,0) convergono sulla cella (1,1) per raggiungere depositi/postazioni opposti
        Scenario corridor = new Scenario(
                4, 3, 1, 30, 1, 3, 5, 2,
                new Cell(0, 0), new Cell(0, 2),
                List.of(new Robot("R1", new Cell(0, 1)), new Robot("R2", new Cell(1, 0))),
                List.of(new Depot("D-A", "A", new Cell(2, 1)), new Depot("D-B", "B", new Cell(1, 2))),
                List.of(new Station("P1", new Cell(3, 1)), new Station("P2", new Cell(3, 2))),
                List.of(
                        new Edge(new Cell(1, 0), new Cell(2, 0)),
                        new Edge(new Cell(0, 1), new Cell(0, 2))
                )
        );
        ProtocolValidator validator = new ProtocolValidator();
        SimulatorService sim = new SimulatorService(corridor, validator, CommandExecutor.defaultExecutor());
        GridRouter router = new GridRouter(corridor);
        EnergyEstimator estimator = new EnergyEstimator(corridor, router);
        SimulatorClient unused = new SimulatorClient() {
            @Override public SnapshotDto fetchSnapshot() { throw new UnsupportedOperationException(); }
            @Override public SnapshotDto advanceTick() { throw new UnsupportedOperationException(); }
            @Override public SnapshotDto reset(String runId) { throw new UnsupportedOperationException(); }
            @Override public CommandResultDto sendCommand(CommandDto command) { throw new UnsupportedOperationException(); }
        };
        CoordinatorService coord = new CoordinatorService(unused, validator, corridor);
        OrderPlanningService planning = new OrderPlanningService(corridor, estimator, coord, validator, new MovementArbitrator(corridor));

        // Entrambi i percorsi passano obbligatoriamente da (1,1):
        // R1: (0,1)->(1,1)->(2,1)[D-A]->(3,1)[P1], R2: (1,0)->(1,1)->(1,2)[D-B]->(2,2)->(3,2)[P2]
        planning.submitOrder(new OrderRequest("run-1", "O-A", "A", OrderPriority.URGENT, 20L, 0L));
        planning.submitOrder(new OrderRequest("run-1", "O-B", "B", OrderPriority.URGENT, 20L, 0L));
        planning.planAssignments(sim.currentSnapshot());

        // Tick 1: conflitto su (1,1) a parità di attesa -> vince R1, R2 riceve WAIT (waitTicks=1) e resta ASSIGNED
        SnapshotDto t1 = sim.advanceTick(planning::advanceMissions);
        assertThat(t1.robotsById().get("R1").position().toCell()).isEqualTo(new Cell(1, 1));
        assertThat(t1.robotsById().get("R2").position().toCell()).isEqualTo(new Cell(1, 0));
        assertThat(t1.robotsById().get("R2").status()).isEqualTo(RobotStatus.WAITING);
        assertThat(planning.waitTicks("run-1", "R1")).isZero();
        assertThat(planning.waitTicks("run-1", "R2")).isEqualTo(1);
        assertThat(planning.missions("run-1")).filteredOn(m -> m.robotId().equals("R2"))
                .singleElement().extracting(MissionDto::status).isEqualTo(MissionStatus.ASSIGNED);

        // Tick 2: R1 lascia (1,1) -> (2,1), ma (1,1) era occupata a inizio tick -> R2 aspetta ancora (waitTicks=2)
        SnapshotDto t2 = sim.advanceTick(planning::advanceMissions);
        assertThat(t2.robotsById().get("R1").position().toCell()).isEqualTo(new Cell(2, 1));
        assertThat(t2.robotsById().get("R2").position().toCell()).isEqualTo(new Cell(1, 0));
        assertThat(planning.waitTicks("run-1", "R2")).isEqualTo(2);

        // Tick 3: (1,1) è finalmente libera -> R2 entra, waitTicks torna a 0 e missione passa a TO_DEPOT
        SnapshotDto t3 = sim.advanceTick(planning::advanceMissions);
        assertThat(t3.robotsById().get("R2").position().toCell()).isEqualTo(new Cell(1, 1));
        assertThat(planning.waitTicks("run-1", "R2")).isZero();
        assertThat(planning.missions("run-1")).filteredOn(m -> m.robotId().equals("R2"))
                .singleElement().extracting(MissionDto::status).isEqualTo(MissionStatus.TO_DEPOT);

        // Replay del comando vincente di R2 al tick 3: idempotente, nessuna doppia mossa
        CommandDto r2LastCmd = move("run-1", "R2", "cmd-mission-M-O-B-3", 2L, 3L, 1, 1);
        CommandSubmissionOutcome replay = sim.submitCommand(r2LastCmd);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.result().status()).isEqualTo(CommandStatus.EXECUTED);
        assertThat(sim.currentSnapshot().robotsById().get("R2").position().toCell()).isEqualTo(new Cell(1, 1));

        // Entrambe le missioni completano senza mai violare la separazione (nessuna cella condivisa in alcun tick)
        for (int i = 0; i < 20; i++) {
            SnapshotDto snap = sim.advanceTick(planning::advanceMissions);
            Cell p1 = snap.robotsById().get("R1").position().toCell();
            Cell p2 = snap.robotsById().get("R2").position().toCell();
            assertThat(p1).isNotEqualTo(p2);
            if (planning.missions("run-1").stream().noneMatch(m -> m.status().isActive())) {
                break;
            }
        }
        assertThat(planning.missions("run-1")).allSatisfy(m -> assertThat(m.status()).isEqualTo(MissionStatus.COMPLETED));
    }

    private static CommandDto move(String runId, String robotId, String commandId, long planVersion, long tick, int x, int y) {
        return new CommandDto(runId, robotId, commandId, planVersion, tick, CommandAction.MOVE, null, new PositionDto(x, y));
    }

    private static ArbitratedCommand byRobot(ArbitrationResult result, String robotId) {
        return result.decisions().stream()
                .filter(d -> d.robotId().equals(robotId))
                .findFirst()
                .orElseThrow();
    }
}
