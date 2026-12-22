package dev.ishaanko.worldarchive.ui.model;

import java.util.Optional;

public record BackupBrowserCapabilities(
        boolean operationInProgress,
        boolean sourceAvailable,
        Optional<CreateBlock> createBlock,
        boolean gitRemoteConfigured,
        boolean managedFolderAvailable,
        Optional<String> warning) {
    public enum CreateBlock {
        WORLD_OFF("screen.worldarchive.browser.create_world_off"),
        NO_DESTINATION("screen.worldarchive.browser.create_no_destination"),
        GIT_MISSING("screen.worldarchive.browser.create_git_missing"),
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
