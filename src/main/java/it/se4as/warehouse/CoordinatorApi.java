package it.se4as.warehouse;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import static it.se4as.warehouse.Coordinator.*;
import static it.se4as.warehouse.Protocol.*;

@RestController
@Profile("coordinator")
@RequestMapping("/api")
final class CoordinatorApi {
    private final Warehouse.Scenario scenario;
    private final Coordinator coordinator;
    private final RestClient simulator;

    CoordinatorApi(Warehouse.Scenario scenario, RestClient.Builder builder,
            @Value("${warehouse.simulator.url:http://localhost:8081}") String simulatorUrl) {
        this.scenario = scenario;
        this.coordinator = new Coordinator(scenario);
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.simulator = builder.baseUrl(simulatorUrl).requestFactory(factory).build();
    }

    @GetMapping("/scenario")
    Warehouse.Scenario scenario() {
        return scenario;
    }

    @GetMapping("/state")
    synchronized State state() {
        try {
            Snapshot snapshot = snapshot();
            if (coordinator.pendingStep() == null) {
                coordinator.observe(snapshot);
            }
            return state(snapshot);
        } catch (IllegalStateException | RestClientException ex) {
            throw exchangeFailure(ex);
        }
    }

    @PostMapping("/orders")
    synchronized MissionView submit(@RequestBody Order order) {
        if (coordinator.pendingStep() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Confirm the current step before submitting an order");
        }
        try {
            return coordinator.submit(order, snapshot());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
        } catch (RestClientException ex) {
            throw exchangeFailure(ex);
        }
    }

    @PostMapping("/tick")
    synchronized State tick() {
        try {
            Step step = coordinator.pendingStep();
            if (step == null) {
                step = coordinator.prepare(snapshot());
            }
            StepResult result = simulator.post().uri("/simulation/step").body(step).retrieve().body(StepResult.class);
            if (result == null) {
                throw new IllegalStateException("Empty step response");
            }
            return state(coordinator.confirm(result));
        } catch (IllegalStateException | RestClientException ex) {
            throw exchangeFailure(ex);
        }
    }

    @PostMapping("/reset")
    synchronized State reset() {
        try {
            Snapshot initial = simulator.post().uri("/simulation/reset").retrieve().body(Snapshot.class);
            coordinator.reset(initial);
            return state(initial);
        } catch (IllegalStateException | RestClientException ex) {
            throw exchangeFailure(ex);
        }
    }

    private Snapshot snapshot() {
        return simulator.get().uri("/simulation/snapshot").retrieve().body(Snapshot.class);
    }

    private State state(Snapshot snapshot) {
        return new State(snapshot, coordinator.missions(), coordinator.events());
    }

    private ResponseStatusException exchangeFailure(RuntimeException ex) {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Simulator unavailable or inconsistent", ex);
    }

    record State(Snapshot snapshot, List<MissionView> missions, List<Event> events) {}
}
