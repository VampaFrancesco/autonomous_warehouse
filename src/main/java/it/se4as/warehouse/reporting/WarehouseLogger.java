package it.se4as.warehouse.reporting;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.se4as.warehouse.communication.CommandReports.SnapshotIngestionResponseDto;
import it.se4as.warehouse.model.OrderModels.MissionDto;
import it.se4as.warehouse.model.OrderModels.MissionEventType;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;

@Service
@Profile("!simulator")
public class WarehouseLogger implements RunLogger {
    private static final Logger log = LoggerFactory.getLogger(WarehouseLogger.class);
    private final InfluxTelemetry influx;
    private final ObjectMapper json;
    private final String directory;
    private String execution = UUID.randomUUID().toString();

    public WarehouseLogger(InfluxTelemetry influx, ObjectMapper json,
                           @Value("${warehouse.logs:}") String directory) {
        this.influx = influx;
        this.json = json;
        this.directory = directory;
    }

    record Tick(SnapshotDto snapshot, List<MissionDto> missions, SnapshotIngestionResponseDto verification) {}

    @Override
    public void record(SnapshotDto snapshot, List<MissionDto> missions, SnapshotIngestionResponseDto verification) {
        if (snapshot.tick() == 0) execution = UUID.randomUUID().toString();
        try {
            if (!directory.isBlank()) save(new Tick(snapshot, missions, verification));
        } catch (IOException | RuntimeException e) {
            log.warn("Log su disco non disponibile al tick {}: {}", snapshot.tick(), e.getMessage());
        }
        try {
            influx.write(snapshot, execution);
        } catch (RuntimeException e) {
            // Un problema di archiviazione non deve far ripetere un movimento.
            log.warn("Scrittura InfluxDB fallita al tick {}: {}", snapshot.tick(), e.getMessage());
        }
    }

    private void save(Tick tick) throws IOException {
        Path folder = Files.createDirectories(Path.of(directory, execution));
        Files.writeString(folder.resolve("ticks.jsonl"), json.writeValueAsString(tick) + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        StringBuilder csv = new StringBuilder("runId,tick,orderId,missionId,robotId,stationId,status,delivery,returned\n");
        var snapshot = tick.snapshot();
        for (var mission : tick.missions()) {
            csv.append(field(snapshot.runId())).append(snapshot.tick()).append(',')
                    .append(field(mission.orderId())).append(field(mission.missionId()))
                    .append(field(mission.robotId())).append(field(mission.stationId()))
                    .append(mission.status()).append(',').append(eventTick(mission, MissionEventType.DELIVERY_CONFIRMED))
                    .append(',').append(eventTick(mission, MissionEventType.CONTAINER_RETURNED)).append('\n');
        }
        Files.writeString(folder.resolve("missions.csv"), csv);
    }

    private static String eventTick(MissionDto mission, MissionEventType type) {
        return mission.events().stream().filter(e -> e.type() == type)
                .map(e -> Long.toString(e.tick())).findFirst().orElse("");
    }

    private static String field(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\",";
    }
}
