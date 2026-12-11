package it.se4as.warehouse;

import java.util.List;
import java.util.Set;

import static it.se4as.warehouse.Warehouse.Cell;

public final class Protocol {
    private Protocol() {}

    public enum Action { MOVE, PICK, START_SERVICE, RETURN_CONTAINER, CHARGE }
    public enum Mode { IDLE, CARRYING, PICKING, SERVED, CHARGING }

    public record Command(String runId, String robotId, String commandId, long planVersion,
                          long validTick, Action action, String missionId, String container,
                          Cell destination) {}
    public record Receipt(String robotId, String commandId, long planVersion, long tick,
                          boolean applied, String detail) {}
    public record RobotState(String id, long sequence, Cell cell, int energy, Mode mode,
                             String container, String missionId, Receipt latest) {}
    public record Snapshot(String runId, long tick, long mapVersion, List<RobotState> robots,
                           Set<Cell> closedCells, Set<String> closedStations) {}
    public record Step(String runId, long tick, List<Command> commands) {}
    public record StepResult(Snapshot observed, List<Receipt> receipts) {}
}
