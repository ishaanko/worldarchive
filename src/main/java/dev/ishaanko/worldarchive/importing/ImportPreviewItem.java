package dev.ishaanko.worldarchive.importing;

import dev.ishaanko.worldarchive.model.BackupManifest;

public record ImportPreviewItem(BackupManifest manifest, ImportDisposition disposition) {
}
