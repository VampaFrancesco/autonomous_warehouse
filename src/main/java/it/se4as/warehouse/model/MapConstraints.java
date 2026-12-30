package it.se4as.warehouse.model;

import it.se4as.warehouse.model.Protocol.SnapshotDto;

import java.util.HashSet;
import java.util.Set;

/** I vincoli richiesti per la run si sommano alle chiusure osservate al tick corrente. */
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

    public MapConstraints withSnapshot(SnapshotDto snapshot) {
        Set<Cell> blocked = new HashSet<>(blockedCells());
        blocked.addAll(snapshot.blockedCells());
        blocked.addAll(snapshot.unavailableRobotPositions().values());
        Set<Edge> edges = new HashSet<>(blockedEdges());
        edges.addAll(snapshot.blockedEdges());
        Set<String> stations = new HashSet<>(unavailableStations());
        stations.addAll(snapshot.unavailableStations());
        return new MapConstraints(blocked, edges, stations);
    }
}
