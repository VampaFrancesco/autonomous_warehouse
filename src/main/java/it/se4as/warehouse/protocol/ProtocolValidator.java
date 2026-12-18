package it.se4as.warehouse.protocol;

import it.se4as.warehouse.protocol.Protocol.CommandAction;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.CommandResultDto;
import it.se4as.warehouse.protocol.Protocol.CommandStatus;
import it.se4as.warehouse.protocol.Protocol.PositionDto;
import it.se4as.warehouse.protocol.Protocol.RejectionReason;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class ProtocolValidator {

    public record CommandValidation(boolean valid, RejectionReason primaryReason, List<String> errors) {

        public CommandValidation {
            errors = errors == null ? List.of() : List.copyOf(errors);
        }

        public static CommandValidation ok() {
            return new CommandValidation(true, null, List.of());
        }

        public static CommandValidation invalid(RejectionReason reason, List<String> errors) {
            return new CommandValidation(false, reason, errors);
        }

        public String joinedErrors() {
            return String.join("; ", errors);
        }
    }

    public CommandValidation validateCommand(CommandDto command) {
        if (command == null) {
            return CommandValidation.invalid(
                    RejectionReason.MISSING_REQUIRED_FIELD,
                    List.of("Il payload del comando è obbligatorio")
            );
        }

        List<String> errors = new ArrayList<>();
        RejectionReason primaryReason = null;

        if (isBlank(command.runId())) {
            primaryReason = first(primaryReason, RejectionReason.MISSING_REQUIRED_FIELD);
            errors.add("runId è obbligatorio");
        }
        if (isBlank(command.robotId())) {
            primaryReason = first(primaryReason, RejectionReason.MISSING_REQUIRED_FIELD);
            errors.add("robotId è obbligatorio");
        }
        if (isBlank(command.commandId())) {
            primaryReason = first(primaryReason, RejectionReason.MISSING_REQUIRED_FIELD);
            errors.add("commandId è obbligatorio");
        }
        if (command.planVersion() == null) {
            primaryReason = first(primaryReason, RejectionReason.MISSING_REQUIRED_FIELD);
            errors.add("planVersion è obbligatorio");
        } else if (command.planVersion() < 0) {
            primaryReason = first(primaryReason, RejectionReason.INVALID_FIELD);
            errors.add("planVersion non può essere negativo");
        }
        if (command.validTick() == null) {
            primaryReason = first(primaryReason, RejectionReason.MISSING_REQUIRED_FIELD);
            errors.add("validTick è obbligatorio");
        } else if (command.validTick() < 0) {
            primaryReason = first(primaryReason, RejectionReason.INVALID_FIELD);
            errors.add("validTick non può essere negativo");
        }

        CommandAction action = command.action();
        if (action == null) {
            primaryReason = first(primaryReason, RejectionReason.MISSING_REQUIRED_FIELD);
            errors.add("action è obbligatoria");
        } else {
            if (action.requiresMissionId() && isBlank(command.missionId())) {
                primaryReason = first(primaryReason, RejectionReason.MISSING_MISSION_ID);
                errors.add("missionId è obbligatorio per l'azione " + action);
            } else if (command.missionId() != null && command.missionId().isBlank()) {
                primaryReason = first(primaryReason, RejectionReason.INVALID_FIELD);
                errors.add("missionId non può essere vuoto");
            }
            if (action.requiresDestination() && command.destination() == null) {
                primaryReason = first(primaryReason, RejectionReason.MISSING_DESTINATION);
                errors.add("destination è obbligatoria per l'azione " + action);
            }
        }

        PositionDto destination = command.destination();
        if (destination != null && (destination.x() == null || destination.y() == null
                || destination.x() < 0 || destination.y() < 0)) {
            primaryReason = first(primaryReason, RejectionReason.INVALID_DESTINATION);
            errors.add("destination deve avere coordinate x e y intere non negative");
        }

        return errors.isEmpty()
                ? CommandValidation.ok()
                : CommandValidation.invalid(primaryReason, errors);
    }

    public List<String> validateSnapshot(SnapshotDto snapshot) {
        if (snapshot == null) {
            return List.of("Lo snapshot è obbligatorio");
        }

        List<String> errors = new ArrayList<>();
        if (isBlank(snapshot.runId())) {
            errors.add("runId è obbligatorio");
        }
        if (snapshot.tick() == null || snapshot.tick() < 0) {
            errors.add("tick è obbligatorio e deve essere >= 0");
        }
        if (snapshot.mapVersion() == null || snapshot.mapVersion() < 0) {
            errors.add("mapVersion è obbligatoria e deve essere >= 0");
        }
        if (snapshot.sequence() == null || snapshot.sequence() < 0) {
            errors.add("sequence è obbligatoria e deve essere >= 0");
        }

        List<RobotTelemetryDto> robots = snapshot.robots();
        if (robots == null) {
            errors.add("La lista robots è obbligatoria");
            return List.copyOf(errors);
        }

        Set<String> seenRobotIds = new HashSet<>();
        for (int i = 0; i < robots.size(); i++) {
            RobotTelemetryDto robot = robots.get(i);
            String prefix = "robots[" + i + "]";
            if (robot == null) {
                errors.add(prefix + " non può essere null");
                continue;
            }
            if (isBlank(robot.robotId())) {
                errors.add(prefix + ".robotId è obbligatorio");
            } else if (!seenRobotIds.add(robot.robotId())) {
                errors.add("robotId duplicato nello snapshot: " + robot.robotId());
            }

            String label = isBlank(robot.robotId()) ? prefix : robot.robotId();
            PositionDto position = robot.position();
            if (position == null || position.x() == null || position.y() == null
                    || position.x() < 0 || position.y() < 0) {
                errors.add("position mancante o invalida per robot " + label);
            }
            if (robot.energy() == null || robot.energy() < 0) {
                errors.add("energy mancante o negativa per robot " + label);
            }
            if (robot.status() == null) {
                errors.add("status obbligatorio per robot " + label);
            }
            if (robot.load() != null && robot.load().isBlank()) {
                errors.add("load non può essere vuoto per robot " + label);
            }
            validateLastResult(snapshot, robot, label, errors);
        }

        return List.copyOf(errors);
    }

    private void validateLastResult(SnapshotDto snapshot,
                                    RobotTelemetryDto robot,
                                    String label,
                                    List<String> errors) {
        CommandResultDto lastResult = robot.lastResult();
        if (lastResult == null) {
            return;
        }
        if (isBlank(lastResult.commandId())) {
            errors.add("lastResult.commandId obbligatorio per robot " + label);
        }
        if (isBlank(lastResult.runId())) {
            errors.add("lastResult.runId obbligatorio per robot " + label);
        } else if (!isBlank(snapshot.runId()) && !snapshot.runId().equals(lastResult.runId())) {
            errors.add("lastResult.runId incoerente con snapshot.runId per robot " + label);
        }
        if (isBlank(lastResult.robotId())) {
            errors.add("lastResult.robotId obbligatorio per robot " + label);
        } else if (!isBlank(robot.robotId()) && !robot.robotId().equals(lastResult.robotId())) {
            errors.add("lastResult.robotId incoerente con robot.robotId per robot " + label);
        }
        if (lastResult.status() == null) {
            errors.add("lastResult.status obbligatorio per robot " + label);
        } else if (lastResult.status() == CommandStatus.REJECTED && lastResult.rejectionReason() == null) {
            errors.add("lastResult.rejectionReason obbligatorio quando status è REJECTED per robot " + label);
        } else if (lastResult.status() != CommandStatus.REJECTED && lastResult.rejectionReason() != null) {
            errors.add("lastResult.rejectionReason non ammesso quando status non è REJECTED per robot " + label);
        }
        if (lastResult.tick() == null || lastResult.tick() < 0) {
            errors.add("lastResult.tick obbligatorio e >= 0 per robot " + label);
        }
        if (lastResult.planVersion() == null || lastResult.planVersion() < 0) {
            errors.add("lastResult.planVersion obbligatorio e >= 0 per robot " + label);
        }
    }

    private static RejectionReason first(RejectionReason current, RejectionReason candidate) {
        return current != null ? current : candidate;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
