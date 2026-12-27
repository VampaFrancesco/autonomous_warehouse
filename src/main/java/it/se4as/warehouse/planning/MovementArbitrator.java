package it.se4as.warehouse.planning;

import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Edge;
import it.se4as.warehouse.components.Scenario;
import it.se4as.warehouse.protocol.Protocol.CommandAction;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.protocol.Protocol.RejectionReason;
import it.se4as.warehouse.protocol.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.protocol.Protocol.SnapshotDto;
import it.se4as.warehouse.routing.GridRouter.MapConstraints;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
@Profile("!simulator")
public class MovementArbitrator {

    private final Scenario scenario;
    private final Set<Edge> staticBlockedEdges;

    public MovementArbitrator(Scenario scenario) {
        this.scenario = scenario;
        this.staticBlockedEdges = expandUndirected(scenario.getBlockedEdges());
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
        return arbitrate(snapshot, proposals, currentWaitTicks, constraints, Set.of());
    }

    public ArbitrationResult arbitrate(SnapshotDto snapshot,
                                       List<CommandDto> proposals,
                                       Map<String, Integer> currentWaitTicks,
                                       MapConstraints constraints,
                                       Set<Cell> preReservedCells) {
        MapConstraints effective = constraints == null ? MapConstraints.NONE : constraints;
        Map<String, Integer> nextWaitTicks = new LinkedHashMap<>(currentWaitTicks == null ? Map.of() : currentWaitTicks);

        Map<String, Cell> tickStartPositions = new HashMap<>();
        Map<Cell, String> occupiedAtStart = new HashMap<>();
        for (RobotTelemetryDto robot : snapshot.robots()) {
            Cell pos = robot.position().toCell();
            tickStartPositions.put(robot.robotId(), pos);
            occupiedAtStart.put(pos, robot.robotId());
        }

        Set<Cell> blockedCells = effective.blockedCells();
        Set<Edge> blockedEdges = effective.blockedEdges().isEmpty()
                ? staticBlockedEdges
                : union(staticBlockedEdges, expandUndirected(effective.blockedEdges()));

        List<MoveCandidate> moveCandidates = new ArrayList<>();
        Map<String, ArbitratedCommand> resolvedByRobot = new LinkedHashMap<>();

        for (CommandDto proposal : proposals) {
            if (proposal == null) {
                continue;
            }
            if (proposal.action() != CommandAction.MOVE) {
                resolvedByRobot.put(proposal.robotId(),
                        new ArbitratedCommand(proposal.robotId(), proposal, proposal, false, null));
                if (proposal.action() == CommandAction.WAIT) {
                    nextWaitTicks.merge(proposal.robotId(), 1, Integer::sum);
                } else {
                    nextWaitTicks.put(proposal.robotId(), 0);
                }
                continue;
            }
            Cell from = tickStartPositions.get(proposal.robotId());
            Cell to = proposal.destination() != null ? proposal.destination().toCell() : null;
            moveCandidates.add(new MoveCandidate(proposal, from, to));
        }

        // 1. Individua scambi opposti (A -> B e B -> A nello stesso tick)
        Set<String> swapRobots = detectSwaps(moveCandidates);

        // 2. Filtra le proposte MOVE ammissibili rispetto ai vincoli di mappa e occupazione di inizio tick
        List<MoveCandidate> eligibleMoves = new ArrayList<>();
        for (MoveCandidate candidate : moveCandidates) {
            RejectionReason immediateConflict = validateImmediate(
                    candidate, swapRobots, occupiedAtStart, blockedCells, blockedEdges
            );
            if (immediateConflict != null) {
                resolvedByRobot.put(candidate.robotId(), toWaitDecision(candidate.command(), immediateConflict));
                nextWaitTicks.merge(candidate.robotId(), 1, Integer::sum);
            } else {
                eligibleMoves.add(candidate);
            }
        }

        // 3. Arbitra i conflitti di doppio ingresso per (waitTicks DESC, robotId ASC)
        Map<String, Integer> baselineWait = currentWaitTicks == null ? Map.of() : currentWaitTicks;
        eligibleMoves.sort(Comparator
                .<MoveCandidate>comparingInt(c -> baselineWait.getOrDefault(c.robotId(), 0))
                .reversed()
                .thenComparing(MoveCandidate::robotId));

        Set<Cell> reservedCells = new HashSet<>(preReservedCells == null ? Set.of() : preReservedCells);
        Set<Edge> reservedEdges = new HashSet<>();

        for (MoveCandidate candidate : eligibleMoves) {
            Cell to = candidate.to();
            Edge undirectedEdge = canonicalEdge(candidate.from(), to);
            if (reservedCells.contains(to) || reservedEdges.contains(undirectedEdge)) {
                resolvedByRobot.put(candidate.robotId(), toWaitDecision(candidate.command(), RejectionReason.DOUBLE_ENTRY));
                nextWaitTicks.merge(candidate.robotId(), 1, Integer::sum);
            } else {
                reservedCells.add(to);
                reservedEdges.add(undirectedEdge);
                resolvedByRobot.put(candidate.robotId(),
                        new ArbitratedCommand(candidate.robotId(), candidate.command(), candidate.command(), false, null));
                nextWaitTicks.put(candidate.robotId(), 0);
            }
        }

        // Restituisce i vincitori/azioni prima dei WAIT per esecuzione pulita e deterministica
        List<ArbitratedCommand> ordered = new ArrayList<>(resolvedByRobot.size());
        for (ArbitratedCommand decision : resolvedByRobot.values()) {
            if (!decision.convertedToWait()) {
                ordered.add(decision);
            }
        }
        for (ArbitratedCommand decision : resolvedByRobot.values()) {
            if (decision.convertedToWait()) {
                ordered.add(decision);
            }
        }

        return new ArbitrationResult(ordered, nextWaitTicks, reservedCells, reservedEdges);
    }

