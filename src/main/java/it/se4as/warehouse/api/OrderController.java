package it.se4as.warehouse.api;

import it.se4as.warehouse.fleetmanager.Orchestrator;
import it.se4as.warehouse.model.OrderModels.MissionDto;
import it.se4as.warehouse.model.OrderModels.OrderDto;
import it.se4as.warehouse.model.OrderModels.OrderRequest;
import it.se4as.warehouse.model.OrderModels.OrderSubmissionResponse;
import it.se4as.warehouse.model.OrderModels.PlanRequest;
import it.se4as.warehouse.model.OrderModels.PlanResponse;
import it.se4as.warehouse.model.Protocol;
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
@RequestMapping("/api/orders")
public class OrderController {

    private final Orchestrator orchestrator;

    public OrderController(Orchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @PostMapping
    public ResponseEntity<OrderSubmissionResponse> submitOrder(@RequestBody OrderRequest request) {
        OrderSubmissionResponse response = orchestrator.submitOrder(request);
        if (response.replayed()) {
            return ResponseEntity.ok()
                    .header(Protocol.IDEMPOTENT_REPLAY_HEADER, "true")
                    .body(response);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping
    public List<OrderDto> prioritizedQueue(@RequestParam(required = false) String runId,
                                           @RequestParam(required = false) Long currentTick) {
        return orchestrator.prioritizedQueue(runId, currentTick);
    }

    @GetMapping("/{orderId}")
    public OrderSubmissionResponse getOrder(@PathVariable String orderId,
                                            @RequestParam(required = false) String runId) {
        return orchestrator.getOrder(runId, orderId);
    }

    @PostMapping("/plan")
    public PlanResponse plan(@RequestBody(required = false) PlanRequest request) {
        return orchestrator.planForRun(request);
    }

    @GetMapping("/missions")
    public List<MissionDto> missions(@RequestParam(required = false) String runId) {
        return orchestrator.missions(runId);
    }

    @PostMapping("/missions/{missionId}/complete")
    public MissionDto completeMission(@PathVariable String missionId,
                                      @RequestParam(required = false) String runId) {
        return orchestrator.completeMission(runId, missionId);
    }
}
