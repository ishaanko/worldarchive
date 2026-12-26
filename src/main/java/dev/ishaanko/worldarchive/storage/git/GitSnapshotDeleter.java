package dev.ishaanko.worldarchive.storage.git;

import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.SafeText;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// The remote goes first; local refs go last, only for backups that are gone from the remote.
final class GitSnapshotDeleter {
    // Keeps a push well below the Windows command line limit of 32,767 characters.
    private static final int BACKUPS_PER_PUSH = 100;
    private static final String MAIN = "refs/heads/main";
    // Persisted: GitSnapshotManifest.commitMessage writes these lines.
    private static final Pattern SNAPSHOT_MESSAGE =
            Pattern.compile("WorldArchive snapshot\n\nworld-id: [^\n]+\nbackup-id: ([0-9a-f-]{36})\n");
    // The delete summary shows 160 characters.
    private static final String BUILT_ON = "Nothing was deleted: on the remote's main branch, commits that WorldArchive"
            + " did not write are built on this backup. To delete it, save what you need from those commits, delete the"
            + " main branch on the remote (some hosts first ask you to make another branch the default), and try again."
            + " Or remove the world's remote in its settings to delete only this computer's copy.";
    private static final Map<String, String> PLACEHOLDER_IDENTITY = Map.of(
            "GIT_AUTHOR_NAME", "WorldArchive",
            "GIT_AUTHOR_EMAIL", "worldarchive@localhost",
            "GIT_AUTHOR_DATE", "1970-01-01T00:00:00Z",
            "GIT_COMMITTER_NAME", "WorldArchive",
            "GIT_COMMITTER_EMAIL", "worldarchive@localhost",
            "GIT_COMMITTER_DATE", "1970-01-01T00:00:00Z");
    private final GitRepository repository;
    private final Optional<GitRemote> remote;
    private final List<String> privateRefs = new ArrayList<>();

    GitSnapshotDeleter(GitRepository repository, Optional<GitRemote> remote) {
        this.repository = repository;
        this.remote = remote;
    }

    Map<BackupId, GitDeletion> delete(Map<BackupId, GitSnapshot> local, Set<BackupId> requested)
            throws IOException, InterruptedException, GitStorageException {
        Map<BackupId, GitDeletion> results = new LinkedHashMap<>();
        if (remote.isEmpty()) {
            requested.stream().filter(id -> !local.containsKey(id))
                    .forEach(id -> results.put(id, GitDeletion.remoteNotConfigured()));
            deleteLocal(requested.stream().filter(local::containsKey).map(local::get).toList(), results);
            return results;
        }
        GitRemote.Branches branches;
        try {
            branches = remote.get().branches();
        } catch (IOException | GitStorageException exception) {
            GitDeletion unreachable = GitDeletion.failed("The Git remote could not be reached, so nothing was"
                    + " deleted. Connect to the network and try again, or remove the world's remote in its settings"
                    + " to delete only this computer's copy. " + SafeText.from(exception, "", 512));
            requested.forEach(id -> results.put(id, unreachable));
            return results;
        }
        Main main = shownByMain(branches, requested);
        Set<BackupId> onMain = main.movable();
        List<BackupId> onRemote = new ArrayList<>();
        List<GitSnapshot> localOnly = new ArrayList<>();
        for (BackupId backupId : requested) {
            Optional<GitSnapshot> snapshot = Optional.ofNullable(local.get(backupId));
            List<GitRemote.Branch> copies = branches.of(backupId);
            boolean exposed =
                    !copies.isEmpty() || onMain.contains(backupId) || main.builtOn().contains(backupId);
            if (snapshot.isEmpty() && !exposed) {
                results.put(backupId, GitDeletion.notFound());
            } else if (main.builtOn().contains(backupId)) {
                results.put(backupId, GitDeletion.failed(BUILT_ON));
            } else if (!sameBackup(snapshot, copies)) {
                results.put(backupId, GitDeletion.failed("The remote copy of this backup differs from this"
                        + " computer's copy, so neither was deleted"));
            } else if (!exposed) {
                localOnly.add(snapshot.orElseThrow());
            } else {
                onRemote.add(backupId);
            }
        }
        List<BackupId> removed = deleteRemote(branches, onMain, onRemote, local, results);
        removed.stream().filter(id -> !local.containsKey(id)).forEach(id -> results.put(id, GitDeletion.deleted()));
        deleteLocal(Stream.concat(localOnly.stream(), removed.stream().filter(local::containsKey).map(local::get))
                .toList(), results);
        return results;
    }

