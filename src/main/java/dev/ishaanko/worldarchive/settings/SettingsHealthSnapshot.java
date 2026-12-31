package dev.ishaanko.worldarchive.settings;

public record SettingsHealthSnapshot(
        SettingsHealthItem gitTool,
        SettingsHealthItem lfsTool,
        SettingsHealthItem repository,
        SettingsHealthItem zipFolder) {
    public static SettingsHealthSnapshot unchecked(SettingsHealthProbe.Request request) {
        return placeholder(request, SettingsHealthItem.UNCHECKED);
    }

    public static SettingsHealthSnapshot unavailable(SettingsHealthProbe.Request request, String message) {
        return placeholder(request, new SettingsHealthItem(SettingsHealthItem.Status.UNAVAILABLE, message));
    }

    private static SettingsHealthSnapshot placeholder(SettingsHealthProbe.Request request, SettingsHealthItem checked) {
        SettingsHealthItem tools = request.gitEnabled() ? checked : SettingsHealthItem.DISABLED;
        return new SettingsHealthSnapshot(
                tools,
                tools,
                part(request.gitEnabled(), request.gitRepository().isPresent(), checked),
                part(request.zipEnabled(), request.zipFolder().isPresent(), checked));
    }

    private static SettingsHealthItem part(boolean enabled, boolean configured, SettingsHealthItem checked) {
        if (!enabled) {
            return SettingsHealthItem.DISABLED;
        }
        return configured ? checked : SettingsHealthItem.UNCONFIGURED;
    }

    public String gitDisplaySummary() {
        return "Git " + gitTool.status().label()
                + " | LFS " + lfsTool.status().label()
                + " | Repository " + repository.status().label();
    }

    public String gitSummary() {
        return "Git: " + gitTool.message()
                + " | LFS: " + lfsTool.message()
                + " | Repository: " + repository.message();
    }

    public String zipDisplaySummary() {
        return "ZIP Folder " + zipFolder.status().label();
    }

    public String zipSummary() {
        return "ZIP " + zipFolder.message();
    }
}
