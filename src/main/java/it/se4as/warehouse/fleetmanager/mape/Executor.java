package it.se4as.warehouse.fleetmanager.mape;

import it.se4as.warehouse.communication.CommandReports.CommandDispatchResponseDto;
import it.se4as.warehouse.communication.CommandReports.ReconciliationReportDto;
import it.se4as.warehouse.communication.ProtocolExceptionHandler.ProtocolException;
import it.se4as.warehouse.communication.ProtocolValidator.CommandValidation;
import it.se4as.warehouse.communication.ProtocolValidator;
import it.se4as.warehouse.communication.SimulatorClient;
import it.se4as.warehouse.fleetmanager.knowledge.Knowledge;
import it.se4as.warehouse.fleetmanager.mape.Planner.StepProposal;
import it.se4as.warehouse.model.OrderModels.MissionDto;
import it.se4as.warehouse.model.OrderModels.MissionStatus;
import it.se4as.warehouse.model.Protocol.CommandAction;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.CommandStatus;
import it.se4as.warehouse.model.Protocol.RejectionReason;

import java.util.List;

/** Invia il piano e registra gli esiti. Al retry conserva gli stessi commandId. */
public final class Executor {
    private final SimulatorClient simulator;
    private final ProtocolValidator validator;

    public Executor(SimulatorClient simulator, ProtocolValidator validator) {
        this.simulator = simulator;
        this.validator = validator;
    }

    public void execute(Knowledge state, List<StepProposal> plan) {
        for (StepProposal step : plan) {
            CommandDto command = step.command();
            if (state.command(command.commandId()) != null) continue;

            var result = dispatch(state, command).result();
            MissionDto mission = step.mission();
            String robotId = command.robotId();
            if (command.action() == CommandAction.WAIT) {
                state.recordWait(robotId);
            } else if (result.status() == CommandStatus.EXECUTED) {
                state.recordProgress(robotId, mission.missionId(), step.currentCell());
                mission = MissionExecution.applyOutcome(mission, command, result, state.tick(), step.currentCell());
            } else if (command.action() == CommandAction.MOVE) {
                state.recordWait(robotId);
            }
            state.saveMission(mission);
            if (mission.status() == MissionStatus.COMPLETED) {
                state.completeOrder(mission.orderId(), command.missionId());
            }
        }
    }

    public CommandDispatchResponseDto dispatch(Knowledge state, CommandDto command) {
        validateCommandOrThrow(command);
        state.select(command.runId());
        CommandResultDto result = simulator.sendCommand(command);
        return new CommandDispatchResponseDto(result, track(state, command, result).status());
    }

    public ReconciliationReportDto record(Knowledge state, CommandDto command, CommandResultDto result) {
        validateCommandOrThrow(command);
        state.select(command.runId());
        return track(state, command, result);
    }

    private ReconciliationReportDto track(Knowledge state, CommandDto command, CommandResultDto result) {
        if (result == null || result.status() == null) {
            throw ProtocolException.badRequest("INVALID_COMMAND_RESULT", "Esito comando obbligatorio", List.of());
        }
        return state.track(command, result);
    }

    private void validateCommandOrThrow(CommandDto command) {
        CommandValidation validation = validator.validateCommand(command);
        if (!validation.valid()) {
            RejectionReason reason = validation.primaryReason();
            String code = reason != null ? reason.name() : RejectionReason.INVALID_FIELD.name();
            throw ProtocolException.badRequest(code, "Comando non valido", validation.errors());
        }
    }
}
