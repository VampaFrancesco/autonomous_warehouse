package it.se4as.warehouse.simulator;

import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.PositionDto;
import it.se4as.warehouse.model.Protocol.RobotStatus;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;

final class MutableRobotState {
    private final String robotId;
    private PositionDto position;
    private int energy;
    private RobotStatus status;
    private String load;
    private CommandResultDto lastResult;
    private long pickingUntilTick;

    MutableRobotState(String robotId, PositionDto position, int energy, RobotStatus status) {
        this.robotId = robotId;
        this.position = position;
        this.energy = energy;
        this.status = status;
    }

    public String robotId() { return robotId; }
    public PositionDto position() { return position; }
    public void setPosition(PositionDto position) { this.position = position; }
    public int energy() { return energy; }
    public void setEnergy(int energy) { this.energy = energy; }
    public RobotStatus status() { return status; }
    public void setStatus(RobotStatus status) { this.status = status; }
    public String load() { return load; }
    public void setLoad(String load) { this.load = load; }
    public CommandResultDto lastResult() { return lastResult; }
    public void setLastResult(CommandResultDto lastResult) { this.lastResult = lastResult; }

    void startPicking(long untilTick) {
        pickingUntilTick = untilTick;
        status = RobotStatus.PICKING;
    }

    void finishPicking(long tick) {
        if (status == RobotStatus.PICKING && tick >= pickingUntilTick) {
            status = RobotStatus.CARRYING;
        }
    }

    RobotTelemetryDto toTelemetryDto() {
        return new RobotTelemetryDto(robotId, position, energy, status, load, lastResult);
    }
}
