package it.se4as.warehouse.orders;

import it.se4as.warehouse.orders.OrderModels.MissionDto;
import it.se4as.warehouse.orders.OrderModels.OrderDto;
import it.se4as.warehouse.orders.OrderModels.OrderRequest;
import it.se4as.warehouse.orders.OrderModels.OrderSubmissionResponse;
import it.se4as.warehouse.orders.OrderModels.PlanRequest;
import it.se4as.warehouse.orders.OrderModels.PlanResponse;
import it.se4as.warehouse.planning.OrderPlanningService;
import it.se4as.warehouse.simulator.SimulatorController;
import it.se4as.warehouse.simulator.SimulatorService;
import org.springframework.beans.factory.ObjectProvider;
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

    private final OrderPlanningService planningService;
    private final ObjectProvider<SimulatorService> simulatorService;

    public OrderController(OrderPlanningService planningService, ObjectProvider<SimulatorService> simulatorService) {
        this.planningService = planningService;
        this.simulatorService = simulatorService;
    }

    @PostMapping
    public ResponseEntity<OrderSubmissionResponse> submitOrder(@RequestBody OrderRequest request) {
        OrderSubmissionResponse response = planningService.submitOrder(request);
        if (response.replayed()) {
            return ResponseEntity.ok()
                    .header(SimulatorController.IDEMPOTENT_REPLAY_HEADER, "true")
                    .body(response);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping
    public List<OrderDto> prioritizedQueue(@RequestParam(required = false) String runId,
                                           @RequestParam(required = false) Long currentTick) {
        return planningService.prioritizedQueue(runId, currentTick);
    }

    @GetMapping("/{orderId}")
    public OrderSubmissionResponse getOrder(@PathVariable String orderId,
                                            @RequestParam(required = false) String runId) {
        return planningService.getOrder(runId, orderId);
    }

    @PostMapping("/plan")
    public PlanResponse plan(@RequestBody(required = false) PlanRequest request) {
        // Con il simulatore nello stesso processo, usiamo direttamente il suo snapshot corrente.
        var localSimulator = simulatorService.getIfAvailable();
        return planningService.planForRun(request, localSimulator == null ? null : localSimulator.currentSnapshot());
    }

    @GetMapping("/missions")
    public List<MissionDto> missions(@RequestParam(required = false) String runId) {
        return planningService.missions(runId);
    }

    @PostMapping("/missions/{missionId}/complete")
    public MissionDto completeMission(@PathVariable String missionId,
                                      @RequestParam(required = false) String runId) {
        return planningService.completeMission(runId, missionId);
    }
}
