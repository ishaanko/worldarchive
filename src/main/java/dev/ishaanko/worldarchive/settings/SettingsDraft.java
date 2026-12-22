package dev.ishaanko.worldarchive.settings;

import dev.ishaanko.worldarchive.config.DestinationTriggerConfig;
import dev.ishaanko.worldarchive.config.GitDestinationConfig;
import dev.ishaanko.worldarchive.config.PathSafety;
import dev.ishaanko.worldarchive.config.RemoteUpload;
import dev.ishaanko.worldarchive.config.RemoteUrlPolicy;
import dev.ishaanko.worldarchive.config.TriggerConfig;
import dev.ishaanko.worldarchive.config.WorldArchiveConfig;
import dev.ishaanko.worldarchive.config.WorldConfig;
import dev.ishaanko.worldarchive.config.ZipDestinationConfig;
import dev.ishaanko.worldarchive.model.BackupTrigger;
import dev.ishaanko.worldarchive.model.DestinationType;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.WorldId;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

// The settings screen's fields as the player typed them. Not thread-safe: hand another thread a copy.
public final class SettingsDraft {
    private static final int MESSAGE_LIMIT = 512;
    private static final String GIT_REPOSITORY_LABEL = "Local repository root";
    private static final String ZIP_FOLDER_LABEL = "Archive folder";
    private static final String REQUIRED_WHILE_ENABLED = " is required while this destination is enabled";
    private static final String UNCHECKED_DESTINATION = "The destination path could not be validated";
    private static final boolean WINDOWS = File.separatorChar == '\\';

    public String scheduleInterval;
    public boolean gitEnabled;
    public String gitRepository;
    public String gitRemoteName;
    public String gitLfsPatterns;
    public RemoteUpload gitRemoteUpload;
    public boolean zipEnabled;
    public String zipDestination;
    private final WorldArchiveConfig base;
    private final Map<DestinationType, EnumSet<BackupTrigger>> triggers = new EnumMap<>(DestinationType.class);
    private final Map<WorldId, World> worlds = new LinkedHashMap<>();

    private SettingsDraft(WorldArchiveConfig base, WorldArchiveConfig values) {
        this.base = base;
        scheduleInterval = Integer.toString(values.triggers().scheduleIntervalMinutes());
        gitEnabled = values.git().enabled();
        gitRepository = pathText(values.git().repository());
        gitRemoteName = values.git().remoteName();
        gitLfsPatterns = String.join(", ", values.git().lfsPatterns());
        gitRemoteUpload = values.git().remoteUpload();
        zipEnabled = values.zip().enabled();
        zipDestination = pathText(values.zip().destination());
        triggers.put(DestinationType.GIT, enabledTriggers(values.triggers(), values.git().triggers()));
        triggers.put(DestinationType.ZIP, enabledTriggers(values.triggers(), values.zip().triggers()));
        values.worlds().forEach(world -> worlds.put(world.worldId(), new World(world)));
    }

    private SettingsDraft(SettingsDraft source) {
        base = source.base;
        scheduleInterval = source.scheduleInterval;
        gitEnabled = source.gitEnabled;
        gitRepository = source.gitRepository;
        gitRemoteName = source.gitRemoteName;
        gitLfsPatterns = source.gitLfsPatterns;
        gitRemoteUpload = source.gitRemoteUpload;
        zipEnabled = source.zipEnabled;
        zipDestination = source.zipDestination;
        source.triggers.forEach((destination, enabled) -> triggers.put(destination, EnumSet.copyOf(enabled)));
        source.worlds.forEach((worldId, world) -> worlds.put(worldId, new World(world)));
    }

    public static SettingsDraft from(WorldArchiveConfig config) {
        return new SettingsDraft(config, config);
    }

    // Folders and remotes stay as saved, so existing backups stay reachable.
    public SettingsDraft withDefaults() {
        WorldArchiveConfig defaults = WorldArchiveConfig.defaults();
        return new SettingsDraft(base, defaults
                .withGit(defaults.git().withRepository(base.git().repository()))
                .withZip(defaults.zip().withDestination(base.zip().destination()))
                .withWorlds(base.worlds().stream().map(world -> world.withEnabled(true)).toList()));
    }

    public SettingsDraft copy() {
        return new SettingsDraft(this);
    }

    public WorldArchiveConfig base() {
        return base;
    }

