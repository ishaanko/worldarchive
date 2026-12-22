package dev.ishaanko.worldarchive.settings;

public record SettingsHealthItem(Status status, String message) {
    public static final SettingsHealthItem UNCHECKED = new SettingsHealthItem(Status.UNCHECKED, "not checked");
    public static final SettingsHealthItem DISABLED = new SettingsHealthItem(Status.DISABLED, "disabled");
    public static final SettingsHealthItem UNCONFIGURED =
            new SettingsHealthItem(Status.UNCONFIGURED, "not configured");

    public enum Status {
        HEALTHY("Ready"),
        DISABLED("Disabled"),
        UNCHECKED("Checking"),
        UNCONFIGURED("Not Configured"),
        TOOL_MISSING("Missing"),
        UNAVAILABLE("Unavailable");

        private final String label;

        Status(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }
    }
}
