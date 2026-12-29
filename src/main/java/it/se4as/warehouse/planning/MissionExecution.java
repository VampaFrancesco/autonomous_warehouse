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

final class MissionExecution {

    private MissionExecution() {
    }

    record StepProposal(MissionDto mission, CommandDto command, Cell currentCell) {
    }

    static List<Cell> currentPath(MissionDto mission) {
        return switch (mission.status()) {
            case ASSIGNED, TO_DEPOT -> mission.pickupPath();
            case TO_STATION -> mission.deliveryPath();
            case RETURNING -> mission.returnPath();
            default -> List.of();
        };
    }

    static StepProposal prepareStep(MissionDto mission, RobotTelemetryDto robot, long tick, long planVersion) {
        if (robot == null || robot.status() == RobotStatus.ERROR) {
            return new StepProposal(mission, null, null);
        }

        Cell currentCell = robot.position().toCell();
        boolean hasContainer = mission.containerId().equals(robot.load());
        if (mission.status() == MissionStatus.PICKING) {
            if (hasContainer && robot.status() == RobotStatus.CARRYING
                    && currentCell.equals(mission.deliveryPath().getLast())) {
                MissionDto returning = recordEvent(mission, MissionStatus.RETURNING,
                        MissionEventType.DELIVERY_CONFIRMED, tick, currentCell);
                return new StepProposal(returning, null, currentCell);
            }
            return new StepProposal(mission, null, currentCell);
        }

        CommandAction actionAtDestination;
        switch (mission.status()) {
            case ASSIGNED, TO_DEPOT -> {
                if (robot.load() != null) {
                    return new StepProposal(mission, null, currentCell);
                }
                actionAtDestination = CommandAction.PICK;
            }
            case TO_STATION -> {
                actionAtDestination = CommandAction.START_SERVICE;
            }
            case RETURNING -> {
                actionAtDestination = CommandAction.RETURN_CONTAINER;
            }
            default -> {
                return new StepProposal(mission, null, currentCell);
            }
        }

        List<Cell> path = currentPath(mission);
        int currentStep = path.indexOf(currentCell);
        if (currentStep < 0 || (actionAtDestination != CommandAction.PICK && !hasContainer)) {
            return new StepProposal(mission, null, currentCell);
        }

        boolean atDestination = currentStep == path.size() - 1;
        CommandAction action = atDestination ? actionAtDestination : CommandAction.MOVE;
        Cell destination = atDestination ? null : path.get(currentStep + 1);
        return travelStep(mission, tick, planVersion, currentCell, action, destination);
    }

    static StepProposal travelStep(MissionDto mission, long tick, long planVersion, Cell currentCell,
                                   CommandAction action, Cell destination) {
        CommandDto command = new CommandDto(
                mission.runId(), mission.robotId(),
                "cmd-mission-" + mission.missionId() + "-" + tick,
                planVersion, tick, action, mission.missionId(),
                destination == null ? null : PositionDto.fromCell(destination)
        );
        return new StepProposal(mission, command, currentCell);
    }

    static MissionDto applyOutcome(MissionDto mission,
                                   CommandDto executedCommand,
                                   CommandResultDto result,
                                   long tick,
                                   Cell currentCell) {
        if (executedCommand == null || result == null
                || result.status() != CommandStatus.EXECUTED
                || executedCommand.action() == CommandAction.WAIT) {
            return mission;
        }

        return switch (executedCommand.action()) {
            case MOVE -> mission.status() == MissionStatus.ASSIGNED
                    ? mission.withProgress(MissionStatus.TO_DEPOT, mission.events()) : mission;
            case PICK -> mission.withProgress(MissionStatus.TO_STATION, mission.events());
            case START_SERVICE -> mission.withProgress(MissionStatus.PICKING, mission.events());
            case RETURN_CONTAINER -> recordEvent(mission, MissionStatus.COMPLETED,
                    MissionEventType.CONTAINER_RETURNED, tick, currentCell);
            default -> throw new IllegalStateException("Azione non prevista dalla missione: " + executedCommand.action());
        };
    }

    private static MissionDto recordEvent(MissionDto mission, MissionStatus nextStatus, MissionEventType type,
                                          long tick, Cell cell) {
        List<MissionEvent> events = new ArrayList<>(mission.events());
        events.add(new MissionEvent(type, tick, cell));
        return mission.withProgress(nextStatus, events);
    }
}