    // Whether a folder can be reached right now is not checked: the health footer warns, saving still works.
    public SettingsValidation validate(Collection<Path> knownWorldPaths) {
        Map<SettingsField, String> issues = new EnumMap<>(SettingsField.class);
        List<Path> sourceWorlds = sourceWorlds(knownWorldPaths, issues);
        int interval = scheduleIntervalMinutes(issues);
        Optional<Path> repository = folder(gitRepository, GIT_REPOSITORY_LABEL, sourceWorlds,
                issue -> issues.put(SettingsField.GIT_REPOSITORY, issue));
        if (gitEnabled && typed(gitRepository).isBlank()) {
            issues.put(SettingsField.GIT_REPOSITORY, GIT_REPOSITORY_LABEL + REQUIRED_WHILE_ENABLED);
        }
        Optional<Path> zipFolder = folder(zipDestination, ZIP_FOLDER_LABEL, sourceWorlds,
                issue -> issues.put(SettingsField.ZIP_DESTINATION, issue));
        if (zipEnabled && typed(zipDestination).isBlank()) {
            issues.put(SettingsField.ZIP_DESTINATION, ZIP_FOLDER_LABEL + REQUIRED_WHILE_ENABLED);
        }
        problem(() -> GitDestinationConfig.validateRemoteName(gitRemoteName))
                .ifPresent(issue -> issues.put(SettingsField.GIT_REMOTE_NAME, issue));
        List<String> patterns = Arrays.stream(gitLfsPatterns.split("[,\\r\\n]+"))
                .map(String::strip)
                .filter(pattern -> !pattern.isEmpty())
                .toList();
        problem(() -> GitDestinationConfig.validateLfsPatterns(patterns))
                .ifPresent(issue -> issues.put(SettingsField.GIT_LFS_PATTERNS, issue));
        Map<WorldId, Map<SettingsField, String>> worldIssues = new LinkedHashMap<>();
        List<WorldConfig> editedWorlds = editedWorlds(sourceWorlds, worldIssues);
        if (!issues.isEmpty() || !worldIssues.isEmpty()) {
            return SettingsValidation.invalid(issues, worldIssues);
        }
        return SettingsValidation.valid(new WorldArchiveConfig(
                new TriggerConfig(
                        anyDestination(BackupTrigger.MANUAL),
                        anyDestination(BackupTrigger.WORLD_EXIT),
                        anyDestination(BackupTrigger.SCHEDULED),
                        interval),
                new GitDestinationConfig(gitEnabled, repository, gitRemoteName,
                        destinationTriggers(DestinationType.GIT), patterns, gitRemoteUpload),
                new ZipDestinationConfig(zipEnabled, zipFolder, destinationTriggers(DestinationType.ZIP)),
                editedWorlds));
    }

    // Only values the player changed replace the current ones, so a save made meanwhile elsewhere is kept.
    public UnaryOperator<WorldArchiveConfig> changes(WorldArchiveConfig edited) {
        return current -> merge(base, edited, current);
    }

    private static WorldArchiveConfig merge(
            WorldArchiveConfig opened, WorldArchiveConfig edited, WorldArchiveConfig current) {
        TriggerConfig openedTriggers = opened.triggers();
        TriggerConfig editedTriggers = edited.triggers();
        TriggerConfig currentTriggers = current.triggers();
        GitDestinationConfig openedGit = opened.git();
        GitDestinationConfig editedGit = edited.git();
        GitDestinationConfig currentGit = current.git();
        ZipDestinationConfig openedZip = opened.zip();
        ZipDestinationConfig editedZip = edited.zip();
        ZipDestinationConfig currentZip = current.zip();
        return new WorldArchiveConfig(
                new TriggerConfig(
                        pick(openedTriggers, editedTriggers, currentTriggers, TriggerConfig::manualEnabled),
                        pick(openedTriggers, editedTriggers, currentTriggers, TriggerConfig::worldExitEnabled),
                        pick(openedTriggers, editedTriggers, currentTriggers, TriggerConfig::scheduledEnabled),
                        pick(openedTriggers, editedTriggers, currentTriggers, TriggerConfig::scheduleIntervalMinutes)),
                new GitDestinationConfig(
                        pick(openedGit, editedGit, currentGit, GitDestinationConfig::enabled),
                        pick(openedGit, editedGit, currentGit, GitDestinationConfig::repository),
                        pick(openedGit, editedGit, currentGit, GitDestinationConfig::remoteName),
                        pick(openedGit, editedGit, currentGit, GitDestinationConfig::triggers),
                        pick(openedGit, editedGit, currentGit, GitDestinationConfig::lfsPatterns),
                        pick(openedGit, editedGit, currentGit, GitDestinationConfig::remoteUpload)),
                new ZipDestinationConfig(
                        pick(openedZip, editedZip, currentZip, ZipDestinationConfig::enabled),
                        pick(openedZip, editedZip, currentZip, ZipDestinationConfig::destination),
                        pick(openedZip, editedZip, currentZip, ZipDestinationConfig::triggers)),
                current.worlds().stream().map(world -> mergeWorld(opened, edited, world)).toList());
    }

