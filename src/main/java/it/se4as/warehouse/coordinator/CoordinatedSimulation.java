package it.se4as.warehouse.coordinator;

import it.se4as.warehouse.planning.OrderPlanningService;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.protocol.Protocol.SimulationEventDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.Objects;

@Service
@Profile("coordinator")
public class CoordinatedSimulation {

    private final SimulatorClient simulator;
    private final CoordinatorService coordinator;
    private final OrderPlanningService planning;
    private SnapshotDto pendingTick;

    public CoordinatedSimulation(SimulatorClient simulator, CoordinatorService coordinator, OrderPlanningService planning) {
        this.simulator = simulator;
        this.coordinator = coordinator;
        this.planning = planning;
    }

    public synchronized SnapshotDto advanceTick() {
        if (pendingTick == null) {
            pendingTick = simulator.advanceTick();
        }

        // A retry resumes this tick. The planner skips steps that have already received an outcome.
        long planVersion = pendingTick.robots().stream()
                .map(RobotTelemetryDto::lastResult)
                .filter(Objects::nonNull)
                .map(CommandResultDto::planVersion)
                .filter(Objects::nonNull)
                .mapToLong(Long::longValue)
                .max().orElse(0L);
        planning.advanceMissions(pendingTick, planVersion, command -> coordinator.dispatchCommand(command).result());

        SnapshotDto updated = simulator.fetchSnapshot();
        coordinator.ingestTickSnapshot(updated);
        pendingTick = null;
        return updated;
    }

    public synchronized void scheduleEvent(SimulationEventDto event) {
        simulator.scheduleEvent(event);
    }

    public synchronized SnapshotDto reset(String runId) {
        SnapshotDto fresh = simulator.reset(runId);
        pendingTick = null;
        planning.clearRun(fresh.runId());
        coordinator.clearRun(fresh.runId());
        coordinator.ingestSnapshot(fresh);
        return fresh;
    }
}
