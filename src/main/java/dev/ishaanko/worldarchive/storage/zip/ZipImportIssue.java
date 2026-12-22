package dev.ishaanko.worldarchive.storage.zip;

import java.nio.file.Path;

public record ZipImportIssue(Path path, String message) {
}
