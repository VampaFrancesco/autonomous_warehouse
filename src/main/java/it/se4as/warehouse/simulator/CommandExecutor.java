package it.se4as.warehouse.simulator;

import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Depot;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.PositionDto;
import it.se4as.warehouse.protocol.Protocol.RejectionReason;
import it.se4as.warehouse.protocol.Protocol.RobotStatus;
import it.se4as.warehouse.simulator.SimulatorService.MutableRobotState;
import it.se4as.warehouse.simulator.SimulatorService.SimulationRunState;

@FunctionalInterface
public interface CommandExecutor {

    CommandResultDto execute(SimulationRunState state, CommandDto command);

    static CommandExecutor defaultExecutor() {
        return CommandExecutor::executeDefault;
    }

    private static CommandResultDto executeDefault(SimulationRunState state, CommandDto command) {
        MutableRobotState robot = state.robot(command.robotId());
        Scenario scenario = state.scenario();
        if (robot.status() == RobotStatus.PICKING) {
            return reject(state, command, "Servizio di picking ancora in corso");
        }

        return switch (command.action()) {
            case MOVE -> {
                PositionDto dest = command.destination();
                if (!scenario.contains(dest.x(), dest.y())) {
                    yield CommandResultDto.rejected(
                            command, state.tick(), RejectionReason.INVALID_DESTINATION,
                            "Destinazione fuori dalla griglia dello scenario: " + dest
                    );
                }
                if (robot.energy() < scenario.getCostPerStep()) {
                    yield CommandResultDto.rejected(
                            command, state.tick(), RejectionReason.EXECUTION_REJECTED,
                            "Energia insufficiente per eseguire MOVE"
                    );
                }
                robot.setPosition(dest);
                robot.setEnergy(robot.energy() - scenario.getCostPerStep());
                robot.setStatus(robot.load() != null ? RobotStatus.CARRYING : RobotStatus.MOVING);
                yield complete(robot, command, state.tick(), "Robot spostato a " + dest);
            }
            case PICK -> {
                if (robot.load() != null) {
                    yield CommandResultDto.rejected(
                            command, state.tick(), RejectionReason.EXECUTION_REJECTED,
                            "Il robot trasporta già il contenitore " + robot.load()
                    );
                }
                Cell currentCell = robot.position().toCell();
                String container = scenario.getDepots().stream()
                        .filter(depot -> depot.cell().equals(currentCell))
                        .map(Depot::container)
                        .findFirst()
                        .orElse(null);
                if (container == null || state.isContainerCarried(container)) {
                    yield reject(state, command, "Nessun contenitore disponibile in questa cella di deposito");
                }
                robot.setLoad(container);
                robot.setStatus(RobotStatus.CARRYING);
                yield complete(robot, command, state.tick(), "Contenitore " + container + " caricato");
            }
            case START_SERVICE -> {
                Cell currentCell = robot.position().toCell();
                boolean atStation = scenario.getStations().stream().anyMatch(station -> station.cell().equals(currentCell));
                if (!atStation || robot.load() == null) {
                    yield reject(state, command, "Il picking richiede un contenitore a una postazione");
                }
                if (state.isPickingAt(robot.position())) {
                    yield reject(state, command, "Postazione di picking già occupata");
                }
                robot.startPicking(state.tick() + scenario.getPickingTicks());
                yield complete(robot, command, state.tick(), "Servizio di picking avviato");
            }
            case RETURN_CONTAINER -> {
                Cell currentCell = robot.position().toCell();
                boolean atHomeDepot = scenario.getDepots().stream().anyMatch(depot ->
                        depot.cell().equals(currentCell) && depot.container().equals(robot.load()));
                if (!atHomeDepot) {
                    yield reject(state, command, "Il contenitore va rilasciato nel proprio deposito");
                }
                robot.setLoad(null);
                robot.setStatus(RobotStatus.IDLE);
                yield complete(robot, command, state.tick(), "Contenitore rilasciato");
            }
            case CHARGE -> {
                robot.setEnergy(Math.min(scenario.getCapacity(), robot.energy() + scenario.getChargePerTick()));
                robot.setStatus(RobotStatus.CHARGING);
                yield complete(robot, command, state.tick(), "Ricarica eseguita");
            }
            case WAIT -> {
                robot.setStatus(RobotStatus.WAITING);
                yield complete(robot, command, state.tick(), "Attesa eseguita");
            }
            case ASSIGN_MISSION -> {
                PositionDto dest = command.destination();
                if (!scenario.contains(dest.x(), dest.y())) {
                    yield CommandResultDto.rejected(
                            command, state.tick(), RejectionReason.INVALID_DESTINATION,
                            "Destinazione missione fuori dalla griglia dello scenario: " + dest
                    );
                }
                robot.setStatus(robot.load() != null ? RobotStatus.CARRYING : RobotStatus.IDLE);
                yield complete(robot, command, state.tick(), "Missione " + command.missionId() + " assegnata");
            }
        };
    }

    private static CommandResultDto reject(SimulationRunState state, CommandDto command, String message) {
        return CommandResultDto.rejected(command, state.tick(), RejectionReason.EXECUTION_REJECTED, message);
    }

    private static CommandResultDto complete(MutableRobotState robot, CommandDto command, long tick, String message) {
        CommandResultDto result = CommandResultDto.executed(command, tick, message);
        robot.setLastResult(result);
        return result;
    }
}
