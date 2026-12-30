package it.se4as.warehouse.fleetmanager.mape;

import it.se4as.warehouse.communication.CommandReports.ReconciliationReportDto;
import it.se4as.warehouse.communication.CommandReports.ReconciliationStatus;
import it.se4as.warehouse.communication.CommandReports.SnapshotIngestionResponseDto;
import it.se4as.warehouse.communication.ProtocolExceptionHandler.ProtocolException;
import it.se4as.warehouse.communication.ProtocolValidator;
import it.se4as.warehouse.fleetmanager.knowledge.Knowledge;
import it.se4as.warehouse.fleetmanager.knowledge.TrackedCommand;
import it.se4as.warehouse.model.Protocol.SnapshotDto;

import java.util.ArrayList;
import java.util.List;

/** Valida la telemetria e verifica gli effetti dei comandi in attesa. */
public final class Monitor {
    private final ProtocolValidator validator;
    private final CommandVerifier verifier;

    public Monitor(ProtocolValidator validator, int pickingTicks) {
        this.validator = validator;
        this.verifier = new CommandVerifier(pickingTicks);
    }

    public void validate(SnapshotDto snapshot) {
        List<String> errors = validator.validateSnapshot(snapshot);
        if (!errors.isEmpty()) {
            throw ProtocolException.badRequest("MALFORMED_SNAPSHOT", "Snapshot malformato", errors);
        }
    }

    public SnapshotIngestionResponseDto observe(Knowledge state, SnapshotDto snapshot) {
        return update(state, snapshot, false);
    }

    public SnapshotIngestionResponseDto verify(Knowledge state, SnapshotDto snapshot) {
        return update(state, snapshot, true);
    }

    private SnapshotIngestionResponseDto update(Knowledge state, SnapshotDto snapshot, boolean afterCommands) {
        validate(snapshot);
        state.select(snapshot.runId());
        if (state.snapshot() != null) {
            validateMonotonicOrdering(state.snapshot(), snapshot, afterCommands);
        }
        state.observe(snapshot);

        List<ReconciliationReportDto> reports = new ArrayList<>();
        for (TrackedCommand tracked : state.commands()) {
            if (tracked.report().status() == ReconciliationStatus.PENDING && isReadyForReconciliation(tracked, snapshot)) {
                reports.add(verifier.reconcile(tracked, snapshot));
            }
        }
        boolean confirmed = reports.stream().allMatch(r -> r.status() == ReconciliationStatus.CONFIRMED);
        return new SnapshotIngestionResponseDto(true, snapshot.runId(), snapshot.tick(), snapshot.mapVersion(),
                snapshot.sequence(), confirmed, reports);
    }

    private static void validateMonotonicOrdering(SnapshotDto latest, SnapshotDto incoming, boolean allowSameTick) {
        if (incoming.sequence() < latest.sequence()
                || incoming.tick() < latest.tick()
                || incoming.mapVersion() < latest.mapVersion()) {
            throw ProtocolException.conflict(
                    "OUT_OF_ORDER_SNAPSHOT",
                    "Snapshot fuori ordine per runId=" + incoming.runId()
                            + ": ricevuto (sequence=" + incoming.sequence()
                            + ", tick=" + incoming.tick() + ", mapVersion=" + incoming.mapVersion()
                            + "), ultimo accettato (sequence=" + latest.sequence()
                            + ", tick=" + latest.tick() + ", mapVersion=" + latest.mapVersion() + ")"
            );
        }
        boolean sameSequence = incoming.sequence().equals(latest.sequence());
        boolean sameTick = incoming.tick().equals(latest.tick());
        if (allowSameTick && (!sameSequence || !sameTick)) {
            throw ProtocolException.conflict("UNEXPECTED_TICK", "Il riscontro non appartiene al tick in corso");
        }
        if (!allowSameTick && (sameSequence || sameTick)) {
            throw ProtocolException.conflict(
                    "DUPLICATE_SNAPSHOT",
                    "Snapshot duplicato per runId=" + incoming.runId()
                            + ": ricevuto (sequence=" + incoming.sequence() + ", tick=" + incoming.tick()
                            + "), ultimo accettato (sequence=" + latest.sequence() + ", tick=" + latest.tick() + ")"
            );
        }
    }

    private static boolean isReadyForReconciliation(TrackedCommand tracked, SnapshotDto snapshot) {
        Long declaredTick = tracked.declaredResult().tick();
        return declaredTick == null || snapshot.tick() >= declaredTick;
    }
}
