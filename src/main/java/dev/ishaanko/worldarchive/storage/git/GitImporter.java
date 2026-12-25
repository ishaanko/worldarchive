package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.config.RemoteUrlPolicy;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.SafeText;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class GitImporter {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    static final int MAXIMUM_COMMITS = 10_000;
    private static final String IMPORT_REFS = "refs/worldarchive/import/";
    private static final String CANDIDATE_REFS = "refs/worldarchive/candidates/";
    // Commits or refs per command, well below the Windows command line limit.
    private static final int PER_COMMAND = 200;
    private final GitBackendSettings settings;
    private final GitCommandRunner runner;

    GitImporter(GitBackendSettings settings, GitCommandRunner runner) {
        this.settings = settings;
        this.runner = runner;
    }

    GitPreparedImport prepare(String requestedSource) throws IOException, InterruptedException, GitStorageException {
        String source = RemoteUrlPolicy.validatePlain(requestedSource);
        Path workspace = Files.createTempDirectory("worldarchive-git-import-").toAbsolutePath().normalize();
        boolean kept = false;
        try {
            GitRepository preview = new GitRepository(
                    settings.withRepository(workspace.resolve("repository.git"), Optional.of(source)), runner);
            preview.prepare();
            preview.connectRemote();
            preview.network("fetch", "--no-tags", "--no-write-fetch-head", "--progress", settings.remoteName(),
                    "+refs/heads/backups/*:" + IMPORT_REFS + "backups/*",
                    "+refs/heads/worldarchive/*:" + IMPORT_REFS + "worldarchive/*");
            GitPreparedImport prepared = inspect(source, preview);
            kept = true;
            return prepared;
        } finally {
            if (!kept) {
                GitTemporaryFiles.deleteTree(workspace);
            }
        }
    }

    private static GitPreparedImport inspect(String source, GitRepository preview)
            throws IOException, InterruptedException, GitStorageException {
        List<String> commits = preview.git("rev-list", "--topo-order", "--max-count=" + (MAXIMUM_COMMITS + 1),
                        "--glob=" + IMPORT_REFS.substring(0, IMPORT_REFS.length() - 1))
                .lines().filter(line -> !line.isBlank()).toList();
        if (commits.size() > MAXIMUM_COMMITS) {
            throw new GitStorageException("This repository holds more than " + MAXIMUM_COMMITS
                    + " commits, which is more than an import can inspect");
        }
        Map<String, BackupManifest> manifests = new GitSnapshotReader(preview, new GitLfsObjects(preview))
                .manifestsByCommit(commits);
        Map<BackupId, GitImportCandidate> candidates = new LinkedHashMap<>();
        Set<BackupId> conflicting = new HashSet<>();
        List<GitImportIssue> issues = new ArrayList<>();
        manifests.forEach((commit, manifest) -> {
            BackupId backupId = manifest.backupId();
            if (conflicting.contains(backupId)) {
                return;
            }
            if (candidates.putIfAbsent(backupId, new GitImportCandidate(manifest, CANDIDATE_REFS + backupId, commit)) != null) {
                candidates.remove(backupId);
                conflicting.add(backupId);
                issues.add(new GitImportIssue(backupId.toString(), "Conflicting commits use the same backup identity"));
            }
        });
        if (candidates.isEmpty()) {
            issues.add(new GitImportIssue("remote", "No valid WorldArchive snapshot commits were found"));
        }
        preview.updateRefs(candidates.values().stream()
                .map(candidate -> "update " + candidate.sourceRef() + " " + candidate.commitId())
                .toList());
        return new GitPreparedImport(source, preview.directory(), List.copyOf(candidates.values()), issues);
    }

    Map<BackupId, GitImportInstallStatus> install(
            GitWorldRepository world,
            Path previewRepository,
            List<GitImportCandidate> candidates,
            String source) throws IOException, InterruptedException, GitStorageException {
        return world.locked(() -> {
            GitRepository repository = world.repository();
            repository.prepare();
            Map<BackupId, GitImportInstallStatus> statuses = new LinkedHashMap<>();
            Map<BackupId, String> existing = new LinkedHashMap<>();
            world.snapshots().forEach(snapshot -> existing.put(snapshot.backupId(), snapshot.commitId()));
            List<GitImportCandidate> incoming = new ArrayList<>();
            for (GitImportCandidate candidate : candidates) {
                String present = existing.get(candidate.manifest().backupId());
                if (present == null) {
                    incoming.add(candidate);
                } else {
                    statuses.put(candidate.manifest().backupId(), present.equals(candidate.commitId())
                            ? GitImportInstallStatus.UNCHANGED
                            : GitImportInstallStatus.CONFLICT);
                }
            }
            List<String> privateRefs = new ArrayList<>();
            try {
                fetch(repository, previewRepository, incoming, privateRefs);
                world.lfs().downloading(() -> {
                    fetchLfsObjects(world, incoming, source);
                    return null;
                });
                List<String> instructions = checked(world, incoming, statuses);
                privateRefs.forEach(ref -> instructions.add("delete " + ref));
                repository.updateRefs(instructions);
                privateRefs.clear();
            } finally {
                deleteQuietly(repository, privateRefs);
            }
            return statuses;
        });
    }

    private static void fetch(GitRepository repository, Path previewRepository, List<GitImportCandidate> incoming,
            List<String> privateRefs) throws IOException, InterruptedException, GitStorageException {
        for (List<GitImportCandidate> batch : batches(incoming)) {
            List<String> arguments = new ArrayList<>(List.of(
                    "fetch", "--no-tags", "--no-write-fetch-head", previewRepository.toString()));
            for (GitImportCandidate candidate : batch) {
                String privateRef = IMPORT_REFS + candidate.manifest().backupId();
                arguments.add("+" + candidate.sourceRef() + ":" + privateRef);
                privateRefs.add(privateRef);
            }
            repository.git(arguments.toArray(String[]::new));
        }
    }

    private static void fetchLfsObjects(GitWorldRepository world, List<GitImportCandidate> incoming, String source)
            throws InterruptedException {
        GitRepository repository = world.repository();
        for (List<GitImportCandidate> batch : batches(incoming)) {
            List<String> commits = batch.stream().map(GitImportCandidate::commitId).toList();
            try {
                List<List<String>> blobs = newSmallBlobs(repository, commits);
                repository.networkResult(lfsFetch(source, trees(repository, blobs)));
                if (!allArrived(world, blobs)) {
                    // Each backup asks again for all it needs, so a short loss of the connection costs few of them.
                    repository.network(lfsFetch(source, commits));
                }
            } catch (GitStorageException | IOException exception) {
                LOGGER.warn("Some Git LFS objects of an import could not be downloaded: {}",
                        SafeText.from(exception, "", 512));
            }
        }
    }

    /** Without the player's own path filters, which do not know the names in these trees and would skip all of them. */
    private static String[] lfsFetch(String source, List<String> revisions) {
        List<String> arguments = new ArrayList<>(List.of("-c", "remote.worldarchive-import.url=" + source,
                "lfs", "fetch", "--include=", "--exclude=", "worldarchive-import"));
        arguments.addAll(revisions);
        return arguments.toArray(String[]::new);
    }

    /** For each commit, the blobs small enough for a pointer that no commit before it has. */
    private static List<List<String>> newSmallBlobs(GitRepository repository, List<String> commits)
            throws IOException, InterruptedException, GitStorageException {
        ByteArrayOutputStream objects = new ByteArrayOutputStream();
        repository.stream(GitCommand.Input.utf8(String.join("\n", commits) + "\n"), output -> output.transferTo(objects),
                "rev-list", "--no-walk=unsorted", "--in-commit-order", "--objects", "--no-object-names", "--stdin");
        List<List<String>> blobs = new ArrayList<>();
        repository.stream(GitCommand.Input.of(objects.toByteArray()), output -> {
            BufferedReader lines = new BufferedReader(new InputStreamReader(output, StandardCharsets.UTF_8));
            for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                String[] fields = line.split(" ");
                if (fields[1].equals("commit")) {
                    blobs.add(new ArrayList<>());
                } else if (fields[1].equals("blob") && Long.parseLong(fields[2]) < GitLfsPointer.MAXIMUM_BYTES) {
                    blobs.getLast().add(fields[0]);
                }
            }
        }, "cat-file", "--batch-check");
        return blobs;
    }

    /**
     * Git LFS reads every pointer of each commit it is given, also those that the commits share. These trees name each
     * once, and still complete one backup after the other. No ref holds them, so the next compaction removes them.
     */
    private static List<String> trees(GitRepository repository, List<List<String>> blobs)
            throws IOException, InterruptedException, GitStorageException {
        String trees = blobs.stream()
                .map(tree -> tree.stream().map(blob -> "100644 blob " + blob + "\t" + blob + "\n").collect(Collectors.joining()))
                .collect(Collectors.joining("\n"));
        return repository.git(GitCommand.Input.utf8(trees), "mktree", "--batch").lines().toList();
    }

    private static boolean allArrived(GitWorldRepository world, List<List<String>> blobs)
            throws IOException, InterruptedException, GitStorageException {
        for (GitLfsPointer pointer : world.reader().pointers(blobs.stream().flatMap(List::stream).toList())) {
            if (!world.lfs().hasSize(pointer)) {
                return false;
            }
        }
        return true;
    }

    private static List<String> checked(
            GitWorldRepository world,
            List<GitImportCandidate> incoming,
            Map<BackupId, GitImportInstallStatus> statuses) throws InterruptedException {
        List<String> instructions = new ArrayList<>();
        // Consecutive backups share almost all of their bytes, so each is checked only for what the last one lacks.
        Optional<GitSnapshotReader.Contents> proven = Optional.empty();
        for (GitImportCandidate candidate : incoming) {
            BackupManifest manifest = candidate.manifest();
            GitSnapshot snapshot = new GitSnapshot(world.worldId(), manifest.backupId(),
                    GitSnapshot.refName(world.worldId(), manifest.backupId()), candidate.commitId(),
                    manifest.createdAt().truncatedTo(ChronoUnit.SECONDS));
            try {
                GitSnapshotReader.Contents contents = proven.isPresent()
                        ? world.reader().verifyAfter(proven.get(), snapshot)
                        : world.reader().verify(snapshot, GitSnapshotReader.LfsCheck.CONTENT);
                if (!contents.manifest().manifest().equals(manifest)) {
                    throw new GitStorageException("The imported snapshot changed after the preview");
                }
                instructions.add("create " + snapshot.refName() + " " + snapshot.commitId());
                statuses.put(manifest.backupId(), GitImportInstallStatus.ADDED);
                proven = Optional.of(contents);
            } catch (IOException | GitStorageException exception) {
                proven = Optional.empty();
                LOGGER.warn("Imported backup {} failed its check: {}", manifest.backupId(),
                        SafeText.from(exception, "", 512));
                statuses.put(manifest.backupId(), GitImportInstallStatus.FAILED);
            }
        }
        return instructions;
    }

    private static void deleteQuietly(GitRepository repository, List<String> privateRefs) {
        for (String privateRef : privateRefs) {
            try {
                repository.deleteRef(privateRef);
            } catch (IOException | GitStorageException exception) {
                LOGGER.warn("A private import ref stays until the next cleanup: {}", privateRef);
            }
        }
    }

    private static <T> List<List<T>> batches(List<T> items) {
        List<List<T>> batches = new ArrayList<>();
        for (int start = 0; start < items.size(); start += PER_COMMAND) {
            batches.add(items.subList(start, Math.min(items.size(), start + PER_COMMAND)));
        }
        return batches;
    }
}
