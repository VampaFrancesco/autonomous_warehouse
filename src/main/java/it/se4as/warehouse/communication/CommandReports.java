package it.se4as.warehouse.communication;

import com.fasterxml.jackson.annotation.JsonInclude;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.CommandStatus;

import java.util.List;

public final class CommandReports {
    private CommandReports() {}

    public enum ReconciliationStatus {
        PENDING,
        CONFIRMED,
        DISCREPANCY
    }

    public enum DiscrepancyType {
        ROBOT_MISSING,
        MISSING_LAST_RESULT,
        COMMAND_ID_MISMATCH,
        RESULT_STATUS_MISMATCH,
        PLAN_VERSION_MISMATCH,
        REJECTION_REASON_MISMATCH,
        POSITION_MISMATCH,
        LOAD_MISMATCH,
        STATUS_MISMATCH
    }

    public record ReconciliationDiscrepancy(DiscrepancyType type, String detail) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ReconciliationReportDto(
            String commandId,
            String runId,
            String robotId,
            CommandStatus declaredStatus,
            ReconciliationStatus status,
            Long observedTick,
            List<ReconciliationDiscrepancy> discrepancies
    ) {
        public ReconciliationReportDto {
            discrepancies = discrepancies == null ? List.of() : List.copyOf(discrepancies);
        }
    }

    public record SnapshotIngestionResponseDto(
            boolean accepted,
            String runId,
            long tick,
            long mapVersion,
            long sequence,
            boolean allSynchronized,
            List<ReconciliationReportDto> reconciliations
    ) {
        public SnapshotIngestionResponseDto {
            reconciliations = reconciliations == null ? List.of() : List.copyOf(reconciliations);
        }
    }

    public record CommandDispatchResponseDto(
            CommandResultDto result,
            ReconciliationStatus reconciliationStatus
    ) {
    }
}
