package dev.ishaanko.worldarchive.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.ishaanko.worldarchive.model.SafeText;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.support.AtomicFiles;
import dev.ishaanko.worldarchive.support.JsonFields;
import dev.ishaanko.worldarchive.support.LockedFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// A file that exists but cannot be read is never written over; only reset() moves it aside.
public final class WorldArchiveConfigStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    // Schema 4 is WorldArchive 0.1.1: one remote URL template with {worldId} served every world.
    private static final int OLDEST_SCHEMA_VERSION = 4;
    private static final int REMOTE_TEMPLATE_SCHEMA_VERSION = 4;
    private static final int STORAGE_POLICY_SCHEMA_VERSION = 7;
    private static final String WORLD_ID_PLACEHOLDER = "{worldId}";
    private static final int MAXIMUM_CONFIG_BYTES = 1_048_576;
    private static final int MESSAGE_LIMIT = 512;
    private static final DateTimeFormatter KEPT_COPY_TIME =
            DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final JsonFields<ConfigurationException> FIELDS = new JsonFields<>(ConfigurationException::new);
    private static final List<String> CREDENTIAL_NAMES =
            List.of("password", "passwd", "token", "secret", "credential", "apikey");

    private final Path file;
    private final LockedFile lock;
    private final DefaultDestinations defaults;

    public WorldArchiveConfigStore(Path file, DefaultDestinations defaults) {
        this.file = file.toAbsolutePath().normalize();
        this.lock = new LockedFile(this.file);
        this.defaults = defaults;
    }

    public WorldArchiveConfig load() throws UnreadableConfigurationException {
        try {
            return lock.withLock(() -> {
                Stored stored = read();
                WorldArchiveConfig kept = defaults.withoutDefaults(stored.config());
                if (stored.outdated() || !kept.equals(stored.config())) {
                    upgradeInPlace(kept, stored);
                }
                return defaults.resolve(kept).canonicalize();
            });
        } catch (UnreadableConfigurationException exception) {
            throw exception;
        } catch (IOException | RuntimeException exception) {
            throw new UnreadableConfigurationException(file, exception);
        }
    }

    // The change applies to what the file holds now, so a save by another game instance is kept.
    public WorldArchiveConfig update(UnaryOperator<WorldArchiveConfig> change, Collection<Path> knownWorldPaths)
            throws IOException {
        List<Path> worlds = List.copyOf(knownWorldPaths);
        return lock.withLock(() -> {
            Stored stored = read();
            WorldArchiveConfig current = defaults.resolve(stored.config()).canonicalize();
            WorldArchiveConfig changed = change.apply(current);
            if (changed.equals(current)) {
                return current;
            }
            WorldArchiveConfig validated = changed.validateDestinations(worlds);
            write(defaults.withoutDefaults(validated), stored);
            return validated;
        });
    }

    // Empty when the file reads again, as after another game instance fixed it: nothing is replaced then.
    public Optional<Reset> reset(UnaryOperator<WorldArchiveConfig> start, Collection<Path> knownWorldPaths, Instant now)
            throws IOException {
        List<Path> worlds = List.copyOf(knownWorldPaths);
        return lock.withLock(() -> {
            try {
                read();
                return Optional.empty();
            } catch (UnreadableConfigurationException unreadable) {
                WorldArchiveConfig fresh = start.apply(defaults.resolve(WorldArchiveConfig.defaults()))
                        .validateDestinations(worlds);
                return Optional.of(new Reset(fresh, replaceUnreadable(fresh, now)));
            }
        });
    }

    private Path replaceUnreadable(WorldArchiveConfig fresh, Instant now) throws IOException {
        Path keptCopy = file.resolveSibling(file.getFileName() + ".unreadable-" + KEPT_COPY_TIME.format(now));
        Files.move(file, keptCopy);
        try {
            AtomicFiles.writeUtf8(file, encode(defaults.withoutDefaults(fresh)), MAXIMUM_CONFIG_BYTES);
        } catch (IOException | RuntimeException exception) {
            try {
                Files.move(keptCopy, file);
            } catch (IOException | RuntimeException moveBack) {
                exception.addSuppressed(moveBack);
            }
            throw exception;
        }
        return keptCopy;
    }

    private Stored read() throws UnreadableConfigurationException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return new Stored(WorldArchiveConfig.defaults(), WorldArchiveConfig.CURRENT_SCHEMA_VERSION, "");
        }
        try {
            String text = AtomicFiles.readUtf8(file, MAXIMUM_CONFIG_BYTES);
            JsonObject root = FIELDS.parseObject(text, "WorldArchive settings");
            rejectCredentialFields(root);
            int schemaVersion = FIELDS.requiredInt(root, "schemaVersion");
            return new Stored(parse(root, schemaVersion), schemaVersion, text);
        } catch (IOException | RuntimeException exception) {
            throw new UnreadableConfigurationException(file, exception);
        }
    }

    // A failure is only logged: the settings were read, and the next change writes the file.
    private void upgradeInPlace(WorldArchiveConfig config, Stored stored) {
        try {
            write(config, stored);
        } catch (IOException exception) {
            LOGGER.warn("WorldArchive settings could not be upgraded in place: {}",
                    SafeText.from(exception, "the file could not be written", MESSAGE_LIMIT));
        }
    }

    private void write(WorldArchiveConfig config, Stored replaced) throws IOException {
        if (replaced.outdated()) {
            Path backup = file.resolveSibling(file.getFileName() + ".schema" + replaced.schemaVersion() + ".bak");
            if (!Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
                AtomicFiles.writeUtf8(backup, replaced.text(), MAXIMUM_CONFIG_BYTES);
            }
        }
        AtomicFiles.writeUtf8(file, encode(config), MAXIMUM_CONFIG_BYTES);
    }

    // Unknown fields that older versions wrote (health, the 0.1.0 shared repository) are ignored.
    private WorldArchiveConfig parse(JsonObject root, int schemaVersion) throws ConfigurationException {
        if (schemaVersion < OLDEST_SCHEMA_VERSION || schemaVersion > WorldArchiveConfig.CURRENT_SCHEMA_VERSION) {
            throw new UnsupportedSchemaVersionException(schemaVersion);
        }
        JsonObject destinations = FIELDS.requiredObject(root, "destinations");
        JsonObject git = FIELDS.requiredObject(destinations, "git");
        Optional<String> remoteTemplate = schemaVersion == REMOTE_TEMPLATE_SCHEMA_VERSION
                ? FIELDS.optionalString(git, "remoteUrlTemplate")
                : Optional.empty();
        JsonObject triggers = FIELDS.requiredObject(root, "triggers");
        DestinationTriggerConfig global = parseTriggers(triggers);
        TriggerConfig globalTriggers = new TriggerConfig(
                global.manualEnabled(),
                global.worldExitEnabled(),
                global.scheduledEnabled(),
                FIELDS.requiredInt(triggers, "scheduleIntervalMinutes"));
        GitDestinationConfig gitConfig = parseGit(git);
        ZipDestinationConfig zipConfig = parseZip(FIELDS.requiredObject(destinations, "zip"));
        List<WorldConfig> worlds = new ArrayList<>();
        for (JsonObject world : FIELDS.requiredObjects(root, "worlds")) {
            worlds.add(parseWorld(world, schemaVersion, remoteTemplate));
        }
        return new WorldArchiveConfig(globalTriggers, gitConfig, zipConfig, worlds);
    }

    private GitDestinationConfig parseGit(JsonObject object) throws ConfigurationException {
        return new GitDestinationConfig(
                FIELDS.requiredBoolean(object, "enabled"),
                optionalPath(object, "repositoryRoot"),
                FIELDS.requiredString(object, "remoteName"),
                parseTriggers(FIELDS.requiredObject(object, "triggers")),
                FIELDS.requiredStrings(object, "lfsPatterns"),
                // Versions before remoteUpload existed uploaded every backup.
                object.has("remoteUpload")
                        ? FIELDS.requiredEnum(object, "remoteUpload", RemoteUpload.class)
                        : RemoteUpload.EVERY_BACKUP);
    }

    private ZipDestinationConfig parseZip(JsonObject object) throws ConfigurationException {
        return new ZipDestinationConfig(
                FIELDS.requiredBoolean(object, "enabled"),
                optionalPath(object, "destination"),
                parseTriggers(FIELDS.requiredObject(object, "triggers")));
    }

    private static DestinationTriggerConfig parseTriggers(JsonObject object) throws ConfigurationException {
        return new DestinationTriggerConfig(
                FIELDS.requiredBoolean(object, "manualEnabled"),
                FIELDS.requiredBoolean(object, "worldExitEnabled"),
                FIELDS.requiredBoolean(object, "scheduledEnabled"));
    }

    private WorldConfig parseWorld(JsonObject world, int schemaVersion, Optional<String> remoteTemplate)
            throws ConfigurationException {
        WorldId worldId = WorldId.parse(FIELDS.requiredString(world, "worldId"));
        Optional<String> remoteUrl = remoteTemplate.isPresent()
                ? Optional.of(remoteFromTemplate(remoteTemplate.get(), worldId))
                : FIELDS.optionalString(world, "remoteUrl");
        StoragePolicy storagePolicy = schemaVersion >= STORAGE_POLICY_SCHEMA_VERSION
                ? parseStoragePolicy(FIELDS.requiredObject(world, "storage"))
                : StoragePolicy.defaults();
        boolean enabled = FIELDS.requiredBoolean(world, "enabled");
        Path path = optionalPath(world, "path")
                .orElseThrow(() -> new ConfigurationException("Required filesystem path is missing: path"));
        return new WorldConfig(worldId, enabled, path, remoteUrl, optionalPath(world, "zipDestination"), storagePolicy);
    }

    private static String remoteFromTemplate(String template, WorldId worldId) throws ConfigurationException {
        int first = template.indexOf(WORLD_ID_PLACEHOLDER);
        if (first < 0 || template.indexOf(WORLD_ID_PLACEHOLDER, first + 1) >= 0) {
            throw new ConfigurationException("Git remoteUrlTemplate must include exactly one {worldId} placeholder");
        }
        return template.replace(WORLD_ID_PLACEHOLDER, worldId.toString());
    }

    private static StoragePolicy parseStoragePolicy(JsonObject object) throws ConfigurationException {
        return new StoragePolicy(
                FIELDS.requiredLong(object, "budgetBytes"),
                FIELDS.requiredInt(object, "dailyCopies"),
                FIELDS.requiredInt(object, "weeklyCopies"),
                FIELDS.requiredInt(object, "monthlyCopies"));
    }

    // A relative path is read from the folder that holds the settings file.
    private Optional<Path> optionalPath(JsonObject object, String name) throws ConfigurationException {
        Optional<String> path = FIELDS.optionalString(object, name);
        if (path.isEmpty()) {
            return Optional.empty();
        }
        if (path.get().isBlank()) {
            throw new ConfigurationException("Filesystem path must not be blank: " + name);
        }
        try {
            return Optional.of(file.resolveSibling(path.get()).normalize());
        } catch (InvalidPathException exception) {
            throw new ConfigurationException("Invalid filesystem path in " + name, exception);
        }
    }

    private static String encode(WorldArchiveConfig config) {
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", WorldArchiveConfig.CURRENT_SCHEMA_VERSION);
        TriggerConfig global = config.triggers();
        JsonObject triggers = encodeTriggers(new DestinationTriggerConfig(
                global.manualEnabled(), global.worldExitEnabled(), global.scheduledEnabled()));
        triggers.addProperty("scheduleIntervalMinutes", global.scheduleIntervalMinutes());
        root.add("triggers", triggers);
        JsonObject destinations = new JsonObject();
        destinations.add("git", encodeGit(config.git()));
        destinations.add("zip", encodeZip(config.zip()));
        root.add("destinations", destinations);
        JsonArray worlds = new JsonArray();
        config.worlds().forEach(world -> worlds.add(encodeWorld(world)));
        root.add("worlds", worlds);
        return GSON.toJson(root) + "\n";
    }

    private static JsonObject encodeGit(GitDestinationConfig config) {
        JsonObject git = new JsonObject();
        git.addProperty("enabled", config.enabled());
        config.repository().ifPresent(path -> git.addProperty("repositoryRoot", path.toString()));
        git.addProperty("remoteName", config.remoteName());
        git.add("triggers", encodeTriggers(config.triggers()));
        JsonArray lfsPatterns = new JsonArray();
        config.lfsPatterns().forEach(lfsPatterns::add);
        git.add("lfsPatterns", lfsPatterns);
        git.addProperty("remoteUpload", config.remoteUpload().name());
        git.add("health", healthPlaceholder());
        return git;
    }

    private static JsonObject encodeZip(ZipDestinationConfig config) {
        JsonObject zip = new JsonObject();
        zip.addProperty("enabled", config.enabled());
        config.destination().ifPresent(path -> zip.addProperty("destination", path.toString()));
        zip.add("triggers", encodeTriggers(config.triggers()));
        zip.add("health", healthPlaceholder());
        return zip;
    }

    // 0.3.9 and older refuse a destination without this, then replace the settings with defaults.
    private static JsonObject healthPlaceholder() {
        JsonObject health = new JsonObject();
        health.addProperty("status", "UNCONFIGURED");
        health.addProperty("message", "Not checked");
        health.addProperty("checkedAt", Instant.EPOCH.toString());
        return health;
    }

    private static JsonObject encodeTriggers(DestinationTriggerConfig config) {
        JsonObject triggers = new JsonObject();
        triggers.addProperty("manualEnabled", config.manualEnabled());
        triggers.addProperty("worldExitEnabled", config.worldExitEnabled());
        triggers.addProperty("scheduledEnabled", config.scheduledEnabled());
        return triggers;
    }

    private static JsonObject encodeWorld(WorldConfig config) {
        JsonObject world = new JsonObject();
        world.addProperty("worldId", config.worldId().toString());
        world.addProperty("enabled", config.enabled());
        world.addProperty("path", config.path().toString());
        config.remoteUrl().ifPresent(url -> world.addProperty("remoteUrl", url));
        config.zipDestination().ifPresent(path -> world.addProperty("zipDestination", path.toString()));
        JsonObject storage = new JsonObject();
        storage.addProperty("budgetBytes", config.storagePolicy().budgetBytes());
        storage.addProperty("dailyCopies", config.storagePolicy().dailyCopies());
        storage.addProperty("weeklyCopies", config.storagePolicy().weeklyCopies());
        storage.addProperty("monthlyCopies", config.storagePolicy().monthlyCopies());
        world.add("storage", storage);
        return world;
    }

    // Refuses a hand-written file that keeps a password or token under its own key.
    private static void rejectCredentialFields(JsonElement element) throws ConfigurationException {
        if (element.isJsonObject()) {
            for (var field : element.getAsJsonObject().entrySet()) {
                String name = field.getKey().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
                if (CREDENTIAL_NAMES.stream().anyMatch(name::contains)) {
                    throw new ConfigurationException(
                            "Credential fields are not permitted in WorldArchive configuration");
                }
                rejectCredentialFields(field.getValue());
            }
        } else if (element.isJsonArray()) {
            for (JsonElement value : element.getAsJsonArray()) {
                rejectCredentialFields(value);
            }
        }
    }

    public record Reset(WorldArchiveConfig config, Path keptCopy) {
    }

    private record Stored(WorldArchiveConfig config, int schemaVersion, String text) {
        boolean outdated() {
            return schemaVersion < WorldArchiveConfig.CURRENT_SCHEMA_VERSION;
        }
    }
}
