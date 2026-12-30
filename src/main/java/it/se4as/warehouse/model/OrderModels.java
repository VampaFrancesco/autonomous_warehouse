package it.se4as.warehouse.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import it.se4as.warehouse.model.Protocol.CommandDto;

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
        SUSPENDED,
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
            List<MissionEvent> events,
            List<Cell> returnPath
    ) {
        public MissionDto {
            pickupPath = pickupPath == null ? List.of() : List.copyOf(pickupPath);
            deliveryPath = deliveryPath == null ? List.of() : List.copyOf(deliveryPath);
            events = events == null ? List.of() : List.copyOf(events);
            // Il rientro conserva il deposito come destinazione anche dopo una deviazione in consegna.
            returnPath = returnPath == null ? deliveryPath.reversed() : List.copyOf(returnPath);
        }

        public MissionDto(String missionId, String runId, String orderId, String containerId, String robotId,
                          String stationId, String depotId, MissionStatus status, long planVersion, long assignedTick,
                          int estimatedDeliverySteps, int estimatedTotalEnergy, List<Cell> pickupPath,
                          List<Cell> deliveryPath, CommandDto initialCommand, List<MissionEvent> events) {
            this(missionId, runId, orderId, containerId, robotId, stationId, depotId, status, planVersion,
                    assignedTick, estimatedDeliverySteps, estimatedTotalEnergy, pickupPath, deliveryPath,
                    initialCommand, events, null);
        }

        public MissionDto withProgress(MissionStatus nextStatus, List<MissionEvent> nextEvents) {
            return new MissionDto(
                    missionId, runId, orderId, containerId, robotId, stationId, depotId,
                    nextStatus, planVersion, assignedTick, estimatedDeliverySteps, estimatedTotalEnergy,
                    pickupPath, deliveryPath, initialCommand, nextEvents, returnPath
            );
        }

        public MissionDto withPathForCurrentPhase(List<Cell> path) {
            return new MissionDto(
                    missionId, runId, orderId, containerId, robotId, stationId, depotId, status,
                    planVersion, assignedTick, estimatedDeliverySteps, estimatedTotalEnergy,
                    status == MissionStatus.ASSIGNED || status == MissionStatus.TO_DEPOT ? path : pickupPath,
                    status == MissionStatus.TO_STATION ? path : deliveryPath, initialCommand, events,
                    status == MissionStatus.RETURNING ? path : returnPath
            );
        }

        public MissionDto withStation(String nextStationId, long nextPlanVersion,
                                      int nextDeliverySteps, int nextTotalEnergy,
                                      List<Cell> nextPickupPath, List<Cell> nextDeliveryPath,
                                      List<Cell> nextReturnPath) {
            return new MissionDto(
                    missionId, runId, orderId, containerId, robotId, nextStationId, depotId, status,
                    nextPlanVersion, assignedTick, nextDeliverySteps, nextTotalEnergy,
                    nextPickupPath, nextDeliveryPath, initialCommand, events, nextReturnPath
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
