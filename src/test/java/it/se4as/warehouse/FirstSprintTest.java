package it.se4as.warehouse;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import static it.se4as.warehouse.Coordinator.*;
import static it.se4as.warehouse.Protocol.*;
import static it.se4as.warehouse.Warehouse.*;
import static org.assertj.core.api.Assertions.*;

class FirstSprintTest {
    private Simulation simulation;
    private Coordinator coordinator;

    @BeforeEach
    void start() throws Exception {
        Scenario scenario = new WarehouseApplication().scenario(new ObjectMapper(), new ClassPathResource("scenario.json"));
        simulation = new Simulation(scenario);
        coordinator = new Coordinator(scenario);
    }

    @Test
    void duplicateOrderProducesOneDeliveryAndOneReturn() {
        var order = new Order("O-1", "A", false, 20);
        assertThat(coordinator.submit(order, simulation.snapshot()))
                .isEqualTo(coordinator.submit(order, simulation.snapshot()));
        assertThatThrownBy(() -> coordinator.submit(new Order("O-1", "B", false, 20), simulation.snapshot()))
                .isInstanceOf(IllegalStateException.class);

        for (int i = 0; i < 15; i++) {
            coordinator.confirm(simulation.step(coordinator.prepare(simulation.snapshot())));
        }

        assertThat(coordinator.missions()).singleElement().satisfies(mission -> {
            assertThat(mission.status()).isEqualTo(Status.COMPLETE);
            assertThat(mission.robotId()).isEqualTo("R1");
            assertThat(mission.stationId()).isEqualTo("P1");
            assertThat(mission.deliveredAt()).isNotNull().isLessThan(mission.returnedAt());
        });
        assertThat(coordinator.events()).extracting(Event::type)
                .containsExactly("ASSIGNED", "DELIVERED", "RETURNED");
    }

    @Test
    void repeatedCommandAndRepeatedRequestAdvanceMovementOnlyOnce() {
        Snapshot start = simulation.snapshot();
        var move = new Command(start.runId(), "R1", "move-1", 1, start.tick(), Action.MOVE,
                null, null, new Cell(1, 1));
        var request = new Step(start.runId(), start.tick(), List.of(move, move));
        StepResult result = simulation.step(request);

        assertThat(result.receipts()).hasSize(2).allMatch(Receipt::applied);
        assertThat(result.receipts().getFirst()).isEqualTo(result.receipts().getLast());
        assertThat(simulation.step(request)).isEqualTo(result);
        assertThat(simulation.snapshot().robots()).filteredOn(robot -> robot.id().equals("R1"))
                .singleElement().satisfies(robot -> {
                    assertThat(robot.cell()).isEqualTo(new Cell(1, 1));
                    assertThat(robot.energy()).isEqualTo(29);
                });

        var stale = new Command(start.runId(), "R1", "stale", 1, start.tick(), Action.MOVE,
                null, null, new Cell(2, 1));
        assertThat(simulation.step(new Step(start.runId(), 1, List.of(stale))).receipts()).singleElement()
                .extracting(Receipt::applied).isEqualTo(false);
    }

    @Test
    void aRobotCannotEnterACellOccupiedAtTheStartOfTheTick() {
        Snapshot start = simulation.snapshot();
        var first = new Command(start.runId(), "R1", "a", 1, 0, Action.MOVE,
                null, null, new Cell(1, 1));
        var second = new Command(start.runId(), "R2", "b", 1, 0, Action.MOVE,
                null, null, new Cell(1, 0));
        simulation.step(new Step(start.runId(), 0, List.of(first, second)));

        var vacate = new Command(start.runId(), "R2", "c", 2, 1, Action.MOVE,
                null, null, new Cell(2, 0));
        var enter = new Command(start.runId(), "R1", "d", 2, 1, Action.MOVE,
                null, null, new Cell(1, 0));
        var result = simulation.step(new Step(start.runId(), 1, List.of(vacate, enter)));
        assertThat(result.receipts()).extracting(Receipt::applied).containsExactly(true, false);
    }
}
