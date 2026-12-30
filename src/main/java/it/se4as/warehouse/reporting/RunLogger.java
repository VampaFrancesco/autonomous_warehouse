package it.se4as.warehouse.reporting;

import it.se4as.warehouse.communication.CommandReports.SnapshotIngestionResponseDto;
import it.se4as.warehouse.model.OrderModels.MissionDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;

import java.util.List;

@FunctionalInterface
public interface RunLogger {
    void record(SnapshotDto snapshot, List<MissionDto> missions, SnapshotIngestionResponseDto verification);
}
