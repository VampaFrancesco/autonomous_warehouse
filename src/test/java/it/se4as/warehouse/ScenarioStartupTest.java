package it.se4as.warehouse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Depot;
import it.se4as.warehouse.components.Robot;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.components.Station;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class ScenarioStartupTest {

    private final ApplicationContextRunner application = new ApplicationContextRunner()
            .withUserConfiguration(WarehouseApplication.class);

    @TempDir
    Path directory;

    @Test
    void loadsDemoAtStartup() {
        application.run(context -> {
            assertThat(context).hasSingleBean(Scenario.class);
            Scenario scenario = context.getBean(Scenario.class);

            assertThat(scenario.getWidth()).isEqualTo(4);
            assertThat(scenario.getHeight()).isEqualTo(3);
            assertThat(scenario.getParking()).isEqualTo(new Cell(0, 0));
            assertThat(scenario.getCharger()).isEqualTo(new Cell(0, 2));
            assertThat(scenario.getRobots()).extracting(Robot::id).containsExactly("R1", "R2");
            assertThat(scenario.getDepots()).extracting(Depot::container).containsExactly("A", "B");
            assertThat(scenario.getStations()).extracting(Station::id).containsExactly("P1", "P2");
            assertThat(scenario.getTickSeconds()).isEqualTo(1);
            assertThat(scenario.getCapacity()).isEqualTo(30);
            assertThat(scenario.getCostPerStep()).isEqualTo(1);
            assertThat(scenario.getReserve()).isEqualTo(3);
            assertThat(scenario.getChargePerTick()).isEqualTo(5);
            assertThat(scenario.getPickingTicks()).isEqualTo(2);
        });
    }

    @Test
    void loadsAlternateLayoutFromExternalFile() throws IOException {
        Path file = directory.resolve("scenario alternativo.json");
        try (var input = new ClassPathResource("scenario-alternativo.json").getInputStream()) {
            Files.copy(input, file);
        }

        withScenario(file).run(context -> {
            assertThat(context).hasSingleBean(Scenario.class);
            Scenario scenario = context.getBean(Scenario.class);
            assertThat(scenario.getWidth()).isEqualTo(5);
            assertThat(scenario.getHeight()).isEqualTo(4);
            assertThat(scenario.getCharger()).isEqualTo(new Cell(0, 3));
            assertThat(scenario.getStations()).contains(new Station("P1", new Cell(4, 2)));
        });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidConfigurations")
    void rejectsInvalidScenarioDuringStartup(String description, Consumer<ObjectNode> change, String error)
            throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode scenario;
        try (var input = new ClassPathResource("scenario.json").getInputStream()) {
            scenario = (ObjectNode) mapper.readTree(input);
        }
        change.accept(scenario);
        Path file = directory.resolve("scenario-invalido.json");
        mapper.writeValue(file.toFile(), scenario);

        withScenario(file).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining(error);
        });
    }

    @Test
    void rejectsRepeatedJsonFieldDuringStartup() throws IOException {
        String demo = new ClassPathResource("scenario.json").getContentAsString(StandardCharsets.UTF_8);
        Path file = directory.resolve("campo-duplicato.json");
        Files.writeString(file, demo.replaceFirst("\\{", "{\"width\": 99,"));

        withScenario(file).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("Duplicate field 'width'");
        });
    }

    private ApplicationContextRunner withScenario(Path file) {
        return application.withPropertyValues("warehouse.scenario=" + file.toUri());
    }

    private static Stream<Arguments> invalidConfigurations() {
        return Stream.of(
                invalid("ID robot duplicato", json -> ((ObjectNode) json.path("robots").path(1)).put("id", "R1"),
                        "ID duplicato: R1"),
                invalid("ID contenitore duplicato",
                        json -> ((ObjectNode) json.path("depots").path(1)).put("container", "A"), "ID duplicato: A"),
                invalid("coordinate fuori griglia", json -> ((ObjectNode) json.path("charger")).put("x", 4),
                        "Cella fuori griglia o mancante per ricarica"),
                invalid("coordinata mancante", json -> ((ObjectNode) json.path("parking")).remove("x"),
                        "Missing creator property 'x'"),
                invalid("riserva pari alla capacità", json -> json.put("reserve", 30),
                        "Parametri energetici incoerenti")
        );
    }

    private static Arguments invalid(String description, Consumer<ObjectNode> change, String error) {
        return Arguments.of(description, change, error);
    }
}
