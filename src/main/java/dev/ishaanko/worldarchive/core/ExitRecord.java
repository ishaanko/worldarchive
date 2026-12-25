package dev.ishaanko.worldarchive.core;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import dev.ishaanko.worldarchive.model.BackupId;
import dev.ishaanko.worldarchive.model.BackupManifest;
import dev.ishaanko.worldarchive.model.BackupManifestJson;
import dev.ishaanko.worldarchive.support.AtomicFiles;
import dev.ishaanko.worldarchive.support.Digests;
import dev.ishaanko.worldarchive.support.FileSystemSafety;
import dev.ishaanko.worldarchive.support.JsonFields;
import dev.ishaanko.worldarchive.support.PortablePath;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The file beside the private copy of a world exit backup from which the next start of the game can finish the backup.
 * It is empty until the copy is complete, and it is deleted before the copy, so a copy without one is not wanted any
 * more. Its name ends in how many starts have tried.
 */
public final class ExitRecord {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final int MAXIMUM_TRIES = 3;
    private static final String SUFFIX = ".exit-";
    private static final Gson GSON = new Gson();
    private static final JsonFields<IOException> FIELDS = new JsonFields<>(IOException::new);
    private final BackupId backupId;
    private final Path copy;
    private int tries;
    private boolean deleted;

    private ExitRecord(Path folder, BackupId backupId, int tries) {
        this.backupId = backupId;
        this.copy = folder.resolve(backupId.toString());
        this.tries = tries;
    }

    static ExitRecord begin(Path folder, BackupId backupId) throws IOException {
        ExitRecord record = new ExitRecord(folder, backupId, 0);
        Files.createFile(record.file(0));
        return record;
    }

    static List<ExitRecord> in(Path folder) throws IOException {
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        List<ExitRecord> records = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*" + SUFFIX + "[0-" + MAXIMUM_TRIES + "]")) {
            for (Path file : files) {
                String[] name = file.getFileName().toString().split(Pattern.quote(SUFFIX));
                records.add(new ExitRecord(folder, BackupId.parse(name[0]), Integer.parseInt(name[1])));
            }
        }
        return records;
    }

    private Path file(int afterTries) {
        return copy.resolveSibling(backupId + SUFFIX + afterTries);
    }

    public BackupId backupId() {
        return backupId;
    }

    /** Counted before the try, so a try that ends the game counts too. A rename also works on a full disk. */
    public synchronized boolean countTry() throws IOException {
        if (tries == MAXIMUM_TRIES) {
            return false;
        }
        AtomicFiles.replace(file(tries), file(tries + 1));
        tries++;
        return true;
    }

    /** Says that the copy is complete, unless a cancel came first. The backup goes on without a record if this fails. */
    synchronized void complete(CapturedBackup captured) {
        if (deleted) {
            return;
        }
        BackupManifest manifest = captured.capture().manifest();
        JsonObject encodedManifest = new JsonObject();
        BackupManifestJson.write(manifest, encodedManifest);
        JsonObject root = new JsonObject();
        root.add("manifest", encodedManifest);
        root.add("folders", GSON.toJsonTree(captured.folders()));
        root.add("inventory", FileWorldInventoryStore.encode(manifest.worldId(), captured.capture().inventory()));
        String json = GSON.toJson(root);
        try {
            AtomicFiles.writeUtf8(file(tries), sha256(json) + "\n" + json);
        } catch (IOException failure) {
            LOGGER.warn("The next start could not finish this world exit backup: {}", failure.toString());
        }
    }

    /** Empty when the copy was never complete or the record is damaged. The files of the copy are not read. */
    public Optional<BackupCapture> read() throws IOException {
        String[] parts = new String(Files.readAllBytes(file(tries)), StandardCharsets.UTF_8).split("\n", 2);
        if (parts.length != 2 || !sha256(parts[1]).equals(parts[0])) {
            return Optional.empty();
        }
        JsonObject root = FIELDS.parseObject(parts[1], "The exit record");
        for (String folder : FIELDS.requiredStrings(root, "folders")) {
            if (!Files.isDirectory(PortablePath.resolveInside(copy, folder), LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
        }
        BackupManifest manifest = BackupManifestJson.read(FIELDS.requiredObject(root, "manifest"), FIELDS);
        return Optional.of(new BackupCapture(copy, manifest, FileWorldInventoryStore.decode(
                manifest.worldId(), FIELDS.requiredObject(root, "inventory"))));
    }

    private static String sha256(String text) {
        return Digests.sha256(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
    }

    /** From here on no start finishes the backup. */
    synchronized void delete() {
        deleted = true;
        try {
            Files.deleteIfExists(file(tries));
        } catch (IOException inUse) {
            LOGGER.warn("The record of a world exit backup could not be deleted: {}", inUse.toString());
        }
    }

    public void deleteWithCopy() {
        delete();
        try {
            FileSystemSafety.deleteTree(copy);
        } catch (IOException inUse) {
            LOGGER.warn("The world copy of an exit backup stays until the next start: {}", inUse.toString());
        }
    }
}
