package dev.ishaanko.worldarchive.storage.zip;

import java.util.List;

public record ZipImportScan(List<ZipImportCandidate> candidates, List<ZipImportIssue> issues) {
}
