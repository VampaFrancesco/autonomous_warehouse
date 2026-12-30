package it.se4as.warehouse.fleetmanager.planning;

import it.se4as.warehouse.model.Cell;
import it.se4as.warehouse.model.Edge;
import it.se4as.warehouse.model.MapConstraints;
import it.se4as.warehouse.model.Scenario;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Queue;
import java.util.Set;

public class GridRouter {

    private static final int[][] DIRECTIONS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1}
    };

    private final Scenario scenario;
    private final Set<Edge> staticBlockedEdges;

    public GridRouter(Scenario scenario) {
        this.scenario = scenario;
        this.staticBlockedEdges = Edge.bothDirections(scenario.getBlockedEdges());
    }

    public Optional<List<Cell>> shortestPath(Cell start, Cell target) {
        return shortestPath(start, target, MapConstraints.NONE);
    }

    public Optional<List<Cell>> shortestPath(Cell start, Cell target, MapConstraints constraints) {
        MapConstraints effective = constraints == null ? MapConstraints.NONE : constraints;
        if (start == null || target == null
                || !scenario.contains(start.x(), start.y())
                || !scenario.contains(target.x(), target.y())
                || effective.blockedCells().contains(start)
                || effective.blockedCells().contains(target)) {
            return Optional.empty();
        }
        if (start.equals(target)) {
            return Optional.of(List.of(start));
        }

        Queue<Cell> queue = new ArrayDeque<>();
        Map<Cell, Cell> parent = new HashMap<>();
        queue.add(start);
        parent.put(start, null);

        while (!queue.isEmpty()) {
            Cell current = queue.poll();
            for (int[] dir : DIRECTIONS) {
                int nx = current.x() + dir[0];
                int ny = current.y() + dir[1];
                Cell next = new Cell(nx, ny);
                if (parent.containsKey(next) || !canTraverse(current, next, effective)) {
                    continue;
                }
                parent.put(next, current);
                if (next.equals(target)) {
                    return Optional.of(reconstructPath(parent, target));
                }
                queue.add(next);
            }
        }
        return Optional.empty();
    }

    public boolean canTraverse(Cell from, Cell to, MapConstraints constraints) {
        return Math.abs(from.x() - to.x()) + Math.abs(from.y() - to.y()) == 1
                && scenario.contains(to.x(), to.y()) && !constraints.blockedCells().contains(to)
                && !constraints.blockedEdges().contains(new Edge(from, to))
                && !constraints.blockedEdges().contains(new Edge(to, from))
                && !staticBlockedEdges.contains(new Edge(from, to));
    }

    public OptionalInt shortestDistance(Cell start, Cell target, MapConstraints constraints) {
        return shortestPath(start, target, constraints)
                .map(path -> OptionalInt.of(path.size() - 1))
                .orElseGet(OptionalInt::empty);
    }

    private static List<Cell> reconstructPath(Map<Cell, Cell> parent, Cell target) {
        List<Cell> path = new ArrayList<>();
        for (Cell cursor = target; cursor != null; cursor = parent.get(cursor)) {
            path.add(cursor);
        }
        Collections.reverse(path);
        return List.copyOf(path);
    }
}