    private RejectionReason validateImmediate(MoveCandidate candidate,
                                              Set<String> swapRobots,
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
        if (swapRobots.contains(candidate.robotId())) {
            return RejectionReason.CELL_SWAP;
        }
        String occupant = occupiedAtStart.get(to);
        if (occupant != null && !occupant.equals(candidate.robotId())) {
            return RejectionReason.CELL_OCCUPIED;
        }
        return null;
    }

    private static Set<String> detectSwaps(List<MoveCandidate> candidates) {
        Set<String> swapped = new HashSet<>();
        for (int i = 0; i < candidates.size(); i++) {
            MoveCandidate a = candidates.get(i);
            if (a.from() == null || a.to() == null) {
                continue;
            }
            for (int j = i + 1; j < candidates.size(); j++) {
                MoveCandidate b = candidates.get(j);
                if (b.from() == null || b.to() == null || a.robotId().equals(b.robotId())) {
                    continue;
                }
                if (a.from().equals(b.to()) && a.to().equals(b.from())) {
                    swapped.add(a.robotId());
                    swapped.add(b.robotId());
                }
            }
        }
        return swapped;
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

    private static Set<Edge> expandUndirected(Iterable<Edge> edges) {
        Set<Edge> expanded = new HashSet<>();
        for (Edge edge : edges) {
            if (edge != null && edge.first() != null && edge.second() != null) {
                expanded.add(edge);
                expanded.add(new Edge(edge.second(), edge.first()));
            }
        }
        return Set.copyOf(expanded);
    }

    private static Set<Edge> union(Set<Edge> first, Set<Edge> second) {
        Set<Edge> merged = new HashSet<>(first);
        merged.addAll(second);
        return Set.copyOf(merged);
    }

    private record MoveCandidate(CommandDto command, Cell from, Cell to) {
        String robotId() {
            return command.robotId();
        }
    }
}
