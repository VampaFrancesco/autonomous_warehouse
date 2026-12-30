package it.se4as.warehouse.api;

import it.se4as.warehouse.communication.CommandReports.CommandDispatchResponseDto;
import it.se4as.warehouse.communication.CommandReports.ReconciliationReportDto;
import it.se4as.warehouse.communication.CommandReports.SnapshotIngestionResponseDto;
import it.se4as.warehouse.fleetmanager.Orchestrator;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.CommandStatus;
import it.se4as.warehouse.model.Protocol.SimulationEventDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@Profile("!simulator")
@RequestMapping("/api/coordinator")
public class CoordinatorController {

    private final Orchestrator orchestrator;

    public CoordinatorController(Orchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @GetMapping("/state")
    public Orchestrator.Dashboard state() {
        return orchestrator.dashboard();
    }

    @PostMapping("/tick")
    public SnapshotDto advanceTick() {
        return orchestrator.advanceTick();
    }

    @PostMapping("/reset")
    public SnapshotDto reset(@RequestParam(required = false) String runId) {
        return orchestrator.reset(runId);
    }

    @PostMapping("/events")
    public ResponseEntity<Void> scheduleEvent(@RequestBody SimulationEventDto event) {
        orchestrator.scheduleEvent(event);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/snapshots")
    public SnapshotIngestionResponseDto ingestSnapshot(@RequestBody SnapshotDto snapshot) {
        return orchestrator.ingestSnapshot(snapshot);
    }

    @GetMapping("/runs/{runId}/snapshot")
    public SnapshotDto latestSnapshot(@PathVariable String runId) {
        return orchestrator.latestSnapshot(runId);
    }

    @PostMapping("/commands")
    public ResponseEntity<CommandDispatchResponseDto> dispatchCommand(@RequestBody CommandDto command) {
        CommandDispatchResponseDto response = orchestrator.dispatchCommand(command);
        return ResponseEntity.status(resolveHttpStatus(response.result())).body(response);
    }

    @PostMapping("/sync")
    public SnapshotIngestionResponseDto syncFromSimulator() {
        return orchestrator.syncFromSimulator();
    }

    @GetMapping("/runs/{runId}/reconciliations")
    public List<ReconciliationReportDto> reconciliations(@PathVariable String runId) {
        return orchestrator.reconciliations(runId);
    }

    @GetMapping("/runs/{runId}/reconciliations/{commandId}")
    public ReconciliationReportDto reconciliation(@PathVariable String runId,
                                                  @PathVariable String commandId) {
        return orchestrator.reconciliation(runId, commandId);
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
