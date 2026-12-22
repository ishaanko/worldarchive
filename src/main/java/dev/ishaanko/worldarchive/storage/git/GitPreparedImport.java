package dev.ishaanko.worldarchive.storage.git;

import java.nio.file.Path;
import java.util.List;

/** A private fetched repository kept between preview and confirmation; closing deletes its temporary folder. */
public final class GitPreparedImport implements AutoCloseable {
    private final String remote;
    private final Path repository;
    private final List<GitImportCandidate> candidates;
    private final List<GitImportIssue> issues;

    GitPreparedImport(String remote, Path repository, List<GitImportCandidate> candidates, List<GitImportIssue> issues) {
        this.remote = remote;
        this.repository = repository;
        this.candidates = List.copyOf(candidates);
        this.issues = List.copyOf(issues);
    }

    public String remote() {
        return remote;
    }

    public List<GitImportCandidate> candidates() {
        return candidates;
    }

    public List<GitImportIssue> issues() {
        return issues;
    }

    Path repository() {
        return repository;
    }

    @Override
    public void close() {
        GitTemporaryFiles.deleteTree(repository.getParent());
    }
}
