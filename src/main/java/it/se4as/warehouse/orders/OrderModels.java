package it.se4as.warehouse.orders;

import com.fasterxml.jackson.annotation.JsonInclude;
import it.se4as.warehouse.components.Cell;
import it.se4as.warehouse.components.Edge;
import it.se4as.warehouse.protocol.Protocol.CommandDto;
import it.se4as.warehouse.routing.GridRouter.MapConstraints;

import java.util.List;
import java.util.Set;

public final class OrderModels {

    private OrderModels() {
    }

    public enum OrderPriority {
        URGENT,
        ORDINARY
    }

    public enum OrderStatus {
        QUEUED,
        ASSIGNED,
        COMPLETED,
        CANCELLED
    }

    public enum MissionStatus {
        ASSIGNED,
        TO_DEPOT,
        TO_STATION,
        PICKING,
        RETURNING,
        COMPLETED,
        CANCELLED;

        public boolean isActive() {
            return this != COMPLETED && this != CANCELLED;
        }
    }

    public enum MissionEventType {
        DELIVERY_CONFIRMED,
        CONTAINER_RETURNED
    }

    public record MissionEvent(MissionEventType type, long tick, Cell cell) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OrderRequest(
            String runId,
            String orderId,
            String containerId,
            OrderPriority priority,
            Long deadline,
            Long arrivalTick
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OrderDto(
            String runId,
            String orderId,
            String containerId,
            OrderPriority priority,
            long deadline,
            long arrivalTick,
            OrderStatus status,
            String missionId
    ) {
        public OrderDto withStatus(OrderStatus nextStatus, String assignedMissionId) {
            return new OrderDto(runId, orderId, containerId, priority, deadline, arrivalTick, nextStatus, assignedMissionId);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MissionDto(
            String missionId,
            String runId,
            String orderId,
            String containerId,
            String robotId,
            String stationId,
            String depotId,
            MissionStatus status,
            long planVersion,
            long assignedTick,
            int estimatedDeliverySteps,
            int estimatedTotalEnergy,
            List<Cell> pickupPath,
            List<Cell> deliveryPath,
            CommandDto initialCommand,
            List<MissionEvent> events
    ) {
        public MissionDto {
            pickupPath = pickupPath == null ? List.of() : List.copyOf(pickupPath);
            deliveryPath = deliveryPath == null ? List.of() : List.copyOf(deliveryPath);
            events = events == null ? List.of() : List.copyOf(events);
        }

        public MissionDto withProgress(MissionStatus nextStatus, List<MissionEvent> nextEvents) {
            return new MissionDto(
                    missionId, runId, orderId, containerId, robotId, stationId, depotId,
                    nextStatus, planVersion, assignedTick, estimatedDeliverySteps, estimatedTotalEnergy,
                    pickupPath, deliveryPath, initialCommand, nextEvents
            );
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OrderSubmissionResponse(
            OrderDto order,
            MissionDto mission,
            boolean replayed
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlanRequest(
            String runId,
            Set<Cell> blockedCells,
            Set<Edge> blockedEdges,
            Set<String> unavailableStations,
            boolean dispatchCommands
    ) {
        public MapConstraints toConstraints() {
            return new MapConstraints(blockedCells, blockedEdges, unavailableStations);
        }
    }

    public record PlanResponse(
            String runId,
            long tick,
            long planVersion,
            List<MissionDto> newlyAssigned,
            List<OrderDto> remainingQueue
    ) {
        public PlanResponse {
            newlyAssigned = newlyAssigned == null ? List.of() : List.copyOf(newlyAssigned);
            remainingQueue = remainingQueue == null ? List.of() : List.copyOf(remainingQueue);
        }
    }
}
