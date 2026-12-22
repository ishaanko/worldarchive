package dev.ishaanko.worldarchive.ui.model;

import java.util.Optional;

/** What the runtime knows about a world that its backup records cannot tell the browser. */
public record BackupBrowserCapabilities(
        boolean operationInProgress,
        boolean sourceAvailable,
        Optional<CreateBlock> createBlock,
        boolean gitRemoteConfigured,
        boolean managedFolderAvailable,
        Optional<String> warning) {
    /** Why the settings let no new backup of the world be made, although its folder is there. */
    public enum CreateBlock {
        WORLD_OFF("screen.worldarchive.browser.create_world_off"),
        NO_DESTINATION("screen.worldarchive.browser.create_no_destination"),
        /** Only Git takes manual backups, and Git or Git LFS is missing. */
        GIT_MISSING("screen.worldarchive.browser.create_git_missing"),
        /** A backup folder is inside a world, so every backup is paused. */
        STORAGE_PROBLEM("screen.worldarchive.browser.create_storage_problem");

        private final String key;

        CreateBlock(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }
    }

    public BackupBrowserCapabilities withOperationInProgress() {
        return new BackupBrowserCapabilities(
                true, sourceAvailable, createBlock, gitRemoteConfigured, managedFolderAvailable, warning);
    }
}
