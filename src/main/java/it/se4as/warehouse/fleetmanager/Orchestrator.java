package it.se4as.warehouse.fleetmanager;

import it.se4as.warehouse.communication.CommandReports.CommandDispatchResponseDto;
import it.se4as.warehouse.communication.CommandReports.ReconciliationReportDto;
import it.se4as.warehouse.communication.CommandReports.SnapshotIngestionResponseDto;
import it.se4as.warehouse.communication.ProtocolExceptionHandler.ProtocolException;
import it.se4as.warehouse.communication.ProtocolValidator;
import it.se4as.warehouse.communication.SimulatorClient;
import it.se4as.warehouse.fleetmanager.knowledge.Knowledge;
import it.se4as.warehouse.fleetmanager.knowledge.TrackedCommand;
import it.se4as.warehouse.fleetmanager.mape.Analyzer;
import it.se4as.warehouse.fleetmanager.mape.Executor;
import it.se4as.warehouse.fleetmanager.mape.Monitor;
import it.se4as.warehouse.fleetmanager.mape.Planner.StepProposal;
import it.se4as.warehouse.fleetmanager.mape.Planner;
import it.se4as.warehouse.fleetmanager.planning.AssignmentPlanner;
import it.se4as.warehouse.fleetmanager.planning.EnergyEstimator;
import it.se4as.warehouse.fleetmanager.planning.GridRouter;
import it.se4as.warehouse.fleetmanager.planning.OrderBook;
import it.se4as.warehouse.model.MapConstraints;
import it.se4as.warehouse.model.OrderModels.MissionDto;
import it.se4as.warehouse.model.OrderModels.MissionStatus;
import it.se4as.warehouse.model.OrderModels.OrderDto;
import it.se4as.warehouse.model.OrderModels.OrderRequest;
import it.se4as.warehouse.model.OrderModels.OrderSubmissionResponse;
import it.se4as.warehouse.model.OrderModels.PlanRequest;
import it.se4as.warehouse.model.OrderModels.PlanResponse;
import it.se4as.warehouse.model.Protocol.CommandDto;
import it.se4as.warehouse.model.Protocol.CommandResultDto;
import it.se4as.warehouse.model.Protocol.SimulationEventDto;
import it.se4as.warehouse.model.Protocol.SnapshotDto;
import it.se4as.warehouse.model.Scenario;
import it.se4as.warehouse.reporting.RunLogger;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Un solo ciclo di controllo per simulatore locale e remoto.
 * Le operazioni pubbliche sono serializzate per non intercalare ordini, tick e reset.
 */
@Service
@Profile("!simulator")
public class Orchestrator {
    private final SimulatorClient simulator;
    private final Monitor monitor;
    private final Analyzer analyzer;
    private final Planner planner;
    private final Executor executor;
    private final OrderBook orders;
    private final AssignmentPlanner assignments;
    private final RunLogger logger;
    private final Scenario scenario;
    private Knowledge state = new Knowledge();
    private List<StepProposal> pendingPlan;

    public Orchestrator(SimulatorClient simulator, ProtocolValidator validator, Scenario scenario, RunLogger logger) {
        this.simulator = simulator;
        this.scenario = scenario;
        this.logger = logger;
        var router = new GridRouter(scenario);
        var energy = new EnergyEstimator(scenario, router);
        monitor = new Monitor(validator, scenario.getPickingTicks());
        analyzer = new Analyzer(router);
        planner = new Planner(scenario, router, energy);
        executor = new Executor(simulator, validator);
        orders = new OrderBook(scenario);
        assignments = new AssignmentPlanner(scenario, energy, orders);
    }

    public synchronized SnapshotDto advanceTick() {
        // Se invio o verifica falliscono, riproviamo il piano senza avanzare il tempo.
        if (pendingPlan == null) {
            monitor.observe(state, simulator.advanceTick());
            var analysis = analyzer.analyze(state);
            pendingPlan = planner.plan(state, analysis);
        }
        executor.execute(state, pendingPlan);
        var observed = simulator.fetchSnapshot();
        var verification = monitor.verify(state, observed);
        pendingPlan = null;
        logger.record(observed, state.missions(), verification);
        return observed;
    }

    public synchronized SnapshotDto reset(String runId) {
        var fresh = simulator.reset(runId);
        clearAll();
        ingestSnapshot(fresh);
        return fresh;
    }

    public synchronized void clearAll() {
        state = new Knowledge();
        pendingPlan = null;
    }

