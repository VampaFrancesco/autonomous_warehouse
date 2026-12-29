package it.se4as.warehouse.simulator;

import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Depot;
import it.se4as.warehouse.components.Robot;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.components.Station;
import it.se4as.warehouse.protocol.Protocol.CommandAction;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.PositionDto;
import it.se4as.warehouse.protocol.Protocol.RejectionReason;
import it.se4as.warehouse.protocol.Protocol.RobotStatus;
import it.se4as.warehouse.protocol.Protocol.SimulationEventDto;
import it.se4as.warehouse.protocol.Protocol.SimulationEventType;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import it.se4as.warehouse.protocol.ProtocolValidator;
import it.se4as.warehouse.simulator.SimulatorService.CommandSubmissionOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class SimulatorServiceTest {

    private AtomicInteger executionCount;
    private SimulatorService simulatorService;

    @BeforeEach
    void setUp() {
        Scenario scenario = new Scenario(
                4, 3, 1, 30, 1, 3, 5, 2,
                new Cell(0, 0),
                new Cell(0, 2),
                List.of(new Robot("R1", new Cell(0, 1)), new Robot("R2", new Cell(0, 0))),
                List.of(new Depot("D-A", "A", new Cell(1, 1)), new Depot("D-B", "B", new Cell(1, 0))),
                List.of(new Station("P1", new Cell(3, 1))),
                List.of()
        );
        executionCount = new AtomicInteger(0);
        CommandExecutor delegate = CommandExecutor.defaultExecutor();
        CommandExecutor countingExecutor = (state, command) -> {
            executionCount.incrementAndGet();
            return delegate.execute(state, command);
        };
        simulatorService = new SimulatorService(scenario, new ProtocolValidator(), countingExecutor);
    }

    @Test
    void scheduledBatteryAndTelemetryEventsKeepPhysicalOccupancyAndResetWithTheRun() {
        var r1Move = new CommandDto("run-1", "R1", "r1-to-depot", 1L, 0L,
                CommandAction.MOVE, null, new PositionDto(1, 1));
        var r2Move = new CommandDto("run-1", "R2", "r2-to-depot", 1L, 0L,
                CommandAction.MOVE, null, new PositionDto(1, 0));
        assertThat(simulatorService.submitCommand(r1Move).result().status()).isEqualTo(CommandStatus.EXECUTED);
        assertThat(simulatorService.submitCommand(r2Move).result().status()).isEqualTo(CommandStatus.EXECUTED);

        simulatorService.scheduleEvent(new SimulationEventDto(
                SimulationEventType.BATTERY_CHANGE, 1L, null, null, "R1", 12));
        simulatorService.scheduleEvent(new SimulationEventDto(
                SimulationEventType.TELEMETRY_LOSS, 2L, null, null, "R1", null));
        simulatorService.scheduleEvent(new SimulationEventDto(
                SimulationEventType.TELEMETRY_RESTORE, 3L, null, null, "R1", null));
        assertThat(simulatorService.advanceTick().robotsById().get("R1").energy()).isEqualTo(12);
        SnapshotDto withoutTelemetry = simulatorService.advanceTick();
        assertThat(withoutTelemetry.robotsById()).doesNotContainKey("R1");
        assertThat(withoutTelemetry.unavailableRobotPositions()).containsEntry("R1", new Cell(1, 1));

        var occupied = new CommandDto("run-1", "R2", "try-occupied", 1L, 2L,
                CommandAction.MOVE, null, new PositionDto(1, 1));
        assertThat(simulatorService.submitCommand(occupied).result().rejectionReason())
                .isEqualTo(RejectionReason.CELL_OCCUPIED);
        var restored = simulatorService.advanceTick().robotsById().get("R1");
        assertThat(restored.position()).isEqualTo(new PositionDto(1, 1));
        assertThat(restored.energy()).isEqualTo(12);

        simulatorService.scheduleEvent(new SimulationEventDto(
                SimulationEventType.TELEMETRY_LOSS, 4L, null, null, "R1", null));
        simulatorService.reset("run-1");
        SnapshotDto afterReset = null;
        for (int tick = 1; tick <= 4; tick++) {
            afterReset = simulatorService.advanceTick();
        }
        assertThat(afterReset.robotsById().get("R1").energy()).isEqualTo(30);
    }

    @Test
    void idempotencyReturnsOriginalResultWithoutReExecutingEvenAfterTickAdvances() {
        CommandDto move = new CommandDto(
                "run-1", "R1", "cmd-1", 1L, 0L, CommandAction.MOVE, "M-1", new PositionDto(1, 1)
        );

        CommandSubmissionOutcome first = simulatorService.submitCommand(move);
        assertThat(first.replayed()).isFalse();
        assertThat(first.result().status()).isEqualTo(CommandStatus.EXECUTED);
        assertThat(executionCount.get()).isEqualTo(1);
        assertThat(simulatorService.currentSnapshot().robotsById().get("R1").energy()).isEqualTo(29);

        simulatorService.advanceTick();

        CommandSubmissionOutcome replay = simulatorService.submitCommand(move);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.result()).isEqualTo(first.result());
        assertThat(executionCount.get()).isEqualTo(1);
        assertThat(simulatorService.currentSnapshot().robotsById().get("R1").energy()).isEqualTo(29);
    }

    @Test
    void concurrentDuplicateCommandExecutesStrictlyOnce() throws Exception {
        int threads = 16;
        CommandDto move = new CommandDto(
                "run-1", "R1", "cmd-concurrent", 1L, 0L, CommandAction.MOVE, null, new PositionDto(1, 1)
        );

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<CommandSubmissionOutcome>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                Callable<CommandSubmissionOutcome> task = () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return simulatorService.submitCommand(move);
                };
                futures.add(pool.submit(task));
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<CommandSubmissionOutcome> outcomes = new ArrayList<>();
            for (Future<CommandSubmissionOutcome> future : futures) {
                outcomes.add(future.get(5, TimeUnit.SECONDS));
            }

            assertThat(executionCount.get()).isEqualTo(1);
            CommandResultDto expected = outcomes.getFirst().result();
            assertThat(expected.status()).isEqualTo(CommandStatus.EXECUTED);
            assertThat(outcomes).allSatisfy(o -> assertThat(o.result()).isEqualTo(expected));
            assertThat(outcomes.stream().filter(o -> !o.replayed()).count()).isEqualTo(1);
            assertThat(outcomes.stream().filter(CommandSubmissionOutcome::replayed).count()).isEqualTo(threads - 1);
            assertThat(simulatorService.currentSnapshot().robotsById().get("R1").energy()).isEqualTo(29);
        }
    }

    @Test
    void rejectsExpiredAndFutureTicks() {
        simulatorService.advanceTick(); // tick = 1

        CommandDto expired = new CommandDto(
                "run-1", "R1", "cmd-expired", 1L, 0L, CommandAction.WAIT, null, null
        );
        CommandSubmissionOutcome expiredOutcome = simulatorService.submitCommand(expired);
        assertThat(expiredOutcome.replayed()).isFalse();
        assertThat(expiredOutcome.result().status()).isEqualTo(CommandStatus.REJECTED);
        assertThat(expiredOutcome.result().rejectionReason()).isEqualTo(RejectionReason.EXPIRED_TICK);

        CommandSubmissionOutcome expiredReplay = simulatorService.submitCommand(expired);
        assertThat(expiredReplay.replayed()).isTrue();
        assertThat(expiredReplay.result()).isEqualTo(expiredOutcome.result());

        CommandDto future = new CommandDto(
                "run-1", "R1", "cmd-future", 1L, 5L, CommandAction.WAIT, null, null
        );
        CommandSubmissionOutcome futureOutcome = simulatorService.submitCommand(future);
        assertThat(futureOutcome.result().status()).isEqualTo(CommandStatus.REJECTED);
        assertThat(futureOutcome.result().rejectionReason()).isEqualTo(RejectionReason.TICK_MISMATCH);
        assertThat(executionCount.get()).isZero();
    }

    @Test
    void rejectsStalePlanVersion() {
        CommandDto newerPlanCmd = new CommandDto(
                "run-1", "R1", "cmd-plan-2", 2L, 0L, CommandAction.WAIT, null, null
        );
        assertThat(simulatorService.submitCommand(newerPlanCmd).result().status())
                .isEqualTo(CommandStatus.EXECUTED);

        CommandDto stalePlanCmd = new CommandDto(
                "run-1", "R2", "cmd-plan-1", 1L, 0L, CommandAction.WAIT, null, null
        );
        CommandSubmissionOutcome staleOutcome = simulatorService.submitCommand(stalePlanCmd);
        assertThat(staleOutcome.result().status()).isEqualTo(CommandStatus.REJECTED);
        assertThat(staleOutcome.result().rejectionReason()).isEqualTo(RejectionReason.STALE_PLAN_VERSION);
        assertThat(executionCount.get()).isEqualTo(1);
    }

    @Test
    void validatesRequiredFieldsRunIdAndActionRequirements() {
        assertThat(simulatorService.submitCommand(
                new CommandDto("run-999", "R1", "cmd-run", 1L, 0L, CommandAction.WAIT, null, null)
        ).result().rejectionReason()).isEqualTo(RejectionReason.RUN_ID_MISMATCH);

        assertThat(simulatorService.submitCommand(
                new CommandDto("run-1", "R99", "cmd-robot", 1L, 0L, CommandAction.WAIT, null, null)
        ).result().rejectionReason()).isEqualTo(RejectionReason.UNKNOWN_ROBOT);

        assertThat(simulatorService.submitCommand(
                new CommandDto("run-1", "R1", "cmd-no-dest", 1L, 0L, CommandAction.MOVE, null, null)
        ).result().rejectionReason()).isEqualTo(RejectionReason.MISSING_DESTINATION);

        assertThat(simulatorService.submitCommand(
                new CommandDto("run-1", "R1", "cmd-no-mission", 1L, 0L, CommandAction.PICK, null, null)
        ).result().rejectionReason()).isEqualTo(RejectionReason.MISSING_MISSION_ID);

        assertThat(simulatorService.submitCommand(
                new CommandDto("run-1", "R1", "cmd-assign", 1L, 0L, CommandAction.ASSIGN_MISSION, "M-1", null)
        ).result().rejectionReason()).isEqualTo(RejectionReason.MISSING_DESTINATION);

        assertThat(simulatorService.submitCommand(
                new CommandDto("run-1", "R1", "cmd-oob", 1L, 0L, CommandAction.MOVE, null, new PositionDto(9, 9))
        ).result().rejectionReason()).isEqualTo(RejectionReason.INVALID_DESTINATION);
    }

    @Test
    void advancesTickAndMonotonicSequenceAndExecutesPickFlow() {
        SnapshotDto initial = simulatorService.currentSnapshot();
        assertThat(initial.tick()).isEqualTo(0L);
        assertThat(initial.sequence()).isEqualTo(1L);

        assertThat(simulatorService.submitCommand(
                new CommandDto("run-1", "R1", "cmd-m1", 1L, 0L, CommandAction.MOVE, "M-1", new PositionDto(1, 1))
        ).result().status()).isEqualTo(CommandStatus.EXECUTED);

        SnapshotDto afterTick1 = simulatorService.advanceTick();
        assertThat(afterTick1.tick()).isEqualTo(1L);
        assertThat(afterTick1.sequence()).isEqualTo(2L);

        assertThat(simulatorService.submitCommand(
                new CommandDto("run-1", "R1", "cmd-p1", 1L, 1L, CommandAction.PICK, "M-1", null)
        ).result().status()).isEqualTo(CommandStatus.EXECUTED);

        assertThat(simulatorService.currentSnapshot().robotsById().get("R1").load()).isEqualTo("A");
    }

    @Test
    void stationServesOneContainerAtATimeForTwoTicks() {
        // Tick 0: R1 (0,1)->(1,1), R2 (0,0)->(1,0)
        assertThat(execute("R1", "to-a", CommandAction.MOVE, new PositionDto(1, 1)).status()).isEqualTo(CommandStatus.EXECUTED);
        assertThat(execute("R2", "to-b", CommandAction.MOVE, new PositionDto(1, 0)).status()).isEqualTo(CommandStatus.EXECUTED);
        simulatorService.advanceTick();

        // Tick 1: PICK ai depositi
        assertThat(execute("R1", "pick-a", CommandAction.PICK, null).status()).isEqualTo(CommandStatus.EXECUTED);
        assertThat(execute("R2", "pick-b", CommandAction.PICK, null).status()).isEqualTo(CommandStatus.EXECUTED);
        simulatorService.advanceTick();

        // Tick 2-3: avvicinamento a P1 (3,1) con passi adiacenti (R1 arriva su (3,1), R2 attende adiacente su (3,0))
        assertThat(execute("R1", "r1-step1", CommandAction.MOVE, new PositionDto(2, 1)).status()).isEqualTo(CommandStatus.EXECUTED);
        assertThat(execute("R2", "r2-step1", CommandAction.MOVE, new PositionDto(2, 0)).status()).isEqualTo(CommandStatus.EXECUTED);
        simulatorService.advanceTick();
        assertThat(execute("R1", "r1-to-station", CommandAction.MOVE, new PositionDto(3, 1)).status()).isEqualTo(CommandStatus.EXECUTED);
        assertThat(execute("R2", "r2-near-station", CommandAction.MOVE, new PositionDto(3, 0)).status()).isEqualTo(CommandStatus.EXECUTED);
        simulatorService.advanceTick();

        // Tick 4: R1 avvia picking (2 tick); R2 non può entrare nella postazione occupata, R1 non può lasciare prima
        assertThat(execute("R1", "start-a", CommandAction.START_SERVICE, null).status())
                .isEqualTo(CommandStatus.EXECUTED);
        assertThat(execute("R2", "r2-enter-busy", CommandAction.MOVE, new PositionDto(3, 1)).rejectionReason())
                .isEqualTo(RejectionReason.CELL_OCCUPIED);
        assertThat(execute("R1", "leave-early", CommandAction.MOVE, new PositionDto(2, 1)).status())
                .isEqualTo(CommandStatus.REJECTED);

        // Tick 5 -> ancora PICKING; Tick 6 -> fine picking (CARRYING)
        assertThat(simulatorService.advanceTick().robotsById().get("R1").status()).isEqualTo(RobotStatus.PICKING);
        assertThat(simulatorService.advanceTick().robotsById().get("R1").status()).isEqualTo(RobotStatus.CARRYING);
        assertThat(execute("R1", "return-at-station", CommandAction.RETURN_CONTAINER, null).status())
                .isEqualTo(CommandStatus.REJECTED);

        // R1 lascia P1 al tick 6, ma P1 resta indisponibile per R2 nello stesso tick (occupata a inizio tick)
        assertThat(execute("R1", "r1-leave", CommandAction.MOVE, new PositionDto(2, 1)).status())
                .isEqualTo(CommandStatus.EXECUTED);
        assertThat(execute("R2", "r2-same-tick", CommandAction.MOVE, new PositionDto(3, 1)).rejectionReason())
                .isEqualTo(RejectionReason.CELL_OCCUPIED);

        // Tick 7: R2 entra su P1 (ora libera) e avvia il servizio
        simulatorService.advanceTick();
        assertThat(execute("R2", "r2-enter-free", CommandAction.MOVE, new PositionDto(3, 1)).status())
                .isEqualTo(CommandStatus.EXECUTED);
        assertThat(execute("R2", "start-b-free", CommandAction.START_SERVICE, null).status())
                .isEqualTo(CommandStatus.EXECUTED);
    }

    private CommandResultDto execute(String robotId, String commandId, CommandAction action, PositionDto destination) {
        long tick = simulatorService.currentSnapshot().tick();
        return simulatorService.submitCommand(new CommandDto(
                "run-1", robotId, commandId, 1L, tick, action, "M-" + robotId, destination)).result();
    }
}
