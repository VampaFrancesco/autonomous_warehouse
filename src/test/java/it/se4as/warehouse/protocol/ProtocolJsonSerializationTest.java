package it.se4as.warehouse.protocol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import it.se4as.warehouse.protocol.Protocol.CommandAction;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.PositionDto;
import it.se4as.warehouse.protocol.Protocol.RejectionReason;
import it.se4as.warehouse.protocol.Protocol.RobotStatus;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProtocolJsonSerializationTest {

    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }

    @Test
    void serializesAndDeserializesSnapshotWithLoadAndLastResult() throws Exception {
        CommandResultDto lastResult = new CommandResultDto(
                "cmd-1", "run-1", "R1", CommandStatus.EXECUTED, null, "Robot spostato", 4L, 2L
        );
        SnapshotDto snapshot = new SnapshotDto(
                "run-1", 5L, 2L, 6L,
                List.of(
                        new RobotTelemetryDto("R1", new PositionDto(1, 1), 28, RobotStatus.CARRYING, "A", lastResult),
                        new RobotTelemetryDto("R2", new PositionDto(0, 0), 30, RobotStatus.IDLE, null, null)
                )
        );

        String json = mapper.writeValueAsString(snapshot);
        assertThat(mapper.readValue(json, SnapshotDto.class)).isEqualTo(snapshot);
        assertThat(json).contains("\"runId\":\"run-1\"", "\"mapVersion\":2", "\"sequence\":6", "\"load\":\"A\"");
    }

    @Test
    void serializesAndDeserializesCommandWithMissionIdAndDestination() throws Exception {
        CommandDto command = new CommandDto(
                "run-1", "R1", "cmd-move-1", 3L, 7L, CommandAction.MOVE, "M-10", new PositionDto(2, 1)
        );

        String json = mapper.writeValueAsString(command);
        assertThat(mapper.readValue(json, CommandDto.class)).isEqualTo(command);
        assertThat(json).contains("\"missionId\":\"M-10\"", "\"destination\":{\"x\":2,\"y\":1}");
    }

    @Test
    void serializesAndDeserializesCommandWithoutOptionalMissionIdAndDestination() throws Exception {
        CommandDto command = new CommandDto(
                "run-1", "R2", "cmd-wait-1", 3L, 7L, CommandAction.WAIT, null, null
        );

        String json = mapper.writeValueAsString(command);
        assertThat(json).doesNotContain("missionId").doesNotContain("destination");
        assertThat(mapper.readValue(json, CommandDto.class)).isEqualTo(command);

        String explicitNullJson = """
                {
                  "runId": "run-1",
                  "robotId": "R2",
                  "commandId": "cmd-wait-1",
                  "planVersion": 3,
                  "validTick": 7,
                  "action": "WAIT",
                  "missionId": null,
                  "destination": null
                }
                """;
        assertThat(mapper.readValue(explicitNullJson, CommandDto.class)).isEqualTo(command);
    }

    @Test
    void serializesAndDeserializesRejectedCommandResult() throws Exception {
        CommandResultDto rejected = new CommandResultDto(
                "cmd-stale", "run-1", "R1", CommandStatus.REJECTED,
                RejectionReason.STALE_PLAN_VERSION, "Versione del piano superata", 5L, 1L
        );

        String json = mapper.writeValueAsString(rejected);
        assertThat(mapper.readValue(json, CommandResultDto.class)).isEqualTo(rejected);
        assertThat(json).contains("\"status\":\"REJECTED\"", "\"rejectionReason\":\"STALE_PLAN_VERSION\"");
    }

    @Test
    void rejectsIncompleteJsonAndFloatAsInt() {
        assertThatThrownBy(() -> mapper.readValue("{\"runId\":\"run-1\",\"tick\":1", SnapshotDto.class))
                .isInstanceOf(JsonProcessingException.class);

        String floatEnergyJson = """
                {
                  "runId": "run-1", "tick": 1, "mapVersion": 1, "sequence": 1,
                  "robots": [{"robotId": "R1", "position": {"x": 0, "y": 1}, "energy": 25.5, "status": "IDLE"}]
                }
                """;
        assertThatThrownBy(() -> mapper.readValue(floatEnergyJson, SnapshotDto.class))
                .isInstanceOf(JsonProcessingException.class);
    }
}