    private boolean sameBackup(Optional<GitSnapshot> snapshot, List<GitRemote.Branch> copies)
            throws InterruptedException {
        if (snapshot.isEmpty()) {
            return copies.stream().map(GitRemote.Branch::commitId).distinct().count() <= 1;
        }
        String commit = snapshot.get().commitId();
        try {
            for (GitRemote.Branch copy : copies) {
                if (!copy.commitId().equals(commit) && !remote.orElseThrow().holdsSameBackup(copy, commit)) {
                    return false;
                }
            }
            return true;
        } catch (IOException | GitStorageException exception) {
            return false;
        }
    }

    private List<BackupId> deleteRemote(GitRemote.Branches branches, Set<BackupId> onMain, List<BackupId> onRemote,
            Map<BackupId, GitSnapshot> local, Map<BackupId, GitDeletion> results)
            throws IOException, InterruptedException, GitStorageException {
        Comparator<BackupId> shownFirst = Comparator.comparing(id -> !onMain.contains(id));
        List<BackupId> ordered = onRemote.stream().sorted(shownFirst).toList();
        Optional<GitRemote.Change> moveMain = ordered.isEmpty() || !onMain.contains(ordered.getFirst())
                ? Optional.empty()
                : Optional.of(GitRemote.Change.moveMain(
                        branches.main().orElseThrow(), newMain(branches, onRemote, local)));
        List<BackupId> removed = new ArrayList<>();
        for (int start = 0; start < ordered.size(); start += BACKUPS_PER_PUSH) {
            List<BackupId> batch = ordered.subList(start, Math.min(ordered.size(), start + BACKUPS_PER_PUSH));
            List<GitRemote.Change> changes = new ArrayList<>();
            if (start == 0) {
                moveMain.ifPresent(changes::add);
            }
            batch.forEach(id -> branches.of(id).forEach(branch -> changes.add(GitRemote.Change.delete(branch))));
            try {
                remote.orElseThrow().change(changes);
                removed.addAll(batch);
            } catch (IOException | GitStorageException exception) {
                if (goneFromRemote(batch, start == 0 && moveMain.isPresent() ? branches.main() : Optional.empty())) {
                    removed.addAll(batch);
                } else {
                    GitDeletion refused = GitDeletion.failed("The Git remote did not accept the delete, so nothing was"
                            + " deleted there or here. Check the remote's branch protection and try again. "
                            + SafeText.from(exception, "", 512));
                    batch.forEach(id -> results.put(id, refused));
                }
            } catch (InterruptedException exception) {
                ordered.subList(start, ordered.size()).forEach(id -> results.put(id,
                        GitDeletion.failed("The delete was cancelled; delete the backup again to finish")));
                Thread.currentThread().interrupt();
                break;
            }
        }
        return removed;
    }

    /** The requested backups that main shows. Moving main hides the {@code movable} ones; others wrote on the rest. */
    private record Main(Set<BackupId> movable, Set<BackupId> builtOn) {
    }

    // A backup's branch gets a new commit when its converted form is synced; a protected main stays on the old one.
    private Main shownByMain(GitRemote.Branches branches, Set<BackupId> requested)
            throws IOException, InterruptedException, GitStorageException {
        if (branches.main().isEmpty()) {
            return new Main(Set.of(), Set.of());
        }
        String main = branches.main().get();
        Set<BackupId> sameCommit = branches.snapshots().stream()
                .filter(branch -> branch.commitId().equals(main))
                .map(GitRemote.Branch::backupId)
                .collect(Collectors.toSet());
        return sameCommit.isEmpty() ? namedByMain(requested) : new Main(sameCommit, Set.of());
    }

