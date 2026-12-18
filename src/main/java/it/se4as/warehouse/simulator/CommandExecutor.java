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
                        .orElse("LOAD-" + command.missionId());
                robot.setLoad(container);
                robot.setStatus(RobotStatus.CARRYING);
                yield complete(robot, command, state.tick(), "Contenitore " + container + " caricato");
            }
            case START_SERVICE -> {
                robot.setStatus(RobotStatus.PICKING);
                yield complete(robot, command, state.tick(), "Servizio di picking avviato");
            }
            case RETURN_CONTAINER -> {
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

    private static CommandResultDto complete(MutableRobotState robot, CommandDto command, long tick, String message) {
        CommandResultDto result = CommandResultDto.executed(command, tick, message);
        robot.setLastResult(result);
        return result;
    }
}
