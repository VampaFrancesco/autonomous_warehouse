package it.se4as.warehouse.coordinator;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.SimulationEventDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import it.se4as.warehouse.protocol.ProtocolExceptionHandler.ProtocolException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.HttpClientErrorException;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

@Component
@Profile("!simulator")
public class RestSimulatorClient implements SimulatorClient {

    private static final String ERROR_CODE = "SIMULATOR_COMMUNICATION_ERROR";

    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    @Autowired
    public RestSimulatorClient(ObjectProvider<RestClient.Builder> builderProvider,
                               ObjectMapper objectMapper,
                               @Value("${warehouse.simulator.base-url:http://localhost:8080}") String baseUrl) {
        this(buildDefaultRestClient(builderProvider.getIfAvailable(RestClient::builder), baseUrl), objectMapper);
    }

    public RestSimulatorClient(RestClient restClient, ObjectMapper objectMapper) {
        this.restClient = restClient;
        this.objectMapper = objectMapper;
    }

    private static RestClient buildDefaultRestClient(RestClient.Builder builder, String baseUrl) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(5));
        return builder.baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Override
    public SnapshotDto fetchSnapshot() {
        return readSnapshot(restClient.get().uri("/api/simulator/snapshot"));
    }

    @Override
    public SnapshotDto advanceTick() {
        return readSnapshot(restClient.post().uri("/api/simulator/tick"));
    }

    @Override
    public SnapshotDto reset(String runId) {
        return readSnapshot(restClient.post().uri(builder -> builder.path("/api/simulator/reset")
                .queryParamIfPresent("runId", Optional.ofNullable(runId)).build()));
    }

    private SnapshotDto readSnapshot(RestClient.RequestHeadersSpec<?> request) {
        try {
            SnapshotDto snapshot = request.accept(MediaType.APPLICATION_JSON).retrieve().body(SnapshotDto.class);
            if (snapshot == null) {
                throw ProtocolException.badGateway(ERROR_CODE, "Risposta snapshot vuota dal simulatore", null);
            }
            return snapshot;
        } catch (ProtocolException ex) {
            throw ex;
        } catch (RestClientException ex) {
            throw ProtocolException.badGateway(ERROR_CODE, "Errore nel recupero dello snapshot dal simulatore", ex);
        }
    }

    @Override
    public void scheduleEvent(SimulationEventDto event) {
        try {
            restClient.post().uri("/api/simulator/events")
                    .contentType(MediaType.APPLICATION_JSON).body(event).retrieve().toBodilessEntity();
        } catch (HttpClientErrorException.BadRequest ex) {
            throw ProtocolException.badRequest("INVALID_SIMULATION_EVENT", "Evento rifiutato dal simulatore", List.of());
        } catch (RestClientException ex) {
            throw ProtocolException.badGateway(ERROR_CODE, "Errore nella programmazione dell'evento", ex);
        }
    }

    @Override
    public CommandResultDto sendCommand(CommandDto command) {
        try {
            return restClient.post()
                    .uri("/api/simulator/commands")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(command)
                    .exchange((request, response) -> parseCommandResponse(response.getStatusCode(), response.getBody()));
        } catch (ProtocolException ex) {
            throw ex;
        } catch (RestClientException ex) {
            throw ProtocolException.badGateway(ERROR_CODE, "Errore nell'invio del comando al simulatore", ex);
        }
    }

    private CommandResultDto parseCommandResponse(HttpStatusCode statusCode, InputStream bodyStream) throws IOException {
        int code = statusCode.value();
        if (statusCode.is2xxSuccessful() || code == 400 || code == 409) {
            byte[] bytes = bodyStream.readAllBytes();
            if (bytes.length == 0) {
                throw ProtocolException.badGateway(ERROR_CODE, "Risposta vuota dal simulatore (HTTP " + code + ")", null);
            }
            try {
                CommandResultDto result = objectMapper.readValue(bytes, CommandResultDto.class);
                if (result == null || result.status() == null) {
                    throw ProtocolException.badGateway(ERROR_CODE,
                            "Risposta comando non interpretabile dal simulatore (HTTP " + code + ")", null);
                }
                return result;
            } catch (IOException ex) {
                throw ProtocolException.badGateway(ERROR_CODE,
                        "Impossibile deserializzare CommandResultDto dal simulatore (HTTP " + code + ")", ex);
            }
        }
        throw ProtocolException.badGateway(ERROR_CODE, "Risposta inattesa dal simulatore: HTTP " + code, null);
    }
}
