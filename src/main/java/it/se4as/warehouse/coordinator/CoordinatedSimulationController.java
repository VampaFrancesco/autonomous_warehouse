package it.se4as.warehouse.coordinator;

import it.se4as.warehouse.protocol.Protocol.SimulationEventDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("coordinator")
@RequestMapping("/api/coordinator")
public class CoordinatedSimulationController {

    private final CoordinatedSimulation simulation;

    public CoordinatedSimulationController(CoordinatedSimulation simulation) {
        this.simulation = simulation;
    }

    @PostMapping("/tick")
    public SnapshotDto advanceTick() {
        return simulation.advanceTick();
    }

    @PostMapping("/reset")
    public SnapshotDto reset(@RequestParam(required = false) String runId) {
        return simulation.reset(runId);
    }

    @PostMapping("/events")
    public ResponseEntity<Void> scheduleEvent(@RequestBody SimulationEventDto event) {
        simulation.scheduleEvent(event);
        return ResponseEntity.noContent().build();
    }
}
