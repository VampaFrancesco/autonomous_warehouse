package it.se4as.warehouse.planning;

import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.orders.OrderModels.MissionDto;
import it.se4as.warehouse.orders.OrderModels.MissionEvent;
import it.se4as.warehouse.orders.OrderModels.MissionEventType;
import it.se4as.warehouse.orders.OrderModels.MissionStatus;
import it.se4as.warehouse.protocol.Protocol.CommandAction;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.PositionDto;
import it.se4as.warehouse.protocol.Protocol.RobotStatus;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

final class MissionExecution {

    private MissionExecution() {
    }

    static MissionDto advance(MissionDto mission, RobotTelemetryDto robot, long tick, long planVersion,
                              Function<CommandDto, CommandResultDto> execute) {
        if (robot == null || robot.status() == RobotStatus.ERROR) {
            return mission;
        }

        Cell currentCell = robot.position().toCell();
        boolean hasContainer = mission.containerId().equals(robot.load());
        if (mission.status() == MissionStatus.PICKING) {
            if (hasContainer && robot.status() == RobotStatus.CARRYING
                    && currentCell.equals(mission.deliveryPath().getLast())) {
                return recordEvent(mission, MissionStatus.RETURNING, MissionEventType.DELIVERY_CONFIRMED,
                        tick, currentCell);
            }
            return mission;
        }

        List<Cell> path;
        CommandAction actionAtDestination;
        switch (mission.status()) {
            case ASSIGNED, TO_DEPOT -> {
                if (robot.load() != null) {
                    return mission;
                }
                path = mission.pickupPath();
                actionAtDestination = CommandAction.PICK;
            }
            case TO_STATION -> {
                path = mission.deliveryPath();
                actionAtDestination = CommandAction.START_SERVICE;
            }
            case RETURNING -> {
                path = mission.deliveryPath().reversed();
                actionAtDestination = CommandAction.RETURN_CONTAINER;
            }
            default -> {
                return mission;
            }
        }

        int currentStep = path.indexOf(currentCell);
        if (currentStep < 0 || (actionAtDestination != CommandAction.PICK && !hasContainer)) {
            return mission;
        }

        boolean atDestination = currentStep == path.size() - 1;
        CommandAction action = atDestination ? actionAtDestination : CommandAction.MOVE;
        PositionDto destination = atDestination ? null : PositionDto.fromCell(path.get(currentStep + 1));
        CommandDto command = new CommandDto(mission.runId(), mission.robotId(),
                "cmd-mission-" + mission.missionId() + "-" + tick, planVersion, tick, action,
                mission.missionId(), destination);
        if (execute.apply(command).status() != CommandStatus.EXECUTED) {
            return mission;
        }

        return switch (action) {
            case MOVE -> mission.status() == MissionStatus.ASSIGNED
                    ? mission.withProgress(MissionStatus.TO_DEPOT, mission.events()) : mission;
            case PICK -> mission.withProgress(MissionStatus.TO_STATION, mission.events());
            case START_SERVICE -> mission.withProgress(MissionStatus.PICKING, mission.events());
            case RETURN_CONTAINER -> recordEvent(mission, MissionStatus.COMPLETED,
                    MissionEventType.CONTAINER_RETURNED, tick, currentCell);
            default -> throw new IllegalStateException("Azione non prevista dalla missione: " + action);
        };
    }

    private static MissionDto recordEvent(MissionDto mission, MissionStatus nextStatus, MissionEventType type,
                                          long tick, Cell cell) {
        List<MissionEvent> events = new ArrayList<>(mission.events());
        events.add(new MissionEvent(type, tick, cell));
        return mission.withProgress(nextStatus, events);
    }
}