    // The screen does not edit a world's folder or storage policy, so those stay current.
    private static WorldConfig mergeWorld(WorldArchiveConfig opened, WorldArchiveConfig edited, WorldConfig current) {
        Optional<WorldConfig> before = opened.world(current.worldId());
        Optional<WorldConfig> after = edited.world(current.worldId());
        if (before.isEmpty() || after.isEmpty()) {
            return current;
        }
        return current
                .withEnabled(pick(before.get(), after.get(), current, WorldConfig::enabled))
                .withRemoteUrl(pick(before.get(), after.get(), current, WorldConfig::remoteUrl))
                .withZipDestination(pick(before.get(), after.get(), current, WorldConfig::zipDestination));
    }

    private static <R, T> T pick(R opened, R edited, R current, Function<R, T> field) {
        T mine = field.apply(edited);
        return mine.equals(field.apply(opened)) ? field.apply(current) : mine;
    }

    private List<Path> sourceWorlds(Collection<Path> knownWorldPaths, Map<SettingsField, String> issues) {
        List<Path> sourceWorlds = new ArrayList<>(knownWorldPaths);
        base.worlds().forEach(world -> sourceWorlds.add(world.path()));
        try {
            return PathSafety.canonicalizeAll(sourceWorlds);
        } catch (IOException exception) {
            issues.put(SettingsField.DESTINATIONS, SafeText.from(exception, UNCHECKED_DESTINATION, MESSAGE_LIMIT));
            return List.of();
        }
    }

    private int scheduleIntervalMinutes(Map<SettingsField, String> issues) {
        try {
            int minutes = Integer.parseInt(scheduleInterval.strip());
            if (TriggerConfig.isValidInterval(minutes)) {
                return minutes;
            }
        } catch (NumberFormatException exception) {
            // Not a number is reported like an out of range one.
        }
        issues.put(SettingsField.SCHEDULE_INTERVAL,
                "Use a whole number from 1 to " + TriggerConfig.MAXIMUM_SCHEDULE_INTERVAL_MINUTES + " minutes");
        return TriggerConfig.DEFAULT_SCHEDULE_INTERVAL_MINUTES;
    }

    private List<WorldConfig> editedWorlds(
            List<Path> sourceWorlds, Map<WorldId, Map<SettingsField, String>> worldIssues) {
        List<WorldConfig> edited = new ArrayList<>(base.worlds().size());
        for (WorldConfig config : base.worlds()) {
            World world = world(config.worldId());
            String code = config.worldId().displayCode();
            Map<SettingsField, String> issues = new EnumMap<>(SettingsField.class);
            Optional<Path> zipFolder = folder(world.zipDestination, "ZIP folder for world " + code, sourceWorlds,
                    issue -> issues.put(SettingsField.WORLD_ZIP_DESTINATION, issue));
            Optional<String> remoteUrl = remoteUrl(world.remoteUrl, code,
                    issue -> issues.put(SettingsField.WORLD_REMOTE_URL, issue));
            if (!issues.isEmpty()) {
                worldIssues.put(config.worldId(), issues);
            }
            edited.add(config.withEnabled(world.enabled).withRemoteUrl(remoteUrl).withZipDestination(zipFolder));
        }
        return edited;
    }

    private static Optional<Path> folder(String value, String label, List<Path> sourceWorlds, Consumer<String> issue) {
        String typed = typed(value);
        if (typed.isBlank()) {
            return Optional.empty();
        }
        Path path;
        try {
            path = Path.of(typed);
        } catch (InvalidPathException exception) {
            issue.accept(label + " is not a folder path this computer can use; check it for characters such as < > | ? *");
            return Optional.empty();
        }
        if (!path.isAbsolute()) {
            issue.accept(label + " must be a full folder path, such as one chosen with Browse...");
            return Optional.empty();
        }
        try {
            Path destination = PathSafety.requireOutsideWorlds(path, sourceWorlds);
            if (PathSafety.nearestExisting(destination).filter(existing -> !Files.isDirectory(existing)).isPresent()) {
                issue.accept(label + " or its nearest existing parent is not a folder");
                return Optional.empty();
            }
            return Optional.of(destination);
        } catch (IOException exception) {
            issue.accept(SafeText.from(exception, UNCHECKED_DESTINATION, MESSAGE_LIMIT));
            return Optional.empty();
        }
    }

