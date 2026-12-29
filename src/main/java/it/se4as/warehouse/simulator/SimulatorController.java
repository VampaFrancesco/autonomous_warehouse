package it.se4as.warehouse.simulator;

import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.coordinator.CoordinatorService;
import it.se4as.warehouse.planning.OrderPlanningService;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.SimulationEventDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import it.se4as.warehouse.simulator.SimulatorService.CommandSubmissionOutcome;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("!coordinator")
@RequestMapping("/api/simulator")
public class SimulatorController {

    public static final String IDEMPOTENT_REPLAY_HEADER = "X-Idempotent-Replay";

    private final SimulatorService simulatorService;
    private final OrderPlanningService planningService;
    private final CoordinatorService coordinatorService;

    public SimulatorController(SimulatorService simulatorService, ObjectProvider<OrderPlanningService> planningService,
                               ObjectProvider<CoordinatorService> coordinatorService) {
        this.simulatorService = simulatorService;
        this.planningService = planningService.getIfAvailable();
        this.coordinatorService = coordinatorService.getIfAvailable();
    }

    @GetMapping("/snapshot")
    public SnapshotDto currentSnapshot() {
        return simulatorService.currentSnapshot();
    }

    @PostMapping("/commands")
    public ResponseEntity<CommandResultDto> submitCommand(@RequestBody CommandDto command) {
        CommandSubmissionOutcome outcome = simulatorService.submitCommand(command);
        CommandResultDto result = outcome.result();
        HttpStatus status = resolveHttpStatus(result);

        ResponseEntity.BodyBuilder response = ResponseEntity.status(status);
        if (outcome.replayed()) {
            response.header(IDEMPOTENT_REPLAY_HEADER, "true");
        }
        return response.body(result);
    }

    @PostMapping("/tick")
    public SnapshotDto advanceTick() {
        return planningService == null ? simulatorService.advanceTick()
                : simulatorService.advanceTick(planningService::advanceMissions);
    }

    @PostMapping("/reset")
    public SnapshotDto reset(@RequestParam(required = false) String runId) {
        if (planningService == null) {
            return simulatorService.reset(runId);
        }
        return simulatorService.reset(runId, resetRunId -> {
            planningService.clearRun(resetRunId);
            coordinatorService.clearRun(resetRunId);
        });
    }

    @PostMapping("/events")
    public ResponseEntity<Void> scheduleEvent(@RequestBody SimulationEventDto event) {
        simulatorService.scheduleEvent(event);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/events/cell-closure")
    public ResponseEntity<Void> scheduleCellClosure(
            @RequestParam long tick,
            @RequestParam int x,
            @RequestParam int y
    ) {
        simulatorService.scheduleCellClosure(tick, new Cell(x, y));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/events/station-closure")
    public ResponseEntity<Void> scheduleStationClosure(
            @RequestParam long tick,
            @RequestParam String stationId
    ) {
        simulatorService.scheduleStationClosure(tick, stationId);
        return ResponseEntity.noContent().build();
    }

    private static HttpStatus resolveHttpStatus(CommandResultDto result) {
        if (result.status() != CommandStatus.REJECTED) {
            return HttpStatus.OK;
        }
        return (result.rejectionReason() != null && result.rejectionReason().isBadRequest())
                ? HttpStatus.BAD_REQUEST
                : HttpStatus.CONFLICT;
    }
}
