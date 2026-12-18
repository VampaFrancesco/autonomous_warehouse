package it.se4as.warehouse.components;

import lombok.Getter;

import java.beans.ConstructorProperties;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Getter
public final class Scenario {

    private final int width;
    private final int height;
    private final int tickSeconds;
    private final int capacity;
    private final int costPerStep;
    private final int reserve;
    private final int chargePerTick;
    private final int pickingTicks;
    private final Cell parking;
    private final Cell charger;
    private final List<Robot> robots;
    private final List<Depot> depots;
    private final List<Station> stations;
    private final List<Edge> blockedEdges;


    @ConstructorProperties({
            "width", "height", "tickSeconds", "capacity", "costPerStep", "reserve",
            "chargePerTick", "pickingTicks", "parking", "charger",
            "robots", "depots", "stations", "blockedEdges"
    })
    public Scenario(int width, int height, int tickSeconds, int capacity, int costPerStep,
                    int reserve, int chargePerTick, int pickingTicks, Cell parking, Cell charger,
                    List<Robot> robots, List<Depot> depots, List<Station> stations,
                    List<Edge> blockedEdges) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Le dimensioni devono essere positive");
        }
        if (tickSeconds <= 0 || pickingTicks <= 0) {
            throw new IllegalArgumentException("La durata del tick e del picking deve essere positiva");
        }
        if (capacity <= 0 || reserve < 0 || reserve >= capacity || costPerStep <= 0
                || costPerStep > capacity - reserve || chargePerTick <= 0) {
            throw new IllegalArgumentException("Parametri energetici incoerenti");
        }

        this.width = width;
        this.height = height;
        this.tickSeconds = tickSeconds;
        this.capacity = capacity;
        this.costPerStep = costPerStep;
        this.reserve = reserve;
        this.chargePerTick = chargePerTick;
        this.pickingTicks = pickingTicks;

        if (robots == null || robots.isEmpty() || depots == null || depots.isEmpty()
                || stations == null || stations.isEmpty()) {
            throw new IllegalArgumentException("Lo scenario richiede almeno un robot, un deposito e una postazione");
        }

        Set<Cell> fixedCells = new HashSet<>();
        registerFixedCell(fixedCells, parking, "parcheggio");
        registerFixedCell(fixedCells, charger, "ricarica");

        Set<String> ids = new HashSet<>();
        for (Depot depot : depots) {
            if (depot == null) {
                throw new IllegalArgumentException("Deposito mancante");
            }
            requireUniqueId(ids, depot.id());
            requireUniqueId(ids, depot.container());
            registerFixedCell(fixedCells, depot.cell(), depot.id());
        }

        for (Station station : stations) {
            if (station == null) {
                throw new IllegalArgumentException("Postazione mancante");
            }
            requireUniqueId(ids, station.id());
            registerFixedCell(fixedCells, station.cell(), station.id());
        }

        Set<Cell> startingCells = new HashSet<>();
        for (Robot robot : robots) {
            if (robot == null) {
                throw new IllegalArgumentException("Robot mancante");
            }
            requireUniqueId(ids, robot.id());
            requireCellInGrid(robot.cell(), robot.id());
            if (!startingCells.add(robot.cell())) {
                throw new IllegalArgumentException("Due robot partono dalla stessa cella: " + robot.cell());
            }
        }

        validateBlockedEdges(blockedEdges);

        this.parking = parking;
        this.charger = charger;
        this.robots = List.copyOf(robots);
        this.depots = List.copyOf(depots);
        this.stations = List.copyOf(stations);
        this.blockedEdges = List.copyOf(blockedEdges);
    }

    public boolean contains(int x, int y) {
        return x >= 0 && x < width && y >= 0 && y < height;
    }

    private static void requireUniqueId(Set<String> ids, String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("ID mancante");
        }
        if (!ids.add(id)) {
            throw new IllegalArgumentException("ID duplicato: " + id);
        }
    }

    private void requireCellInGrid(Cell cell, String label) {
        if (cell == null || !contains(cell.x(), cell.y())) {
            throw new IllegalArgumentException("Cella fuori griglia o mancante per " + label);
        }
    }

    private void registerFixedCell(Set<Cell> fixedCells, Cell cell, String label) {
        requireCellInGrid(cell, label);
        if (!fixedCells.add(cell)) {
            throw new IllegalArgumentException("Cella già usata da un'altra risorsa per " + label + ": " + cell);
        }
    }

    private void validateBlockedEdges(List<Edge> blockedEdges) {
        if (blockedEdges == null) {
            throw new IllegalArgumentException("Elenco dei passaggi chiusi mancante");
        }

        Set<Edge> seen = new HashSet<>();
        for (Edge edge : blockedEdges) {
            if (edge == null) {
                throw new IllegalArgumentException("Passaggio chiuso mancante");
            }
            Cell first = edge.first();
            Cell second = edge.second();
            requireCellInGrid(first, "passaggio chiuso");
            requireCellInGrid(second, "passaggio chiuso");

            long distance = Math.abs((long) first.x() - second.x()) + Math.abs((long) first.y() - second.y());
            if (distance != 1) {
                throw new IllegalArgumentException("Un passaggio chiuso deve collegare celle adiacenti: " + edge);
            }
            if (seen.contains(new Edge(second, first)) || !seen.add(edge)) {
                throw new IllegalArgumentException("Passaggio chiuso duplicato: " + edge);
            }
        }
    }
}
