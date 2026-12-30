package it.se4as.warehouse.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.*;

public final class Protocol {

    public static final String DEFAULT_RUN_ID = "run-1";
    public static final String IDEMPOTENT_REPLAY_HEADER = "X-Idempotent-Replay";

    private Protocol() {
    }

    public enum RobotStatus {
        IDLE,
        MOVING,
        CARRYING,
        PICKING,
        CHARGING,
        WAITING,
        ERROR
    }

    public enum CommandAction {
        MOVE(false, true),
        PICK(true, false),
        START_SERVICE(true, false),
        RETURN_CONTAINER(true, false),
        CHARGE(false, false),
        WAIT(false, false),
        ASSIGN_MISSION(true, true);

        private final boolean missionIdRequired;
        private final boolean destinationRequired;

        CommandAction(boolean missionIdRequired, boolean destinationRequired) {
            this.missionIdRequired = missionIdRequired;
            this.destinationRequired = destinationRequired;
        }

        public boolean requiresMissionId() {
            return missionIdRequired;
        }

        public boolean requiresDestination() {
            return destinationRequired;
        }
    }

    public enum CommandStatus {
        ACCEPTED,
        EXECUTED,
        REJECTED
    }

    public enum RejectionReason {
        MISSING_REQUIRED_FIELD(true),
        INVALID_FIELD(true),
        MISSING_MISSION_ID(true),
        MISSING_DESTINATION(true),
        INVALID_DESTINATION(true),
        RUN_ID_MISMATCH(false),
        UNKNOWN_ROBOT(false),
        EXPIRED_TICK(false),
        TICK_MISMATCH(false),
        STALE_PLAN_VERSION(false),
        NON_ADJACENT_MOVE(false),
        FORBIDDEN_CELL(false),
        BLOCKED_EDGE(false),
        CELL_SWAP(false),
        CELL_OCCUPIED(false),
        DOUBLE_ENTRY(false),
        EXECUTION_REJECTED(false);

        private final boolean badRequest;

        RejectionReason(boolean badRequest) {
            this.badRequest = badRequest;
        }

        public boolean isBadRequest() {
            return badRequest;
        }
    }

    public record PositionDto(Integer x, Integer y) {

        public static PositionDto fromCell(Cell cell) {
            Objects.requireNonNull(cell, "cell non può essere null");
            return new PositionDto(cell.x(), cell.y());
        }

        public Cell toCell() {
            if (x == null || y == null) {
                throw new IllegalStateException("Coordinate x e y obbligatorie per la conversione in Cell");
            }
            return new Cell(x, y);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CommandDto(
            String runId,
            String robotId,
            String commandId,
            Long planVersion,
            Long validTick,
            CommandAction action,
            String missionId,
            PositionDto destination
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CommandResultDto(
            String commandId,
            String runId,
            String robotId,
            CommandStatus status,
            RejectionReason rejectionReason,
            String message,
            Long tick,
            Long planVersion
    ) {

        public static CommandResultDto executed(CommandDto command, long tick, String message) {
            return new CommandResultDto(
                    command.commandId(), command.runId(), command.robotId(),
                    CommandStatus.EXECUTED, null, message, tick, command.planVersion()
            );
        }

        public static CommandResultDto accepted(CommandDto command, long tick, String message) {
            return new CommandResultDto(
                    command.commandId(), command.runId(), command.robotId(),
                    CommandStatus.ACCEPTED, null, message, tick, command.planVersion()
            );
        }

        public static CommandResultDto rejected(CommandDto command, long tick, RejectionReason reason, String message) {
            return new CommandResultDto(
                    command != null ? command.commandId() : null,
                    command != null ? command.runId() : null,
                    command != null ? command.robotId() : null,
                    CommandStatus.REJECTED, reason, message, tick,
                    command != null ? command.planVersion() : null
            );
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RobotTelemetryDto(
            String robotId,
            PositionDto position,
            Integer energy,
            RobotStatus status,
            String load,
            CommandResultDto lastResult
    ) {
    }

    public enum SimulationEventType {
        CELL_CLOSURE,
        STATION_CLOSURE,
        BATTERY_CHANGE,
        TELEMETRY_LOSS,
        TELEMETRY_RESTORE
    }

    public record SimulationEventDto(
            SimulationEventType type,
            Long tick,
            Cell cell,
            String stationId,
            String robotId,
            Integer energy
    ) {
    }

    public record SnapshotDto(
            String runId,
            Long tick,
            Long mapVersion,
            Long sequence,
            List<RobotTelemetryDto> robots,
            Set<Cell> blockedCells,
            Set<String> unavailableStations,
            Set<Edge> blockedEdges,
            Map<String, Cell> unavailableRobotPositions
    ) {

        public SnapshotDto {
            robots = robots == null ? null : Collections.unmodifiableList(new ArrayList<>(robots));
            blockedCells = blockedCells == null ? Set.of() : Set.copyOf(blockedCells);
            unavailableStations = unavailableStations == null
                    ? Set.of()
                    : Set.copyOf(unavailableStations);
            blockedEdges = blockedEdges == null ? Set.of() : Set.copyOf(blockedEdges);
            unavailableRobotPositions = unavailableRobotPositions == null
                    ? Map.of() : Map.copyOf(unavailableRobotPositions);
        }

        public SnapshotDto(String runId, Long tick, Long mapVersion, Long sequence,
                           List<RobotTelemetryDto> robots) {
            this(runId, tick, mapVersion, sequence, robots, Set.of(), Set.of());
        }

        public SnapshotDto(String runId, Long tick, Long mapVersion, Long sequence,
                           List<RobotTelemetryDto> robots, Set<Cell> blockedCells, Set<String> unavailableStations) {
            this(runId, tick, mapVersion, sequence, robots, blockedCells, unavailableStations, Set.of(), Map.of());
        }

        @JsonIgnore
        public Map<String, RobotTelemetryDto> robotsById() {
            if (robots == null) {
                return Map.of();
            }
            Map<String, RobotTelemetryDto> index = new LinkedHashMap<>();
            for (RobotTelemetryDto robot : robots) {
                if (robot != null && robot.robotId() != null) {
                    index.put(robot.robotId(), robot);
                }
            }
            return Collections.unmodifiableMap(index);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApiErrorDto(
            String code,
            String message,
            List<String> details,
            Instant timestamp
    ) {

        public ApiErrorDto {
            details = details == null ? List.of() : List.copyOf(details);
        }

        public static ApiErrorDto of(String code, String message) {
            return new ApiErrorDto(code, message, List.of(), Instant.now());
        }

        public static ApiErrorDto of(String code, String message, List<String> details) {
            return new ApiErrorDto(code, message, details, Instant.now());
        }
    }
}
