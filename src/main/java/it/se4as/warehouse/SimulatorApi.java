package it.se4as.warehouse;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static it.se4as.warehouse.Protocol.*;

@RestController
@Profile("simulator")
@RequestMapping("/simulation")
final class SimulatorApi {
    private final Warehouse.Scenario scenario;
    private Simulation simulation;

    SimulatorApi(Warehouse.Scenario scenario) {
        this.scenario = scenario;
        this.simulation = new Simulation(scenario);
    }

    @GetMapping("/snapshot")
    synchronized Snapshot snapshot() {
        return simulation.snapshot();
    }

    @PostMapping("/step")
    synchronized StepResult step(@RequestBody Step command) {
        try {
            return simulation.step(command);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
        }
    }

    @PostMapping("/reset")
    synchronized Snapshot reset() {
        simulation = new Simulation(scenario);
        return simulation.snapshot();
    }
}
