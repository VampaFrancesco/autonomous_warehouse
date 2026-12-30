package it.se4as.warehouse.fleetmanager.planning;

import it.se4as.warehouse.communication.ProtocolExceptionHandler.ProtocolException;
import it.se4as.warehouse.fleetmanager.knowledge.Knowledge;
import it.se4as.warehouse.model.Depot;
import it.se4as.warehouse.model.OrderModels.OrderDto;
import it.se4as.warehouse.model.OrderModels.OrderPriority;
import it.se4as.warehouse.model.OrderModels.OrderRequest;
import it.se4as.warehouse.model.OrderModels.OrderStatus;
import it.se4as.warehouse.model.OrderModels.OrderSubmissionResponse;
import it.se4as.warehouse.model.Scenario;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Regole di inserimento, unicità e precedenza degli ordini. */
public final class OrderBook {
    static final long STARVATION_THRESHOLD_TICKS = 12L;
    final Map<String, Depot> depotsByContainer = new HashMap<>();

    public OrderBook(Scenario scenario) {
        for (Depot depot : scenario.getDepots()) {
            depotsByContainer.put(depot.container(), depot);
        }
    }

    public OrderSubmissionResponse submit(Knowledge state, OrderRequest request) {
        validateOrderRequest(request);
        state.select(state.resolve(request.runId()));
        OrderDto existing = state.order(request.orderId());
        if (existing != null) {
            verifyIdempotentPayload(existing, request);
            return new OrderSubmissionResponse(existing, state.mission(existing.missionId()), true);
        }
        long arrival = request.arrivalTick() == null ? state.tick() : request.arrivalTick();
        OrderDto order = new OrderDto(state.runId(), request.orderId(), request.containerId(),
                request.priority(), request.deadline(), arrival, OrderStatus.QUEUED, null);
        state.saveOrder(order);
        return new OrderSubmissionResponse(order, null, false);
    }

    public static List<OrderDto> queue(Knowledge state, long tick) {
        if (tick < 0) {
            throw ProtocolException.badRequest("INVALID_TICK", "currentTick non può essere negativo", List.of());
        }
        return state.orders().stream()
                .filter(order -> order.status() == OrderStatus.QUEUED)
                .sorted(orderComparatorAt(tick))
                .toList();
    }

    public static boolean isHighPriority(OrderDto order, long currentTick) {
        return order.priority() == OrderPriority.URGENT
                || (currentTick - order.arrivalTick()) >= STARVATION_THRESHOLD_TICKS;
    }

    public static Comparator<OrderDto> orderComparatorAt(long currentTick) {
        return Comparator
                .comparing((OrderDto o) -> !isHighPriority(o, currentTick))
                .thenComparingLong(OrderDto::deadline)
                .thenComparingLong(OrderDto::arrivalTick)
                .thenComparing(OrderDto::orderId);
    }

    private void validateOrderRequest(OrderRequest request) {
        if (request == null) {
            throw ProtocolException.badRequest("INVALID_ORDER", "Payload ordine obbligatorio", List.of());
        }
        List<String> errors = new ArrayList<>();
        if (request.runId() != null && request.runId().isBlank()) {
            errors.add("runId non può essere vuoto");
        }
        if (request.orderId() == null || request.orderId().isBlank()) {
            errors.add("orderId è obbligatorio");
        }
        if (request.containerId() == null || request.containerId().isBlank()) {
            errors.add("containerId è obbligatorio");
        } else if (!depotsByContainer.containsKey(request.containerId())) {
            errors.add("Contenitore inesistente nello scenario: " + request.containerId());
        }
        if (request.priority() == null) {
            errors.add("priority è obbligatoria (URGENT o ORDINARY)");
        }
        if (request.deadline() == null || request.deadline() < 0) {
            errors.add("deadline è obbligatoria e deve essere >= 0");
        }
        if (request.arrivalTick() != null && request.arrivalTick() < 0) {
            errors.add("arrivalTick deve essere >= 0");
        }
        if (!errors.isEmpty()) {
            throw ProtocolException.badRequest("INVALID_ORDER", "Ordine malformato o invalido", errors);
        }
    }

    private static void verifyIdempotentPayload(OrderDto existing, OrderRequest incoming) {
        boolean sameContainer = Objects.equals(existing.containerId(), incoming.containerId());
        boolean samePriority = existing.priority() == incoming.priority();
        boolean sameDeadline = existing.deadline() == incoming.deadline();
        boolean sameArrival = incoming.arrivalTick() == null || existing.arrivalTick() == incoming.arrivalTick();

        if (!sameContainer || !samePriority || !sameDeadline || !sameArrival) {
            throw ProtocolException.conflict(
                    "ORDER_CONFLICT",
                    "orderId '" + existing.orderId() + "' già registrato nella run " + existing.runId()
                            + " con dati diversi (contenitore=" + existing.containerId()
                            + ", priorità=" + existing.priority()
                            + ", scadenza=" + existing.deadline()
                            + ", arrivalTick=" + existing.arrivalTick() + ")"
            );
        }
    }
}
