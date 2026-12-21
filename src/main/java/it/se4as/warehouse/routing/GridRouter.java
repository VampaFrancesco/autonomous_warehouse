package it.se4as.warehouse.routing;

import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Edge;
import it.se4as.warehouse.components.Scenario;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Queue;
import java.util.Set;

@Component
@Profile("!simulator")
public class GridRouter {

    private static final int[][] DIRECTIONS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1}
    };

    private final Scenario scenario;
    private final Set<Edge> staticBlockedEdges;

    public GridRouter(Scenario scenario) {
        this.scenario = scenario;
        this.staticBlockedEdges = expandUndirected(scenario.getBlockedEdges());
    }

    public record MapConstraints(
            Set<Cell> blockedCells,
            Set<Edge> blockedEdges,
            Set<String> unavailableStations
    ) {
        public static final MapConstraints NONE = new MapConstraints(Set.of(), Set.of(), Set.of());

        public MapConstraints {
            blockedCells = blockedCells == null ? Set.of() : Set.copyOf(blockedCells);
            blockedEdges = blockedEdges == null ? Set.of() : Set.copyOf(blockedEdges);
            unavailableStations = unavailableStations == null ? Set.of() : Set.copyOf(unavailableStations);
        }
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

        Set<Edge> dynamicBlocked = effective.blockedEdges().isEmpty()
                ? Set.of()
                : expandUndirected(effective.blockedEdges());

        Queue<Cell> queue = new ArrayDeque<>();
        Map<Cell, Cell> parent = new HashMap<>();
        queue.add(start);
        parent.put(start, null);

        while (!queue.isEmpty()) {
            Cell current = queue.poll();
            for (int[] dir : DIRECTIONS) {
                int nx = current.x() + dir[0];
                int ny = current.y() + dir[1];
                if (!scenario.contains(nx, ny)) {
                    continue;
                }
                Cell next = new Cell(nx, ny);
                if (parent.containsKey(next) || effective.blockedCells().contains(next)) {
                    continue;
                }
                Edge step = new Edge(current, next);
                if (staticBlockedEdges.contains(step) || dynamicBlocked.contains(step)) {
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
}
