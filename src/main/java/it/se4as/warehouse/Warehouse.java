package it.se4as.warehouse;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class Warehouse {
    private Warehouse() {}

    public record Cell(int x, int y) {}

    public record Edge(Cell first, Cell second) {
        boolean matches(Cell from, Cell to) {
            return first.equals(from) && second.equals(to) || second.equals(from) && first.equals(to);
        }
    }

    public record Site(String id, Cell cell) {}
    public record Depot(String id, String container, Cell cell) {}

    public record Scenario(int width, int height, int tickSeconds, int capacity,
                           int costPerStep, int reserve, int chargePerTick, int pickingTicks,
                           Cell parking, Cell charger, List<Site> robots, List<Depot> depots,
                           List<Site> stations, List<Edge> blockedEdges) {
        public Scenario {
            if (width <= 0 || height <= 0 || tickSeconds <= 0 || capacity <= 0
                    || costPerStep <= 0 || costPerStep > capacity || reserve < 0
                    || reserve >= capacity || chargePerTick <= 0 || pickingTicks <= 0) {
                throw new IllegalArgumentException("Invalid dimensions, timing or energy parameters");
            }
            robots = List.copyOf(robots);
            depots = List.copyOf(depots);
            stations = List.copyOf(stations);
            blockedEdges = List.copyOf(blockedEdges);
            if (robots.isEmpty() || depots.isEmpty() || stations.isEmpty()) {
                throw new IllegalArgumentException("A scenario requires robots, depots and stations");
            }

            Set<String> ids = new HashSet<>();
            Set<Cell> fixedSites = new HashSet<>();
            Set<Cell> initialPositions = new HashSet<>();
            addCell(fixedSites, parking, width, height);
            addCell(fixedSites, charger, width, height);
            for (Site robot : robots) {
                addId(ids, robot.id());
                addCell(initialPositions, robot.cell(), width, height);
            }
            for (Depot depot : depots) {
                addId(ids, depot.id());
                addId(ids, depot.container());
                addCell(fixedSites, depot.cell(), width, height);
            }
            for (Site station : stations) {
                addId(ids, station.id());
                addCell(fixedSites, station.cell(), width, height);
            }
            for (Edge edge : blockedEdges) {
                if (!inside(edge.first(), width, height) || !inside(edge.second(), width, height)
                        || !adjacent(edge.first(), edge.second())) {
                    throw new IllegalArgumentException("Invalid blocked edge");
                }
            }
        }

        boolean contains(Cell cell) {
            return inside(cell, width, height);
        }

        boolean connected(Cell from, Cell to) {
            return contains(from) && contains(to) && adjacent(from, to)
                    && blockedEdges.stream().noneMatch(edge -> edge.matches(from, to));
        }

        List<Cell> neighbors(Cell cell) {
            return List.of(new Cell(cell.x() + 1, cell.y()), new Cell(cell.x(), cell.y() + 1),
                           new Cell(cell.x() - 1, cell.y()), new Cell(cell.x(), cell.y() - 1))
                    .stream().filter(next -> connected(cell, next)).toList();
        }

        Optional<Depot> depotFor(String container) {
            return depots.stream().filter(depot -> depot.container().equals(container)).findFirst();
        }

        private static void addId(Set<String> ids, String id) {
            if (id == null || id.isBlank() || !ids.add(id)) {
                throw new IllegalArgumentException("Missing or duplicate identifier: " + id);
            }
        }

        private static void addCell(Set<Cell> cells, Cell cell, int width, int height) {
            if (!inside(cell, width, height) || !cells.add(cell)) {
                throw new IllegalArgumentException("Invalid or duplicate cell: " + cell);
            }
        }
    }

    private static boolean inside(Cell cell, int width, int height) {
        return cell != null && cell.x() >= 0 && cell.y() >= 0 && cell.x() < width && cell.y() < height;
    }

    private static boolean adjacent(Cell first, Cell second) {
        return Math.abs(first.x() - second.x()) + Math.abs(first.y() - second.y()) == 1;
    }

    static Optional<List<Cell>> route(Scenario map, Cell start, Cell goal, Set<Cell> excluded) {
        if (!map.contains(start) || !map.contains(goal)) {
            return Optional.empty();
        }
        var previous = new HashMap<Cell, Cell>();
        var pending = new ArrayDeque<Cell>();
        previous.put(start, null);
        pending.add(start);
        while (!pending.isEmpty()) {
            Cell cell = pending.remove();
            if (cell.equals(goal)) {
                var path = new ArrayList<Cell>();
                for (Cell node = goal; node != null; node = previous.get(node)) {
                    path.add(node);
                }
                Collections.reverse(path);
                return Optional.of(List.copyOf(path));
            }
            for (Cell next : map.neighbors(cell)) {
                if (!excluded.contains(next) && !previous.containsKey(next)) {
                    previous.put(next, cell);
                    pending.add(next);
                }
            }
        }
        return Optional.empty();
    }
}