    private static Optional<String> remoteUrl(String value, String worldCode, Consumer<String> issue) {
        String typed = value.strip();
        if (typed.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(RemoteUrlPolicy.validateConfiguredPlain(typed));
        } catch (IllegalArgumentException exception) {
            issue.accept("Git remote for world " + worldCode + " is invalid: " + exception.getMessage());
            return Optional.empty();
        }
    }

    static Optional<Path> parseAbsolute(String value) {
        String typed = typed(value);
        if (typed.isBlank()) {
            return Optional.empty();
        }
        try {
            Path path = Path.of(typed);
            return path.isAbsolute() ? Optional.of(path.normalize()) : Optional.empty();
        } catch (InvalidPathException exception) {
            return Optional.empty();
        }
    }

    // Windows "Copy as path" adds quotes. Outside Windows a folder name can end in a space, so there
    // only line breaks are dropped from the end.
    private static String typed(String value) {
        String stripped = value.strip();
        if (stripped.length() >= 2 && stripped.startsWith("\"") && stripped.endsWith("\"")) {
            return expandHome(stripped.substring(1, stripped.length() - 1));
        }
        return expandHome(WINDOWS ? stripped : value.stripLeading().replaceFirst("[\\r\\n\\t]+$", ""));
    }

    private static String expandHome(String value) {
        String home = System.getProperty("user.home");
        boolean fromHome = value.equals("~") || value.startsWith("~/") || value.startsWith("~\\");
        return home == null || home.isBlank() || !fromHome ? value : home + value.substring(1);
    }

    private static Optional<String> problem(Runnable check) {
        try {
            check.run();
            return Optional.empty();
        } catch (IllegalArgumentException exception) {
            return Optional.of(exception.getMessage());
        }
    }

    private static EnumSet<BackupTrigger> enabledTriggers(TriggerConfig global, DestinationTriggerConfig destination) {
        EnumSet<BackupTrigger> enabled = EnumSet.allOf(BackupTrigger.class);
        enabled.removeIf(trigger -> !global.enabledFor(trigger) || !destination.enabledFor(trigger));
        return enabled;
    }

    private DestinationTriggerConfig destinationTriggers(DestinationType destination) {
        return new DestinationTriggerConfig(
                trigger(destination, BackupTrigger.MANUAL),
                trigger(destination, BackupTrigger.WORLD_EXIT),
                trigger(destination, BackupTrigger.SCHEDULED));
    }

    private boolean anyDestination(BackupTrigger trigger) {
        return triggers.values().stream().anyMatch(enabled -> enabled.contains(trigger));
    }

    public boolean trigger(DestinationType destination, BackupTrigger trigger) {
        return triggers.get(destination).contains(trigger);
    }

    public void setTrigger(DestinationType destination, BackupTrigger trigger, boolean enabled) {
        if (enabled) {
            triggers.get(destination).add(trigger);
        } else {
            triggers.get(destination).remove(trigger);
        }
    }

    public World world(WorldId worldId) {
        return worlds.get(worldId);
    }

    public boolean worldZipOverride(WorldId worldId) {
        return world(worldId).zipOverride;
    }

    // Unticking remembers the world's folder; ticking brings it back, or starts from the ZIP tab's folder.
    public void setWorldZipOverride(WorldId worldId, boolean override) {
        World world = world(worldId);
        if (override == world.zipOverride) {
            return;
        }
        world.zipOverride = override;
        if (override) {
            world.zipDestination = world.remembered.isEmpty() ? zipDestination : world.remembered;
        } else {
            world.remembered = world.zipDestination;
            world.zipDestination = "";
        }
    }

    public SettingsHealthProbe.Request probeRequest() {
        return new SettingsHealthProbe.Request(
                gitEnabled, parseAbsolute(gitRepository), zipEnabled, parseAbsolute(zipDestination));
    }

    private static String pathText(Optional<Path> path) {
        return path.map(Path::toString).orElse("");
    }

    public static final class World {
        public boolean enabled;
        public String remoteUrl;
        public String zipDestination;
        private boolean zipOverride;
        private String remembered = "";

        private World(WorldConfig config) {
            enabled = config.enabled();
            remoteUrl = config.remoteUrl().orElse("");
            zipDestination = pathText(config.zipDestination());
            zipOverride = !zipDestination.isEmpty();
        }

        private World(World source) {
            enabled = source.enabled;
            remoteUrl = source.remoteUrl;
            zipDestination = source.zipDestination;
            zipOverride = source.zipOverride;
            remembered = source.remembered;
        }
    }
}
