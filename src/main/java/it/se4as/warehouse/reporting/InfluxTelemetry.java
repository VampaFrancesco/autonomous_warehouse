package it.se4as.warehouse.reporting;

import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.StringJoiner;

/** Un'unica richiesta InfluxDB 2 per tick. Il server assegna il timestamp reale. */
@Component
@Profile("!simulator")
public class InfluxTelemetry {
    private final RestClient client;
    private final String org;
    private final String bucket;

    public InfluxTelemetry(@Value("${warehouse.influx.url:}") String url,
                           @Value("${warehouse.influx.token:}") String token,
                           @Value("${warehouse.influx.org:se4as}") String org,
                           @Value("${warehouse.influx.bucket:warehouse}") String bucket) {
        this.org = org;
        this.bucket = bucket;
        if (url.isBlank()) {
            client = null;
            return;
        }
        if (token.isBlank()) throw new IllegalArgumentException("Configurare WAREHOUSE_INFLUX_TOKEN");
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1000);
        factory.setReadTimeout(1500);
        client = RestClient.builder().baseUrl(url).requestFactory(factory)
                .defaultHeader("Authorization", "Token " + token).build();
    }

    void write(SnapshotDto snapshot, String execution) {
        if (client == null) return;
        StringJoiner batch = new StringJoiner("\n");
        String prefix = "robot_telemetry,runId=" + tag(snapshot.runId()) + ",execution=" + execution + ",robotId=";
        for (RobotTelemetryDto robot : snapshot.robots()) {
            var last = robot.lastResult();
            String fields = " online=true,energy=" + robot.energy() + "i,x=" + robot.position().x()
                    + "i,y=" + robot.position().y() + "i,status=" + quoted(robot.status().name())
                    + ",load=" + quoted(robot.load());
            if (last != null) {
                fields += ",commandId=" + quoted(last.commandId()) + ",result=" + quoted(last.status().name());
            }
            batch.add(prefix + tag(robot.robotId()) + fields + metadata(snapshot));
        }
        for (var id : snapshot.unavailableRobotPositions().keySet()) {
            batch.add(prefix + tag(id) + " online=false" + metadata(snapshot));
        }
        if (batch.length() == 0) return;
        client.post().uri("/api/v2/write?org={org}&bucket={bucket}", org, bucket)
                .contentType(MediaType.TEXT_PLAIN).body(batch.toString().getBytes(StandardCharsets.UTF_8))
                .retrieve().toBodilessEntity();
    }

    private static String metadata(SnapshotDto s) {
        return ",tick=" + s.tick() + "i,sequence=" + s.sequence() + "i,mapVersion=" + s.mapVersion() + "i";
    }

    private static String tag(String value) {
        return escape(value).replace(" ", "\\ ").replace(",", "\\,").replace("=", "\\=");
    }

    private static String quoted(String value) {
        return "\"" + (value == null ? "" : escape(value).replace("\"", "\\\"")) + "\"";
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n");
    }
}
