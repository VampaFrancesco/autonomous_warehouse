package it.se4as.warehouse.fleetmanager.knowledge;

import it.se4as.warehouse.communication.CommandReports.ReconciliationReportDto;
import it.se4as.warehouse.communication.ProtocolExceptionHandler.ProtocolException;
import it.se4as.warehouse.model.Cell;
import it.se4as.warehouse.model.MapConstraints;
import it.se4as.warehouse.model.OrderModels.MissionDto;
import it.se4as.warehouse.model.OrderModels.MissionStatus;
import it.se4as.warehouse.model.OrderModels.OrderDto;
import it.se4as.warehouse.model.OrderModels.OrderStatus;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.RobotStatus;
import it.se4as.warehouse.model.Protocol.RobotTelemetryDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import it.se4as.warehouse.model.Protocol;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Stato della sola esecuzione attiva. L'orchestratore serializza gli accessi. */
public final class Knowledge {
    private String runId;
    private SnapshotDto snapshot;
    private final Map<String, TrackedCommand> commands = new LinkedHashMap<>();
    private final Map<String, OrderDto> orders = new LinkedHashMap<>();
    private final Map<String, MissionDto> missions = new LinkedHashMap<>();
    private final Map<String, Integer> robotWaitTicks = new HashMap<>();
    private final Map<String, Suspension> suspensions = new HashMap<>();
    private final Map<String, Set<Cell>> retreats = new HashMap<>();
    private MapConstraints constraints = MapConstraints.NONE;
    private long planVersion;

    public String runId() { return runId; }
    public SnapshotDto snapshot() { return snapshot; }
    public long planVersion() { return planVersion; }
    public long nextPlanVersion() { return ++planVersion; }
    public MapConstraints constraints() { return constraints; }

    public void setConstraints(MapConstraints constraints) {
        this.constraints = constraints == null ? MapConstraints.NONE : constraints;
    }

    public void observe(SnapshotDto snapshot) {
        this.snapshot = snapshot;
        for (var robot : snapshot.robots()) {
            var last = robot.lastResult();
            if (last != null && last.planVersion() != null) {
                planVersion = Math.max(planVersion, last.planVersion());
            }
        }
    }

    public TrackedCommand command(String id) { return commands.get(id); }
    public Collection<TrackedCommand> commands() { return Collections.unmodifiableCollection(commands.values()); }

    public ReconciliationReportDto track(CommandDto command, CommandResultDto result) {
        var before = snapshot == null ? null : snapshot.robotsById().get(command.robotId());
        return commands.computeIfAbsent(command.commandId(),
                id -> new TrackedCommand(command, result, before)).report();
    }

    public OrderDto order(String id) { return orders.get(id); }
    public MissionDto mission(String id) { return missions.get(id); }
    public List<OrderDto> orders() { return List.copyOf(orders.values()); }
    public List<MissionDto> missions() { return List.copyOf(missions.values()); }

    public void saveOrder(OrderDto order) {
        orders.put(order.orderId(), order);
    }

    public void saveMission(MissionDto mission) {
        missions.put(mission.missionId(), mission);
    }

    public void assign(OrderDto order, MissionDto mission) {
        saveMission(mission);
        saveOrder(order.withStatus(OrderStatus.ASSIGNED, mission.missionId()));
    }

    public void completeOrder(String orderId, String missionId) {
        orders.computeIfPresent(orderId, (id, order) -> order.withStatus(OrderStatus.COMPLETED, missionId));
    }

    public int waitTicks(String robotId) { return robotWaitTicks.getOrDefault(robotId, 0); }
    public Map<String, Integer> waitTicks() { return Collections.unmodifiableMap(robotWaitTicks); }

    public void recordWait(String robotId) {
        robotWaitTicks.merge(robotId, 1, Integer::sum);
    }

    public void recordProgress(String robotId, String missionId, Cell previous) {
        // Un arretramento conserva la precedenza maturata in attesa.
        var retreat = retreats.get(missionId);
        if (retreat == null) robotWaitTicks.put(robotId, 0);
        else retreat.add(previous);
    }

    public Set<Cell> beginRetreat(String missionId) {
        return Collections.unmodifiableSet(retreats.computeIfAbsent(missionId, id -> new HashSet<>()));
    }

    public void clearRetreat(String missionId) {
        retreats.remove(missionId);
    }

    public Suspension suspension(String missionId) { return suspensions.get(missionId); }

    public void suspend(String missionId, Suspension suspension) {
        suspensions.put(missionId, suspension);
    }

    public void resume(String missionId) {
        if (suspensions.remove(missionId) != null) clearRetreat(missionId);
    }

    public long tick() {
        return snapshot == null ? 0 : snapshot.tick();
    }

    public String resolve(String requested) {
        if (requested == null || requested.isBlank()) {
            return runId == null ? Protocol.DEFAULT_RUN_ID : runId;
        }
        return requested.trim();
    }

    public void select(String id) {
        if (runId != null && !runId.equals(id)) {
            throw ProtocolException.conflict("RUN_ID_MISMATCH", "Run attiva " + runId + ". Eseguire il reset per cambiarla.");
        }
        runId = id;
    }

    public void require(String requested) {
        if (!resolve(requested).equals(runId)) {
            throw ProtocolException.notFound("RUN_NOT_FOUND", "Nessuno stato per la run " + requested);
        }
    }

    public record Suspension(MissionStatus phase, MapConstraints constraints, Set<Cell> occupied,
                             Set<String> busyStations, int energy, RobotStatus robotStatus) {
        public boolean matches(MapConstraints currentConstraints, Set<Cell> currentOccupied,
                               Set<String> currentBusyStations, RobotTelemetryDto robot) {
            return constraints.equals(currentConstraints) && occupied.equals(currentOccupied)
                    && busyStations.equals(currentBusyStations)
                    && energy == robot.energy() && robotStatus == robot.status();
        }
    }
}
