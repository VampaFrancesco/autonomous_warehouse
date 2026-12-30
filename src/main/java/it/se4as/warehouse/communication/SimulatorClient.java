package it.se4as.warehouse.communication;

import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.SimulationEventDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;

public interface SimulatorClient {

    SnapshotDto fetchSnapshot();

    SnapshotDto advanceTick();

    SnapshotDto reset(String runId);

    CommandResultDto sendCommand(CommandDto command);

    default void scheduleEvent(SimulationEventDto event) {
        throw new UnsupportedOperationException("Il client non supporta la programmazione degli eventi");
    }
}
