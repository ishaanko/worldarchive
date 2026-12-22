package dev.ishaanko.worldarchive.importing;

import dev.ishaanko.worldarchive.model.BackupId;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

public interface BackupImportService {
    CompletionStage<ImportPreview> previewZip(Path folder);

    CompletionStage<ImportPreview> previewGit(String remote);

    CompletionStage<ImportPreview> previewLocal();

    CompletionStage<ImportSummary> execute(UUID token, Set<BackupId> selected);

    CompletionStage<Void> discard(UUID token);
}
