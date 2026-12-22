package dev.ishaanko.worldarchive.ui.model;

import dev.ishaanko.worldarchive.model.DestinationType;
import java.util.List;
import java.util.Optional;

/** The buttons of the backup browser. */
public enum BackupAction {
    CREATE("screen.worldarchive.browser.action.create"),
    RESTORE("screen.worldarchive.browser.action.restore"),
    DELETE("screen.worldarchive.browser.action.delete"),
    SYNC("screen.worldarchive.browser.action.sync"),
    VERIFY("screen.worldarchive.browser.action.verify"),
    OPEN_FOLDER("screen.worldarchive.browser.action.open_folder"),
    STORAGE("screen.worldarchive.browser.action.storage"),
    SETTINGS("screen.worldarchive.browser.action.settings");

    private final String key;

    BackupAction(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }

    /** The lang key that says why the action cannot run on the selected backups; empty when it can. */
    public Optional<String> disabledReason(BackupBrowserCapabilities capabilities, List<BackupRow> selection) {
        if (capabilities.operationInProgress()) {
            return Optional.of("screen.worldarchive.browser.disabled.busy");
        }
        return Optional.ofNullable(switch (this) {
            case CREATE -> !capabilities.sourceAvailable()
                    ? "screen.worldarchive.browser.disabled.world_missing"
                    : capabilities.createBlock().map(BackupBrowserCapabilities.CreateBlock::key).orElse(null);
            case RESTORE, VERIFY -> {
                if (selection.size() != 1) {
                    yield selection.isEmpty()
                            ? "screen.worldarchive.browser.disabled.no_selection"
                            : "screen.worldarchive.browser.disabled.select_one";
                }
                yield selection.getFirst().hasDurableCopy() ? null : "screen.worldarchive.browser.disabled.no_copy";
            }
            case DELETE -> {
                if (selection.isEmpty()) {
                    yield "screen.worldarchive.browser.disabled.no_selection";
                }
                yield selection.stream().allMatch(BackupRow::hasDurableCopy)
                        ? null
                        : "screen.worldarchive.browser.disabled.no_copy";
            }
            case SYNC -> {
                if (selection.isEmpty()) {
                    yield "screen.worldarchive.browser.disabled.no_selection";
                }
                if (!selection.stream().allMatch(row -> row.stored(DestinationType.GIT))) {
                    yield selection.size() > 1
                            ? "screen.worldarchive.browser.disabled.no_git_copy_many"
                            : "screen.worldarchive.browser.disabled.no_git_copy";
                }
                yield capabilities.gitRemoteConfigured() ? null : "screen.worldarchive.browser.disabled.no_remote";
            }
            case OPEN_FOLDER -> capabilities.managedFolderAvailable()
                    ? null
                    : "screen.worldarchive.browser.disabled.no_folder";
            case STORAGE, SETTINGS -> null;
        });
    }
}
