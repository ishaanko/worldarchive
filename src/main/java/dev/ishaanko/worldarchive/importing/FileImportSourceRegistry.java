package dev.ishaanko.worldarchive.importing;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.ImportSourceId;
import dev.ishaanko.worldarchive.model.WorldId;
import dev.ishaanko.worldarchive.support.AtomicFiles;
import dev.ishaanko.worldarchive.support.JsonFields;
import dev.ishaanko.worldarchive.support.LockedFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class FileImportSourceRegistry {
    private static final int SCHEMA_VERSION = 1;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final JsonFields<IOException> FIELDS = new JsonFields<>(IOException::new);

    private final LockedFile lock;
    private final Path file;

    public FileImportSourceRegistry(Path file) {
        this.lock = new LockedFile(file);
        this.file = lock.file();
    }

    public void put(ImportSource source) throws IOException {
        lock.withLock(() -> {
            Map<ImportSourceId, ImportSource> sources = readSources();
            ImportSource current = sources.get(source.id());
            Map<BackupId, ImportSource.Binding> artifacts = new LinkedHashMap<>();
            if (current != null) {
                if (current.mode() != source.mode() || !current.location().equals(source.location())) {
                    throw new IOException("Import source identity is already assigned to another location");
                }
                artifacts.putAll(current.artifacts());
            }
            for (ImportSource.Binding binding : source.artifacts().values()) {
                ImportSource.Binding existing = artifacts.putIfAbsent(binding.backupId(), binding);
                if (existing != null && !existing.equals(binding)) {
                    throw new IOException("Import source contains a conflicting artifact binding");
                }
            }
            sources.put(source.id(), new ImportSource(source.id(), source.mode(), source.location(), artifacts));
            writeSources(sources);
            return null;
        });
    }

    public Optional<ImportSource> find(ImportSourceId sourceId) throws IOException {
        return lock.withLock(() -> Optional.ofNullable(readSources().get(sourceId)));
    }

    public List<ImportSource> list() throws IOException {
        return lock.withLock(() -> readSources().values().stream()
                .sorted(Comparator.comparing(ImportSource::id))
                .toList());
    }

    public void unlink(Map<BackupId, ImportSourceId> deleted) throws IOException {
        if (deleted.isEmpty()) {
            return;
        }
        lock.withLock(() -> {
            Map<ImportSourceId, ImportSource> sources = readSources();
            deleted.forEach((backupId, sourceId) -> sources.computeIfPresent(sourceId, (_, source) -> {
                Map<BackupId, ImportSource.Binding> artifacts = new LinkedHashMap<>(source.artifacts());
                artifacts.remove(backupId);
                return artifacts.isEmpty()
                        ? null
                        : new ImportSource(source.id(), source.mode(), source.location(), artifacts);
            }));
            writeSources(sources);
            return null;
        });
    }

    private Map<ImportSourceId, ImportSource> readSources() throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return new LinkedHashMap<>();
        }
        try {
            JsonObject root = FIELDS.parseObject(AtomicFiles.readUtf8(file), "Import source registry");
            int schemaVersion = FIELDS.requiredInt(root, "schemaVersion");
            if (schemaVersion != SCHEMA_VERSION) {
                throw new IOException("Unsupported import source registry schema: " + schemaVersion);
            }
            Map<ImportSourceId, ImportSource> sources = new LinkedHashMap<>();
            for (JsonObject encoded : FIELDS.requiredObjects(root, "sources")) {
                ImportSource source = decodeSource(encoded);
                if (sources.putIfAbsent(source.id(), source) != null) {
                    throw new IOException("Import source registry contains duplicate source IDs");
                }
            }
            return sources;
        } catch (IllegalArgumentException exception) {
            throw new IOException("Import source registry is malformed or invalid", exception);
        }
    }

    private void writeSources(Map<ImportSourceId, ImportSource> sources) throws IOException {
        JsonArray encoded = new JsonArray();
        sources.values().stream()
                .sorted(Comparator.comparing(ImportSource::id))
                .forEach(source -> encoded.add(encodeSource(source)));
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", SCHEMA_VERSION);
        root.add("sources", encoded);
        AtomicFiles.writeUtf8(file, GSON.toJson(root) + "\n");
    }

    private static JsonObject encodeSource(ImportSource source) {
        JsonArray artifacts = new JsonArray();
        source.artifacts().values().stream()
                .sorted(Comparator.comparing(ImportSource.Binding::backupId))
                .forEach(binding -> {
                    JsonObject encoded = new JsonObject();
                    encoded.addProperty("worldId", binding.worldId().toString());
                    encoded.addProperty("backupId", binding.backupId().toString());
                    encoded.addProperty("locator", binding.locator());
                    encoded.addProperty("fingerprint", binding.fingerprint());
                    artifacts.add(encoded);
                });
        JsonObject encoded = new JsonObject();
        encoded.addProperty("id", source.id().toString());
        encoded.addProperty("mode", source.mode().name());
        encoded.addProperty("location", source.location());
        encoded.add("artifacts", artifacts);
        return encoded;
    }

    private static ImportSource decodeSource(JsonObject encoded) throws IOException {
        ImportSourceId id = ImportSourceId.parse(FIELDS.requiredString(encoded, "id"));
        ImportSource.Mode mode = FIELDS.requiredEnum(encoded, "mode", ImportSource.Mode.class);
        String location = FIELDS.requiredString(encoded, "location");
        Map<BackupId, ImportSource.Binding> bindings = new LinkedHashMap<>();
        for (JsonObject artifact : FIELDS.requiredObjects(encoded, "artifacts")) {
            ImportSource.Binding binding = new ImportSource.Binding(
                    WorldId.parse(FIELDS.requiredString(artifact, "worldId")),
                    BackupId.parse(FIELDS.requiredString(artifact, "backupId")),
                    FIELDS.requiredString(artifact, "locator"),
                    FIELDS.requiredString(artifact, "fingerprint"));
            if (bindings.putIfAbsent(binding.backupId(), binding) != null) {
                throw new IOException("Import source contains duplicate backup IDs");
            }
        }
        return new ImportSource(id, mode, location, bindings);
    }
}
