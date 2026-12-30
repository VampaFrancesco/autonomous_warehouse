package it.se4as.warehouse.reporting;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import it.se4as.warehouse.model.Cell;
import it.se4as.warehouse.model.Protocol.PositionDto;
import it.se4as.warehouse.model.Protocol.RobotStatus;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class WarehouseLoggerTest {
    @TempDir Path directory;

    @Test
    void writesOneBatchIncludingMissingTelemetryAndKeepsLocalFilesOnInfluxFailure() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var body = new AtomicReference<String>();
        server.createContext("/api/v2/write", request -> {
            body.set(new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            request.sendResponseHeaders(503, -1);
            request.close();
        });
        server.start();
        try {
            var influx = new InfluxTelemetry("http://127.0.0.1:" + server.getAddress().getPort(),
                    "test", "se4as", "warehouse");
            var logger = new WarehouseLogger(influx, new ObjectMapper(), directory.toString());
            var robot = new RobotTelemetryDto("R1", new PositionDto(1, 1), 29, RobotStatus.CARRYING, "A", null);
            var snapshot = new SnapshotDto("prova 1,à", 3L, 1L, 4L, List.of(robot), Set.of(), Set.of(),
                    Set.of(), Map.of("R2", new Cell(0, 0)));
            logger.record(snapshot, List.of(), null);
            assertThat(body.get().lines()).hasSize(2);
            assertThat(body.get()).contains("runId=prova\\ 1\\,à", "robotId=R1 online=true,energy=29i",
                    "robotId=R2 online=false,tick=3i");
            try (var folders = Files.list(directory)) {
                Path run = folders.findFirst().orElseThrow();
                assertThat(Files.readString(run.resolve("ticks.jsonl"))).contains("\"tick\":3");
                assertThat(Files.readString(run.resolve("missions.csv"))).startsWith("runId,tick,orderId");
            }
        } finally {
            server.stop(0);
        }
    }
}