    private Main namedByMain(Set<BackupId> requested) throws IOException, InterruptedException, GitStorageException {
        String privateRef = GitRemote.temporaryRef();
        try {
            repository.connectRemote();
            repository.network("fetch", "--no-tags", "--no-write-fetch-head", "--progress",
                    repository.settings().remoteName(), "+" + MAIN + ":" + privateRef);
            if (remote.orElseThrow().wroteMain(repository.git("rev-parse", privateRef).strip())) {
                return new Main(named(requested, repository.git("cat-file", "commit", privateRef)), Set.of());
            }
            return new Main(Set.of(), named(requested, repository.git(
                    "rev-list", "--format=%B", "--fixed-strings", "--grep=WorldArchive snapshot", privateRef)));
        } catch (IOException | GitStorageException exception) {
            throw new GitStorageException("The Git remote's main branch could not be read, so it may still show the"
                    + " backup and nothing was deleted. Try again. " + SafeText.from(exception, "", 512), exception);
        } finally {
            repository.deleteRef(privateRef);
        }
    }

    private static Set<BackupId> named(Set<BackupId> requested, String messages) {
        Set<String> names = SNAPSHOT_MESSAGE.matcher(messages).results()
                .map(message -> message.group(1))
                .collect(Collectors.toSet());
        return requested.stream().filter(id -> names.contains(id.toString())).collect(Collectors.toSet());
    }

    private String newMain(GitRemote.Branches branches, List<BackupId> deleted, Map<BackupId, GitSnapshot> local)
            throws IOException, InterruptedException, GitStorageException {
        List<GitRemote.Branch> kept = branches.snapshots().stream()
                .filter(branch -> !deleted.contains(branch.backupId()))
                .sorted(Comparator.comparing(GitRemote::isDated).thenComparing(GitRemote.Branch::refName).reversed())
                .toList();
        if (kept.isEmpty()) {
            String tree = GitRepository.objectId(repository.git("mktree"));
            return GitRepository.objectId(repository.git(PLACEHOLDER_IDENTITY,
                    GitCommand.Input.utf8("WorldArchive: all backups were deleted\n"), "commit-tree", tree));
        }
        for (GitRemote.Branch branch : kept) {
            if (local.values().stream().anyMatch(snapshot -> snapshot.commitId().equals(branch.commitId()))) {
                return branch.commitId();
            }
        }
        String privateRef = GitRemote.temporaryRef();
        privateRefs.add(privateRef);
        return remote.orElseThrow().fetch(kept.getFirst(), privateRef);
    }

    private boolean goneFromRemote(List<BackupId> batch, Optional<String> oldMain) {
        try {
            GitRemote.Branches after = GitRepository.uninterruptibly(() -> remote.orElseThrow().branches());
            return batch.stream().allMatch(id -> after.of(id).isEmpty())
                    && (oldMain.isEmpty() || !after.main().equals(oldMain));
        } catch (IOException | GitStorageException exception) {
            return false;
        }
    }

    private void deleteLocal(List<GitSnapshot> snapshots, Map<BackupId, GitDeletion> results)
            throws IOException, GitStorageException {
        List<String> instructions = new ArrayList<>();
        snapshots.forEach(snapshot -> instructions.add("delete " + snapshot.refName() + " " + snapshot.commitId()));
        privateRefs.forEach(ref -> instructions.add("delete " + ref));
        try {
            GitRepository.uninterruptibly(() -> {
                repository.updateRefs(instructions);
                return null;
            });
            snapshots.forEach(snapshot -> results.put(snapshot.backupId(), GitDeletion.deleted()));
        } catch (IOException | GitStorageException failure) {
            for (GitSnapshot snapshot : snapshots) {
                boolean gone = GitRepository.uninterruptibly(() -> repository.resolve(snapshot.refName())).isEmpty();
                results.put(snapshot.backupId(), gone
                        ? GitDeletion.deleted()
                        : GitDeletion.failed("This computer's Git copy could not be deleted: "
                                + SafeText.from(failure, "Git failed", 512) + ". Try again."));
            }
        }
    }
}