    public synchronized void scheduleEvent(SimulationEventDto event) {
        simulator.scheduleEvent(event);
    }

    public record Dashboard(Scenario scenario, SnapshotDto snapshot, List<OrderDto> queue, List<MissionDto> missions) {}

    public synchronized Dashboard dashboard() {
        if (state.snapshot() == null) syncFromSimulator();
        return new Dashboard(scenario, state.snapshot(), OrderBook.queue(state, state.tick()), state.missions());
    }

    public synchronized OrderSubmissionResponse submitOrder(OrderRequest request) {
        requireIdle();
        return orders.submit(state, request);
    }

    public synchronized List<OrderDto> prioritizedQueue(String runId, Long tick) {
        if (!state.resolve(runId).equals(state.runId())) return List.of();
        return OrderBook.queue(state, tick == null ? state.tick() : tick);
    }

    public synchronized OrderSubmissionResponse getOrder(String runId, String id) {
        state.require(runId);
        var order = state.order(id);
        if (order == null) throw ProtocolException.notFound("ORDER_NOT_FOUND", "Ordine inesistente " + id);
        return new OrderSubmissionResponse(order, state.mission(order.missionId()), false);
    }

    public synchronized List<MissionDto> missions(String runId) {
        return state.resolve(runId).equals(state.runId()) ? state.missions() : List.of();
    }

    public synchronized MissionDto completeMission(String runId, String missionId) {
        state.require(runId);
        var mission = state.mission(missionId);
        if (mission == null) throw ProtocolException.notFound("MISSION_NOT_FOUND", "Missione inesistente " + missionId);
        if (mission.status() != MissionStatus.COMPLETED) {
            throw ProtocolException.conflict("MISSION_NOT_RETURNED", "Il contenitore deve rientrare al deposito");
        }
        return mission;
    }

    public synchronized int waitTicks(String runId, String robotId) {
        state.require(runId);
        return state.waitTicks(robotId);
    }

    public synchronized PlanResponse planForRun(PlanRequest request) {
        if (state.snapshot() == null) syncFromSimulator();
        if (request != null) state.require(request.runId());
        var constraints = request == null ? MapConstraints.NONE : request.toConstraints();
        PlanResponse plan = planAssignments(state.snapshot(), constraints);
        if (request != null && request.dispatchCommands()) {
            for (var mission : plan.newlyAssigned()) dispatchCommand(mission.initialCommand());
        }
        return plan;
    }

    public synchronized PlanResponse planAssignments(SnapshotDto snapshot) {
        return planAssignments(snapshot, MapConstraints.NONE);
    }

    public synchronized PlanResponse planAssignments(SnapshotDto snapshot, MapConstraints constraints) {
        requireIdle();
        monitor.validate(snapshot);
        state.select(snapshot.runId());
        state.setConstraints(constraints);
        return assignments.assign(state, snapshot);
    }

    public synchronized SnapshotIngestionResponseDto ingestSnapshot(SnapshotDto snapshot) {
        requireIdle();
        var result = monitor.observe(state, snapshot);
        if (snapshot.tick() == 0) logger.record(snapshot, state.missions(), result);
        return result;
    }

    public synchronized SnapshotIngestionResponseDto syncFromSimulator() {
        return ingestSnapshot(simulator.fetchSnapshot());
    }

    public synchronized SnapshotDto latestSnapshot(String runId) {
        state.require(runId);
        if (state.snapshot() == null) throw ProtocolException.notFound("RUN_NOT_FOUND", "Snapshot assente");
        return state.snapshot();
    }

    public synchronized CommandDispatchResponseDto dispatchCommand(CommandDto command) {
        requireIdle();
        return executor.dispatch(state, command);
    }

    public synchronized ReconciliationReportDto recordDispatchedCommand(CommandDto command, CommandResultDto result) {
        return executor.record(state, command, result);
    }

    public synchronized List<ReconciliationReportDto> reconciliations(String runId) {
        state.require(runId);
        return state.commands().stream().map(TrackedCommand::report).toList();
    }

    public synchronized ReconciliationReportDto reconciliation(String runId, String commandId) {
        state.require(runId);
        var command = state.command(commandId);
        if (command == null) throw ProtocolException.notFound("COMMAND_NOT_FOUND", "Comando non tracciato " + commandId);
        return command.report();
    }

    private void requireIdle() {
        if (pendingPlan != null) {
            throw ProtocolException.conflict("PENDING_TICK", "Riprovare il tick interrotto o eseguire il reset");
        }
    }
}
