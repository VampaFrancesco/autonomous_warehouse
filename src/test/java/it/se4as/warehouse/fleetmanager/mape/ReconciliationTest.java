package it.se4as.warehouse.fleetmanager.mape;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.se4as.warehouse.communication.CommandReports.CommandDispatchResponseDto;
import it.se4as.warehouse.communication.CommandReports.DiscrepancyType;
import it.se4as.warehouse.communication.CommandReports.ReconciliationDiscrepancy;
import it.se4as.warehouse.communication.CommandReports.ReconciliationReportDto;
import it.se4as.warehouse.communication.CommandReports.ReconciliationStatus;
import it.se4as.warehouse.communication.CommandReports.SnapshotIngestionResponseDto;
import it.se4as.warehouse.communication.ProtocolExceptionHandler.ProtocolException;
import it.se4as.warehouse.communication.ProtocolValidator;
import it.se4as.warehouse.communication.RestSimulatorClient;
import it.se4as.warehouse.communication.SimulatorClient;
import it.se4as.warehouse.fleetmanager.Orchestrator;
import it.se4as.warehouse.model.Protocol.CommandAction;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.PositionDto;
import it.se4as.warehouse.model.Protocol.RejectionReason;
import it.se4as.warehouse.model.Protocol.RobotStatus;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import it.se4as.warehouse.model.Scenario;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ReconciliationTest {

    private AtomicReference<CommandResultDto> stubCommandResult;
    private AtomicReference<SnapshotDto> stubSnapshot;
    private Orchestrator orchestrator;

    @BeforeEach
    void setUp() throws Exception {
        stubCommandResult = new AtomicReference<>();
        stubSnapshot = new AtomicReference<>();
        SimulatorClient stubClient = new SimulatorClient() {
            @Override
            public SnapshotDto fetchSnapshot() {
                return stubSnapshot.get();
            }

            @Override
            public SnapshotDto advanceTick() {
                throw new UnsupportedOperationException();
            }

            @Override
            public SnapshotDto reset(String runId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CommandResultDto sendCommand(CommandDto command) {
                return stubCommandResult.get();
            }
        };
        try (var input = new ClassPathResource("scenario.json").getInputStream()) {
            var scenario = new ObjectMapper().readValue(input, Scenario.class);
            orchestrator = new Orchestrator(stubClient, new ProtocolValidator(), scenario, (s, m, v) -> {});
        }
    }

    @Test
    void rejectsMalformedSnapshotsWithoutOverwritingLatestAcceptedState() {
        SnapshotDto valid = snapshot("run-1", 1L, 1L, 2L,
                new RobotTelemetryDto("R1", new PositionDto(0, 1), 30, RobotStatus.IDLE, null, null));
        orchestrator.ingestSnapshot(valid);

        SnapshotDto negativeEnergy = snapshot("run-1", 2L, 1L, 3L,
                new RobotTelemetryDto("R1", new PositionDto(1, 1), -5, RobotStatus.MOVING, null, null));
        assertThatThrownBy(() -> orchestrator.ingestSnapshot(negativeEnergy))
                .isInstanceOf(ProtocolException.class)
                .extracting("code").isEqualTo("MALFORMED_SNAPSHOT");

        SnapshotDto missingPosition = snapshot("run-1", 2L, 1L, 3L,
                new RobotTelemetryDto("R1", null, 20, RobotStatus.IDLE, null, null));
        assertThatThrownBy(() -> orchestrator.ingestSnapshot(missingPosition))
                .isInstanceOf(ProtocolException.class)
                .extracting("code").isEqualTo("MALFORMED_SNAPSHOT");

        SnapshotDto nullRobotElement = new SnapshotDto("run-1", 2L, 1L, 3L, Arrays.asList((RobotTelemetryDto) null));
        assertThatThrownBy(() -> orchestrator.ingestSnapshot(nullRobotElement))
                .isInstanceOf(ProtocolException.class)
                .extracting("code").isEqualTo("MALFORMED_SNAPSHOT");

        SnapshotDto duplicateRobotId = new SnapshotDto("run-1", 2L, 1L, 3L, List.of(
                new RobotTelemetryDto("R1", new PositionDto(0, 1), 25, RobotStatus.IDLE, null, null),
                new RobotTelemetryDto("R1", new PositionDto(1, 1), 25, RobotStatus.IDLE, null, null)
        ));
        assertThatThrownBy(() -> orchestrator.ingestSnapshot(duplicateRobotId))
                .isInstanceOf(ProtocolException.class)
                .extracting("code").isEqualTo("MALFORMED_SNAPSHOT");

        assertThat(orchestrator.latestSnapshot("run-1")).isEqualTo(valid);
    }

    @Test
    void rejectsDuplicateAndOutOfOrderSnapshotsWithoutOverwritingState() {
        SnapshotDto s1 = snapshot("run-1", 2L, 2L, 5L,
                new RobotTelemetryDto("R1", new PositionDto(1, 1), 28, RobotStatus.MOVING, null, null));
        orchestrator.ingestSnapshot(s1);

        assertThatThrownBy(() -> orchestrator.ingestSnapshot(
                snapshot("run-1", 2L, 2L, 5L, new RobotTelemetryDto("R1", new PositionDto(0, 0), 10, RobotStatus.IDLE, null, null))))
                .isInstanceOf(ProtocolException.class).extracting("code").isEqualTo("DUPLICATE_SNAPSHOT");

        assertThatThrownBy(() -> orchestrator.ingestSnapshot(
                snapshot("run-1", 2L, 2L, 6L, new RobotTelemetryDto("R1", new PositionDto(2, 1), 27, RobotStatus.MOVING, null, null))))
                .isInstanceOf(ProtocolException.class).extracting("code").isEqualTo("DUPLICATE_SNAPSHOT");

        assertThatThrownBy(() -> orchestrator.ingestSnapshot(
                snapshot("run-1", 3L, 2L, 5L, new RobotTelemetryDto("R1", new PositionDto(2, 1), 27, RobotStatus.MOVING, null, null))))
                .isInstanceOf(ProtocolException.class).extracting("code").isEqualTo("DUPLICATE_SNAPSHOT");

        assertThatThrownBy(() -> orchestrator.ingestSnapshot(
                snapshot("run-1", 3L, 2L, 4L, new RobotTelemetryDto("R1", new PositionDto(2, 1), 27, RobotStatus.MOVING, null, null))))
                .isInstanceOf(ProtocolException.class).extracting("code").isEqualTo("OUT_OF_ORDER_SNAPSHOT");

        assertThatThrownBy(() -> orchestrator.ingestSnapshot(
                snapshot("run-1", 1L, 2L, 6L, new RobotTelemetryDto("R1", new PositionDto(0, 1), 29, RobotStatus.IDLE, null, null))))
                .isInstanceOf(ProtocolException.class).extracting("code").isEqualTo("OUT_OF_ORDER_SNAPSHOT");

        assertThatThrownBy(() -> orchestrator.ingestSnapshot(
                snapshot("run-1", 3L, 1L, 6L, new RobotTelemetryDto("R1", new PositionDto(2, 1), 27, RobotStatus.MOVING, null, null))))
                .isInstanceOf(ProtocolException.class).extracting("code").isEqualTo("OUT_OF_ORDER_SNAPSHOT");

        assertThat(orchestrator.latestSnapshot("run-1")).isEqualTo(s1);
    }

    @Test
    void confirmsReconciliationWhenTelemetryMatchesDeclaredCommandResult() {
        orchestrator.ingestSnapshot(snapshot("run-1", 0L, 1L, 1L,
                new RobotTelemetryDto("R1", new PositionDto(0, 1), 30, RobotStatus.IDLE, null, null)));

        CommandDto move = new CommandDto("run-1", "R1", "cmd-move-1", 1L, 0L, CommandAction.MOVE, "M-1", new PositionDto(1, 1));
        CommandResultDto declared = CommandResultDto.executed(move, 0L, "Robot spostato");
        stubCommandResult.set(declared);

        CommandDispatchResponseDto dispatch = orchestrator.dispatchCommand(move);
        assertThat(dispatch.reconciliationStatus()).isEqualTo(ReconciliationStatus.PENDING);

        SnapshotIngestionResponseDto ingestion = orchestrator.ingestSnapshot(snapshot("run-1", 1L, 1L, 2L,
                new RobotTelemetryDto("R1", new PositionDto(1, 1), 29, RobotStatus.MOVING, null, declared)));
        assertThat(ingestion.accepted()).isTrue();
        assertThat(ingestion.allSynchronized()).isTrue();
        assertThat(ingestion.reconciliations()).hasSize(1);
        assertThat(ingestion.reconciliations().getFirst().status()).isEqualTo(ReconciliationStatus.CONFIRMED);
        assertThat(ingestion.reconciliations().getFirst().discrepancies()).isEmpty();
    }

    @Test
    void detectsDiscrepanciesBetweenDeclaredOutcomeAndObservedTelemetry() {
        orchestrator.ingestSnapshot(snapshot("run-1", 0L, 1L, 1L,
                new RobotTelemetryDto("R1", new PositionDto(0, 1), 30, RobotStatus.IDLE, null, null),
                new RobotTelemetryDto("R2", new PositionDto(1, 0), 30, RobotStatus.IDLE, null, null)));

        CommandDto moveR1 = new CommandDto("run-1", "R1", "cmd-r1", 1L, 0L, CommandAction.MOVE, null, new PositionDto(1, 1));
        CommandResultDto declaredR1 = CommandResultDto.executed(moveR1, 0L, "Eseguito");
        stubCommandResult.set(declaredR1);
        orchestrator.dispatchCommand(moveR1);

        CommandDto pickR2 = new CommandDto("run-1", "R2", "cmd-r2", 1L, 0L, CommandAction.PICK, "M-2", null);
        CommandResultDto declaredR2 = CommandResultDto.executed(pickR2, 0L, "Caricato");
        stubCommandResult.set(declaredR2);
        orchestrator.dispatchCommand(pickR2);

        CommandResultDto contradictoryR2 = CommandResultDto.rejected(pickR2, 0L, RejectionReason.EXECUTION_REJECTED, "Fallito");
        SnapshotIngestionResponseDto ingestion = orchestrator.ingestSnapshot(snapshot("run-1", 1L, 1L, 2L,
                new RobotTelemetryDto("R1", new PositionDto(0, 1), 30, RobotStatus.IDLE, null, declaredR1),
                new RobotTelemetryDto("R2", new PositionDto(1, 0), 30, RobotStatus.IDLE, null, contradictoryR2)));

        assertThat(ingestion.allSynchronized()).isFalse();

        ReconciliationReportDto reportR1 = orchestrator.reconciliation("run-1", "cmd-r1");
        assertThat(reportR1.status()).isEqualTo(ReconciliationStatus.DISCREPANCY);
        assertThat(reportR1.discrepancies()).extracting(ReconciliationDiscrepancy::type)
                .containsExactly(DiscrepancyType.POSITION_MISMATCH);

        ReconciliationReportDto reportR2 = orchestrator.reconciliation("run-1", "cmd-r2");
        assertThat(reportR2.status()).isEqualTo(ReconciliationStatus.DISCREPANCY);
        assertThat(reportR2.discrepancies()).extracting(ReconciliationDiscrepancy::type)
                .contains(DiscrepancyType.RESULT_STATUS_MISMATCH, DiscrepancyType.LOAD_MISMATCH);
    }

    @Test
    void detectsDiscrepanciesForRejectedExecutedLoadStatusAndMissingRobot() {
        orchestrator.ingestSnapshot(snapshot("run-1", 0L, 1L, 1L,
                new RobotTelemetryDto("R1", new PositionDto(0, 1), 30, RobotStatus.IDLE, null, null),
                new RobotTelemetryDto("R2", new PositionDto(0, 2), 10, RobotStatus.IDLE, "B", null)));

        CommandDto rejectedMove = new CommandDto("run-1", "R1", "cmd-rej", 1L, 0L, CommandAction.MOVE, null, new PositionDto(1, 1));
        orchestrator.recordDispatchedCommand(rejectedMove,
                CommandResultDto.rejected(rejectedMove, 0L, RejectionReason.EXPIRED_TICK, "Tick scaduto"));

        CommandDto drop = new CommandDto("run-1", "R2", "cmd-drop", 1L, 0L, CommandAction.RETURN_CONTAINER, "M-2", null);
        orchestrator.recordDispatchedCommand(drop, CommandResultDto.executed(drop, 0L, "Rilasciato"));

        orchestrator.ingestSnapshot(snapshot("run-1", 1L, 1L, 2L,
                new RobotTelemetryDto("R1", new PositionDto(1, 1), 29, RobotStatus.MOVING, null,
                        CommandResultDto.executed(rejectedMove, 0L, "Eseguito")),
                new RobotTelemetryDto("R2", new PositionDto(0, 2), 10, RobotStatus.IDLE, "B", null)));

        assertThat(orchestrator.reconciliation("run-1", "cmd-rej").discrepancies())
                .extracting(ReconciliationDiscrepancy::type)
                .contains(DiscrepancyType.RESULT_STATUS_MISMATCH, DiscrepancyType.POSITION_MISMATCH);
        assertThat(orchestrator.reconciliation("run-1", "cmd-drop").discrepancies())
                .extracting(ReconciliationDiscrepancy::type)
                .containsExactlyInAnyOrder(DiscrepancyType.MISSING_LAST_RESULT, DiscrepancyType.LOAD_MISMATCH);

        CommandDto service = new CommandDto("run-1", "R1", "cmd-srv", 1L, 1L, CommandAction.START_SERVICE, "M-1", null);
        CommandResultDto srvDeclared = CommandResultDto.executed(service, 1L, "Picking");
        orchestrator.recordDispatchedCommand(service, srvDeclared);
        CommandDto chargeR2 = new CommandDto("run-1", "R2", "cmd-chg", 1L, 1L, CommandAction.CHARGE, null, null);
        orchestrator.recordDispatchedCommand(chargeR2, CommandResultDto.executed(chargeR2, 1L, "Ricarica"));

        orchestrator.ingestSnapshot(snapshot("run-1", 2L, 1L, 3L,
                new RobotTelemetryDto("R1", new PositionDto(1, 1), 29, RobotStatus.IDLE, null, srvDeclared)));

        assertThat(orchestrator.reconciliation("run-1", "cmd-srv").discrepancies())
                .extracting(ReconciliationDiscrepancy::type).containsExactly(DiscrepancyType.STATUS_MISMATCH);
        assertThat(orchestrator.reconciliation("run-1", "cmd-chg").discrepancies())
                .extracting(ReconciliationDiscrepancy::type).containsExactly(DiscrepancyType.ROBOT_MISSING);
    }

    @Test
    void reconcilesServiceAfterPickingHasAlreadyFinished() {
        PositionDto station = new PositionDto(3, 1);
        orchestrator.ingestSnapshot(snapshot("run-1", 1L, 1L, 2L,
                new RobotTelemetryDto("R1", station, 25, RobotStatus.CARRYING, "A", null)));

        CommandDto service = new CommandDto("run-1", "R1", "cmd-srv", 1L, 1L, CommandAction.START_SERVICE, "M-1", null);
        CommandResultDto started = CommandResultDto.executed(service, 1L, "Picking");
        orchestrator.recordDispatchedCommand(service, started);

        orchestrator.ingestSnapshot(snapshot("run-1", 3L, 1L, 4L,
                new RobotTelemetryDto("R1", station, 25, RobotStatus.CARRYING, "A", started)));

        assertThat(orchestrator.reconciliation("run-1", "cmd-srv").status())
                .isEqualTo(ReconciliationStatus.CONFIRMED);
    }

    @Test
    void concurrentOutOfOrderAndDuplicateSnapshotsNeverOverwriteHigherState() throws Exception {
        SnapshotDto latest = snapshot("run-concurrent", 10L, 1L, 10L,
                new RobotTelemetryDto("R1", new PositionDto(3, 1), 20, RobotStatus.PICKING, "A", null));
        orchestrator.ingestSnapshot(latest);

        int threads = 12;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                long seq = i % 2 == 0 ? 10L : (i % 9);
                long tick = i % 2 == 0 ? 10L : (i % 9);
                Callable<Boolean> task = () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    try {
                        orchestrator.ingestSnapshot(snapshot("run-concurrent", tick, 1L, seq,
                                new RobotTelemetryDto("R1", new PositionDto(0, 0), 30, RobotStatus.IDLE, null, null)));
                        return true;
                    } catch (ProtocolException ex) {
                        return false;
                    }
                };
                futures.add(pool.submit(task));
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            for (Future<Boolean> future : futures) {
                assertThat(future.get(5, TimeUnit.SECONDS)).isFalse();
            }
        }

        assertThat(orchestrator.latestSnapshot("run-concurrent")).isEqualTo(latest);
    }

    @Test
    void restSimulatorClientHandlesSnapshotConflictAndServerErrors() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        RestClient.Builder builder = RestClient.builder().baseUrl("http://simulator.local");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestSimulatorClient client = new RestSimulatorClient(builder.build(), mapper);

        SnapshotDto expectedSnapshot = snapshot("run-1", 1L, 1L, 2L,
                new RobotTelemetryDto("R1", new PositionDto(1, 1), 29, RobotStatus.MOVING, null, null));
        CommandDto cmd = new CommandDto("run-1", "R1", "cmd-1", 1L, 0L, CommandAction.WAIT, null, null);
        CommandResultDto conflict = CommandResultDto.rejected(cmd, 2L, RejectionReason.EXPIRED_TICK, "Tick scaduto");

        server.expect(requestTo("http://simulator.local/api/simulator/snapshot"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(mapper.writeValueAsString(expectedSnapshot), MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://simulator.local/api/simulator/commands"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CONFLICT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(mapper.writeValueAsString(conflict)));
        server.expect(requestTo("http://simulator.local/api/simulator/commands"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertThat(client.fetchSnapshot()).isEqualTo(expectedSnapshot);
        assertThat(client.sendCommand(cmd)).isEqualTo(conflict);
        assertThatThrownBy(() -> client.sendCommand(cmd))
                .isInstanceOf(ProtocolException.class)
                .extracting("code").isEqualTo("SIMULATOR_COMMUNICATION_ERROR");

        server.verify();
    }

    private static SnapshotDto snapshot(String runId, long tick, long mapVersion, long sequence,
                                        RobotTelemetryDto... robots) {
        return new SnapshotDto(runId, tick, mapVersion, sequence, List.of(robots));
    }
}
