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
            return reject(state, command, RejectionReason.EXECUTION_REJECTED, "Servizio di picking ancora in corso");
        }

        return switch (command.action()) {
            case MOVE -> executeMove(state, scenario, robot, command);
            case PICK -> {
                if (robot.load() != null) {
                    yield reject(state, command, RejectionReason.EXECUTION_REJECTED,
                            "Il robot trasporta già il contenitore " + robot.load());
                }
                Cell currentCell = robot.position().toCell();
                String container = scenario.getDepots().stream()
                        .filter(depot -> depot.cell().equals(currentCell))
                        .map(Depot::container)
                        .findFirst()
                        .orElse(null);
                if (container == null || state.isContainerCarried(container)) {
                    yield reject(state, command, RejectionReason.EXECUTION_REJECTED,
                            "Nessun contenitore disponibile in questa cella di deposito");
                }
                robot.setLoad(container);
                robot.setStatus(RobotStatus.CARRYING);
                yield complete(robot, command, state.tick(), "Contenitore " + container + " caricato");
            }
            case START_SERVICE -> {
                Cell currentCell = robot.position().toCell();
                var station = scenario.getStations().stream()
                        .filter(candidate -> candidate.cell().equals(currentCell))
                        .findFirst().orElse(null);
                if (station == null || robot.load() == null) {
                    yield reject(state, command, RejectionReason.EXECUTION_REJECTED,
                            "Il picking richiede un contenitore a una postazione");
                }
                if (state.isStationUnavailable(station.id())) {
                    yield reject(state, command, RejectionReason.EXECUTION_REJECTED,
                            "Postazione di picking chiusa: " + station.id());
                }
                if (state.isPickingAt(robot.position())) {
                    yield reject(state, command, RejectionReason.EXECUTION_REJECTED,
                            "Postazione di picking già occupata");
                }
                robot.startPicking(state.tick() + scenario.getPickingTicks());
                yield complete(robot, command, state.tick(), "Servizio di picking avviato");
            }
            case RETURN_CONTAINER -> {
                Cell currentCell = robot.position().toCell();
                boolean atHomeDepot = scenario.getDepots().stream().anyMatch(depot ->
                        depot.cell().equals(currentCell) && depot.container().equals(robot.load()));
                if (!atHomeDepot) {
                    yield reject(state, command, RejectionReason.EXECUTION_REJECTED,
                            "Il contenitore va rilasciato nel proprio deposito");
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
                    yield reject(state, command, RejectionReason.INVALID_DESTINATION,
                            "Destinazione missione fuori dalla griglia dello scenario: " + dest);
                }
                robot.setStatus(robot.load() != null ? RobotStatus.CARRYING : RobotStatus.IDLE);
                yield complete(robot, command, state.tick(), "Missione " + command.missionId() + " assegnata");
            }
        };
    }

    private static CommandResultDto executeMove(SimulationRunState state,
                                                Scenario scenario,
                                                MutableRobotState robot,
                                                CommandDto command) {
        PositionDto destDto = command.destination();
        if (!scenario.contains(destDto.x(), destDto.y())) {
            return reject(state, command, RejectionReason.INVALID_DESTINATION,
                    "Destinazione fuori dalla griglia dello scenario: " + destDto);
        }

        Cell from = robot.position().toCell();
        Cell to = destDto.toCell();
        long manhattan = Math.abs((long) from.x() - to.x()) + Math.abs((long) from.y() - to.y());
        if (manhattan != 1L) {
            return reject(state, command, RejectionReason.NON_ADJACENT_MOVE,
                    "Mossa non adiacente da " + from + " a " + to);
        }
        if (state.isBlockedCell(to)) {
            return reject(state, command, RejectionReason.FORBIDDEN_CELL,
                    "Cella interdetta/chiusa: " + to);
        }
        if (state.isBlockedEdge(from, to)) {
            return reject(state, command, RejectionReason.BLOCKED_EDGE,
                    "Arco bloccato tra " + from + " e " + to);
        }
        if (state.hasMovedThisTick(robot.robotId())) {
            return reject(state, command, RejectionReason.EXECUTION_REJECTED,
                    "Il robot " + robot.robotId() + " ha già eseguito un movimento in questo tick");
        }

        // Controllo scambio opposto prima di CELL_OCCUPIED per segnalare esplicitamente CELL_SWAP
        if (state.isOppositeMoveRequestedOrExecuted(robot.robotId(), from, to)) {
            state.recordMoveAttempt(robot.robotId(), from, to);
            return reject(state, command, RejectionReason.CELL_SWAP,
                    "Scambio opposto vietato tra " + from + " e " + to);
        }
        if (state.isOccupiedAtTickStartByOther(robot.robotId(), to)) {
            state.recordMoveAttempt(robot.robotId(), from, to);
            return reject(state, command, RejectionReason.CELL_OCCUPIED,
                    "Cella " + to + " occupata a inizio tick da un altro robot");
        }
        if (state.isTargetReservedByOther(robot.robotId(), to)) {
            state.recordMoveAttempt(robot.robotId(), from, to);
            return reject(state, command, RejectionReason.DOUBLE_ENTRY,
                    "Doppio ingresso vietato nella cella " + to + " nello stesso tick");
        }
        if (robot.energy() < scenario.getCostPerStep()) {
            return reject(state, command, RejectionReason.EXECUTION_REJECTED,
                    "Energia insufficiente per eseguire MOVE");
        }

        state.recordExecutedMove(robot.robotId(), from, to);
        robot.setPosition(destDto);
        robot.setEnergy(robot.energy() - scenario.getCostPerStep());
        robot.setStatus(robot.load() != null ? RobotStatus.CARRYING : RobotStatus.MOVING);
        return complete(robot, command, state.tick(), "Robot spostato a " + destDto);
    }

    private static CommandResultDto reject(SimulationRunState state,
                                           CommandDto command,
                                           RejectionReason reason,
                                           String message) {
        return CommandResultDto.rejected(command, state.tick(), reason, message);
    }

    private static CommandResultDto complete(MutableRobotState robot, CommandDto command, long tick, String message) {
        CommandResultDto result = CommandResultDto.executed(command, tick, message);
        robot.setLastResult(result);
        return result;
    }
}
