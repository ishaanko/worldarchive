package dev.ishaanko.worldarchive.settings;

import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.model.WorldId;
import java.util.Map;
import java.util.Optional;

// The configuration to save, or what is wrong: by field, and by world for a world's own fields.
public record SettingsValidation(
        Optional<WorldArchiveConfig> config,
        Map<SettingsField, String> issues,
        Map<WorldId, Map<SettingsField, String>> worldIssues) {
    public static SettingsValidation valid(WorldArchiveConfig config) {
        return new SettingsValidation(Optional.of(config), Map.of(), Map.of());
    }

    public static SettingsValidation invalid(
            Map<SettingsField, String> issues, Map<WorldId, Map<SettingsField, String>> worldIssues) {
        return new SettingsValidation(Optional.empty(), issues, worldIssues);
    }

    public boolean isValid() {
        return config.isPresent();
    }

    public Optional<String> issue(SettingsField field) {
        return Optional.ofNullable(issues.get(field));
    }

    public Optional<String> issue(WorldId world, SettingsField field) {
        return Optional.ofNullable(worldIssues.getOrDefault(world, Map.of()).get(field));
    }

    public Optional<String> firstWorldIssue() {
        return worldIssues.values().stream().flatMap(fields -> fields.values().stream()).findFirst();
    }

    public Optional<String> firstIssue() {
        return issues.values().stream().findFirst().or(this::firstWorldIssue);
    }
}
