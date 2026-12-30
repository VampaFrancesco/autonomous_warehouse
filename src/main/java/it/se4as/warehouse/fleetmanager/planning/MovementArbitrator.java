package it.se4as.warehouse.fleetmanager.planning;

import it.se4as.warehouse.model.Cell;
import it.se4as.warehouse.model.Edge;
import it.se4as.warehouse.model.MapConstraints;
import it.se4as.warehouse.model.Protocol.CommandAction;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.RejectionReason;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import it.se4as.warehouse.model.Scenario;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class MovementArbitrator {

    private final Scenario scenario;
    private final Set<Edge> staticBlockedEdges;

    public MovementArbitrator(Scenario scenario) {
        this.scenario = scenario;
        this.staticBlockedEdges = Edge.bothDirections(scenario.getBlockedEdges());
    }

    public record ArbitratedCommand(
            String robotId,
            CommandDto originalCommand,
            CommandDto resolvedCommand,
            boolean convertedToWait,
            RejectionReason conflictReason
    ) {
    }

    public record ArbitrationResult(
            List<ArbitratedCommand> decisions,
            Map<String, Integer> updatedWaitTicks,
            Set<Cell> reservedCells,
            Set<Edge> reservedEdges
    ) {
        public ArbitrationResult {
            decisions = decisions == null ? List.of() : List.copyOf(decisions);
            updatedWaitTicks = updatedWaitTicks == null ? Map.of() : Map.copyOf(updatedWaitTicks);
            reservedCells = reservedCells == null ? Set.of() : Set.copyOf(reservedCells);
            reservedEdges = reservedEdges == null ? Set.of() : Set.copyOf(reservedEdges);
        }
    }

    public ArbitrationResult arbitrate(SnapshotDto snapshot,
                                       List<CommandDto> proposals,
                                       Map<String, Integer> currentWaitTicks,
                                       MapConstraints constraints) {
        MapConstraints effective = constraints == null ? MapConstraints.NONE : constraints;
        Map<String, Integer> waits = currentWaitTicks == null ? Map.of() : currentWaitTicks;
        Map<String, Integer> updated = new HashMap<>(waits);
        Set<Edge> blocked = new HashSet<>(staticBlockedEdges);
        blocked.addAll(Edge.bothDirections(effective.blockedEdges()));

        Map<String, RobotTelemetryDto> robots = snapshot.robotsById();
        Map<Cell, String> occupants = new HashMap<>();
        robots.forEach((id, robot) -> occupants.put(robot.position().toCell(), id));
        List<ArbitratedCommand> decisions = new ArrayList<>();
        List<MoveCandidate> moves = new ArrayList<>();
        Set<Edge> attempts = new HashSet<>();
        for (var command : proposals) {
            if (command == null) continue;
            if (command.action() != CommandAction.MOVE) {
                decisions.add(accept(command));
                continue;
            }
            var robot = robots.get(command.robotId());
            Cell from = robot == null ? null : robot.position().toCell();
            Cell to = command.destination() == null ? null : command.destination().toCell();
            moves.add(new MoveCandidate(command, from, to));
            if (from != null && to != null) attempts.add(new Edge(from, to));
        }

        // Chi attende da più tick prenota per primo. A parità decide l'ID.
        moves.sort(Comparator.comparingInt((MoveCandidate m) -> waits.getOrDefault(m.robotId(), 0))
                .reversed().thenComparing(MoveCandidate::robotId));
        Set<Cell> cells = new HashSet<>();
        Set<Edge> edges = new HashSet<>();
        for (MoveCandidate move : moves) {
            var reason = validateImmediate(move, attempts, occupants, effective.blockedCells(), blocked);
            if (reason == null) {
                Edge edge = canonicalEdge(move.from(), move.to());
                if (cells.contains(move.to()) || edges.contains(edge)) {
                    reason = RejectionReason.DOUBLE_ENTRY;
                } else {
                    cells.add(move.to());
                    edges.add(edge);
                }
            }
            decisions.add(reason == null ? accept(move.command()) : toWaitDecision(move.command(), reason));
        }

        decisions.sort(Comparator.comparing(ArbitratedCommand::convertedToWait));
        for (var decision : decisions) {
            if (decision.resolvedCommand().action() == CommandAction.WAIT) {
                updated.merge(decision.robotId(), 1, Integer::sum);
            } else {
                updated.put(decision.robotId(), 0);
            }
        }
        return new ArbitrationResult(decisions, updated, cells, edges);
    }

    private static ArbitratedCommand accept(CommandDto command) {
        return new ArbitratedCommand(command.robotId(), command, command, false, null);
    }

    private RejectionReason validateImmediate(MoveCandidate candidate,
                                              Set<Edge> attempts,
                                              Map<Cell, String> occupiedAtStart,
                                              Set<Cell> blockedCells,
                                              Set<Edge> blockedEdges) {
        Cell from = candidate.from();
        Cell to = candidate.to();
        if (from == null || to == null || !scenario.contains(to.x(), to.y())) {
            return RejectionReason.INVALID_DESTINATION;
        }
        long manhattan = Math.abs((long) from.x() - to.x()) + Math.abs((long) from.y() - to.y());
        if (manhattan != 1L) {
            return RejectionReason.NON_ADJACENT_MOVE;
        }
        if (blockedCells.contains(to)) {
            return RejectionReason.FORBIDDEN_CELL;
        }
        if (blockedEdges.contains(new Edge(from, to))) {
            return RejectionReason.BLOCKED_EDGE;
        }
        if (attempts.contains(new Edge(to, from))) {
            return RejectionReason.CELL_SWAP;
        }
        String occupant = occupiedAtStart.get(to);
        if (occupant != null && !occupant.equals(candidate.robotId())) {
            return RejectionReason.CELL_OCCUPIED;
        }
        return null;
    }

    private static ArbitratedCommand toWaitDecision(CommandDto original, RejectionReason reason) {
        CommandDto waitCommand = new CommandDto(
                original.runId(),
                original.robotId(),
                original.commandId() + "-wait",
                original.planVersion(),
                original.validTick(),
                CommandAction.WAIT,
                original.missionId(),
                null
        );
        return new ArbitratedCommand(original.robotId(), original, waitCommand, true, reason);
    }

    private static Edge canonicalEdge(Cell a, Cell b) {
        if (a.x() < b.x() || (a.x() == b.x() && a.y() <= b.y())) {
            return new Edge(a, b);
        }
        return new Edge(b, a);
    }

    private record MoveCandidate(CommandDto command, Cell from, Cell to) {
        String robotId() {
            return command.robotId();
        }
    }
}
