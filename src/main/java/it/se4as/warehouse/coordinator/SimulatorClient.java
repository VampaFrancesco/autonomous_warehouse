package it.se4as.warehouse.coordinator;

import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.SimulationEventDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;

public interface SimulatorClient {

    SnapshotDto fetchSnapshot();

    SnapshotDto advanceTick();

    SnapshotDto reset(String runId);

    CommandResultDto sendCommand(CommandDto command);

    default void scheduleEvent(SimulationEventDto event) {
        throw new UnsupportedOperationException("Il client non supporta la programmazione degli eventi");
    }
}
