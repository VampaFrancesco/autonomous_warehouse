package it.se4as.warehouse.coordinator;

import it.se4as.warehouse.coordinator.CoordinatorService.CommandDispatchResponseDto;
import it.se4as.warehouse.coordinator.CoordinatorService.ReconciliationReportDto;
import it.se4as.warehouse.coordinator.CoordinatorService.SnapshotIngestionResponseDto;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@Profile("!simulator")
@RequestMapping("/api/coordinator")
public class CoordinatorController {

    private final CoordinatorService coordinatorService;

    public CoordinatorController(CoordinatorService coordinatorService) {
        this.coordinatorService = coordinatorService;
    }

    @PostMapping("/snapshots")
    public SnapshotIngestionResponseDto ingestSnapshot(@RequestBody SnapshotDto snapshot) {
        return coordinatorService.ingestSnapshot(snapshot);
    }

    @GetMapping("/runs/{runId}/snapshot")
    public SnapshotDto latestSnapshot(@PathVariable String runId) {
        return coordinatorService.latestSnapshot(runId);
    }

    @PostMapping("/commands")
    public ResponseEntity<CommandDispatchResponseDto> dispatchCommand(@RequestBody CommandDto command) {
        CommandDispatchResponseDto response = coordinatorService.dispatchCommand(command);
        return ResponseEntity.status(resolveHttpStatus(response.result())).body(response);
    }

    @PostMapping("/sync")
    public SnapshotIngestionResponseDto syncFromSimulator() {
        return coordinatorService.syncFromSimulator();
    }

    @GetMapping("/runs/{runId}/reconciliations")
    public List<ReconciliationReportDto> reconciliations(@PathVariable String runId) {
        return coordinatorService.reconciliations(runId);
    }

    @GetMapping("/runs/{runId}/reconciliations/{commandId}")
    public ReconciliationReportDto reconciliation(@PathVariable String runId,
                                                  @PathVariable String commandId) {
        return coordinatorService.reconciliation(runId, commandId);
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
