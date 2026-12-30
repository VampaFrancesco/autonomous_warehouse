package it.se4as.warehouse.model;

import java.util.HashSet;
import java.util.Set;

public record Edge(Cell first, Cell second) {
    public Edge reverse() {
        return new Edge(second, first);
    }

    /** Le chiusure della mappa valgono nei due sensi. */
    public static Set<Edge> bothDirections(Iterable<Edge> edges) {
        Set<Edge> expanded = new HashSet<>();
        for (Edge edge : edges) {
            expanded.add(edge);
            expanded.add(edge.reverse());
        }
        return Set.copyOf(expanded);
    }
}
