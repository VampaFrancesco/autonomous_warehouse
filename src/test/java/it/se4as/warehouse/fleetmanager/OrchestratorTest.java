package it.se4as.warehouse.fleetmanager;

import it.se4as.warehouse.communication.ProtocolExceptionHandler.ProtocolException;
import it.se4as.warehouse.communication.ProtocolValidator;
import it.se4as.warehouse.model.OrderModels.OrderPriority;
import it.se4as.warehouse.model.OrderModels.OrderRequest;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Scenario;
import it.se4as.warehouse.simulator.SimulatorService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class OrchestratorTest {
    @Autowired Scenario scenario;
    @Autowired ProtocolValidator validator;
    @Autowired MockMvc api;

    @Test
    void retryAfterLostResponseResumesTheSamePlanAndRecordsOnlyOneTick() {
        var simulator = new SimulatorService(scenario, validator) {
            boolean lost = true;

            @Override
            public CommandResultDto sendCommand(CommandDto command) {
                var result = super.sendCommand(command);
                if (lost && command.robotId().equals("R2")) {
                    lost = false;
                    throw new IllegalStateException("Risposta persa dopo il movimento");
                }
                return result;
            }
        };
        List<Long> recorded = new ArrayList<>();
        var fleet = new Orchestrator(simulator, validator, scenario, (s, m, v) -> recorded.add(s.tick()));
        fleet.reset("retry");
        for (String id : List.of("A", "B")) {
            fleet.submitOrder(new OrderRequest("retry", "order-" + id, id, OrderPriority.ORDINARY, 20L, 0L));
        }
        fleet.planForRun(null);
        assertThatThrownBy(fleet::advanceTick).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fleet.planForRun(null)).isInstanceOf(ProtocolException.class);
        var completed = fleet.advanceTick();
        assertThat(completed.tick()).isEqualTo(1);
        assertThat(completed.robots()).allSatisfy(robot -> assertThat(robot.energy()).isEqualTo(29));
        assertThat(fleet.reconciliations("retry")).hasSize(2)
                .allSatisfy(report -> assertThat(report.status().name()).isEqualTo("CONFIRMED"));
        assertThat(recorded).containsExactly(0L, 1L);
    }

    @Test
    void dashboardUsesCoordinatorApiAndResetReplacesTheActiveRun() throws Exception {
        api.perform(get("/index.html")).andExpect(status().isOk());
        api.perform(post("/api/coordinator/reset?runId=alpha")).andExpect(status().isOk());
        api.perform(post("/api/orders").contentType(APPLICATION_JSON).content("""
                {"runId":"alpha","orderId":"order-A","containerId":"A","priority":"ORDINARY","deadline":20}
                """)).andExpect(status().isCreated());
        api.perform(post("/api/orders/plan").contentType(APPLICATION_JSON).content("""
                {"runId":"alpha","dispatchCommands":false}
                """)).andExpect(status().isOk());
        api.perform(post("/api/coordinator/tick")).andExpect(status().isOk());
        api.perform(get("/api/coordinator/state")).andExpect(status().isOk())
                .andExpect(jsonPath("$.snapshot.tick").value(1))
                .andExpect(jsonPath("$.missions[0].status").value("TO_DEPOT"))
                .andExpect(jsonPath("$.scenario.robots.length()").value(2));
        api.perform(post("/api/coordinator/reset?runId=beta")).andExpect(status().isOk());
        api.perform(get("/api/coordinator/state"))
                .andExpect(jsonPath("$.snapshot.runId").value("beta"))
                .andExpect(jsonPath("$.missions").isEmpty())
                .andExpect(jsonPath("$.queue").isEmpty());
        api.perform(get("/api/coordinator/runs/alpha/snapshot")).andExpect(status().isNotFound());
        api.perform(post("/api/coordinator/reset")).andExpect(status().isOk());
    }
}
