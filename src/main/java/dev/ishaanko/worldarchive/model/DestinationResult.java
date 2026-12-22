package dev.ishaanko.worldarchive.model;

import java.util.Optional;

/**
 * The outcome of one destination. The constructor also decodes catalog records, so it does not redact: the factories
 * redact where a message is created.
 */
public record DestinationResult(
        DestinationType destination,
        DestinationStatus status,
        Optional<String> artifactId,
        Optional<String> message,
        VerificationStatus verificationStatus,
        SyncStatus syncStatus,
        ArtifactOwnership ownership,
        Optional<ImportSourceId> importSourceId) {
    private static final int MAXIMUM_ARTIFACT_ID_LENGTH = 2_048;
    // Fits the 2,048 UTF-16 units that released versions accept, even with emoji.
    private static final int MAXIMUM_MESSAGE_CODE_POINTS = 1_024;

    public DestinationResult {
        artifactId.ifPresent(value -> SafeText.require(value, "artifactId", MAXIMUM_ARTIFACT_ID_LENGTH));
        message = message.map(value -> SafeText.clean(value, MAXIMUM_MESSAGE_CODE_POINTS))
                .filter(value -> !value.isEmpty());
        if (ownership != ArtifactOwnership.MANAGED && importSourceId.isEmpty()) {
            throw new IllegalArgumentException("An imported artifact must identify its import source");
        }
        if (ownership == ArtifactOwnership.MANAGED && importSourceId.isPresent()) {
            throw new IllegalArgumentException("A managed artifact must not identify an import source");
        }
        boolean durable = isDurable(status);
        if (durable && artifactId.isEmpty()) {
            throw new IllegalArgumentException("A durable destination result must identify its artifact");
        }
        if (!durable && artifactId.isPresent()) {
            throw new IllegalArgumentException("A failed or skipped destination must not identify an artifact");
        }
        if ((status == DestinationStatus.FAILED || status == DestinationStatus.PENDING_SYNC) && message.isEmpty()) {
            throw new IllegalArgumentException("A failed or pending destination must include a safe message");
        }
    }

    public static DestinationResult success(DestinationType destination, String artifactId) {
        return managed(destination, DestinationStatus.SUCCESS, Optional.ofNullable(artifactId), Optional.empty(),
                SyncStatus.NOT_CONFIGURED);
    }

    public static DestinationResult failed(DestinationType destination, String message) {
        String safe = SafeText.of(message, "The destination did not finish", MAXIMUM_MESSAGE_CODE_POINTS);
        return managed(destination, DestinationStatus.FAILED, Optional.empty(), Optional.of(safe), SyncStatus.FAILED);
    }

    public static DestinationResult pendingSync(DestinationType destination, String artifactId, String message) {
        String safe = SafeText.of(message, "The remote copy is not up to date yet", MAXIMUM_MESSAGE_CODE_POINTS);
        return managed(destination, DestinationStatus.PENDING_SYNC, Optional.of(artifactId), Optional.of(safe),
                SyncStatus.PENDING);
    }

    public static DestinationResult skipped(DestinationType destination, String message) {
        return managed(destination, DestinationStatus.SKIPPED, Optional.empty(), Optional.ofNullable(message),
                SyncStatus.NOT_CONFIGURED);
    }

    public static DestinationResult externalSuccess(
            DestinationType destination,
            String artifactId,
            ImportSourceId sourceId,
            VerificationStatus verification,
            SyncStatus sync) {
        return imported(destination, artifactId, sourceId, verification, sync, ArtifactOwnership.EXTERNAL);
    }

    public static DestinationResult importedSuccess(
            DestinationType destination,
            String artifactId,
            ImportSourceId sourceId,
            VerificationStatus verification,
            SyncStatus sync) {
        return imported(destination, artifactId, sourceId, verification, sync, ArtifactOwnership.IMPORTED_MANAGED);
    }

    public boolean isDurable() {
        return isDurable(status);
    }

    public DestinationResult withVerification(VerificationStatus verification) {
        return new DestinationResult(
                destination, status, artifactId, message, verification, syncStatus, ownership, importSourceId);
    }

    public DestinationResult withSync(SyncStatus sync) {
        return withState(status, message, sync);
    }

    public DestinationResult withState(DestinationStatus newStatus, Optional<String> newMessage, SyncStatus sync) {
        return new DestinationResult(
                destination, newStatus, artifactId, newMessage, verificationStatus, sync, ownership, importSourceId);
    }

    private static DestinationResult managed(
            DestinationType destination,
            DestinationStatus status,
            Optional<String> artifactId,
            Optional<String> message,
            SyncStatus sync) {
        return new DestinationResult(destination, status, artifactId, message, VerificationStatus.NOT_VERIFIED, sync,
                ArtifactOwnership.MANAGED, Optional.empty());
    }

    private static DestinationResult imported(
            DestinationType destination,
            String artifactId,
            ImportSourceId sourceId,
            VerificationStatus verification,
            SyncStatus sync,
            ArtifactOwnership ownership) {
        return new DestinationResult(destination, DestinationStatus.SUCCESS, Optional.ofNullable(artifactId),
                Optional.empty(), verification, sync, ownership, Optional.of(sourceId));
    }

    private static boolean isDurable(DestinationStatus status) {
        return status == DestinationStatus.SUCCESS || status == DestinationStatus.PENDING_SYNC;
    }
}
