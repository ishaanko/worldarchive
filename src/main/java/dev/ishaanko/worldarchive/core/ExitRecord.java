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
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The file beside the private copy of a world exit backup that lets a later start of the game finish the backup. It is
 * empty until the copy is complete. It is deleted before the copy, so a copy without one is not wanted any more. Its
 * name ends in how many starts have tried, and in whether the backup list named the backup before, because a rename
 * also works on a full disk.
 */
public final class ExitRecord {
    private static final Logger LOGGER = LoggerFactory.getLogger("WorldArchive");
    private static final int MAXIMUM_TRIES = 3;
    private static final int MAXIMUM_BYTES = 256 * 1_024 * 1_024;
    private static final Pattern NAME = Pattern.compile("([0-9a-f-]{36})\\.exit-([0-" + MAXIMUM_TRIES + "])(-listed)?");
    private static final Gson GSON = new Gson();
    private static final JsonFields<IOException> FIELDS = new JsonFields<>(IOException::new);
    private final BackupId backupId;
    private volatile Path file;
    private volatile int tries;
    private volatile boolean listed;
    private volatile boolean complete;

    private ExitRecord(Path file, BackupId backupId, int tries, boolean listed) {
        this.file = file;
        this.backupId = backupId;
        this.tries = tries;
        this.listed = listed;
    }

    static ExitRecord begin(Path copy, BackupId backupId) throws IOException {
        return new ExitRecord(Files.createFile(file(copy, 0, false)), backupId, 0, false);
    }

    static List<ExitRecord> in(Path folder) throws IOException {
        List<ExitRecord> records = new ArrayList<>();
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            return records;
        }
        try (Stream<Path> files = Files.list(folder)) {
            for (Path file : files.toList()) {
                Matcher name = NAME.matcher(file.getFileName().toString());
                if (name.matches()) {
                    records.add(new ExitRecord(file, BackupId.parse(name.group(1)),
                            Integer.parseInt(name.group(2)), name.group(3) != null));
                }
            }
        }
        return records;
    }

    private static Path file(Path copy, int tries, boolean listed) {
        return copy.resolveSibling(copy.getFileName() + ".exit-" + tries + (listed ? "-listed" : ""));
    }

    public BackupId backupId() {
        return backupId;
    }

    /** False when the last game made it, or when no later game got as far as the first try. */
    public boolean tried() {
        return tries > 0;
    }

    public boolean mayTryAgain() {
        return tries < MAXIMUM_TRIES;
    }

    /** Counted before the try, so a try that ends the game counts too. */
    public void countTry() throws IOException {
        rename(tries + 1, listed);
    }

    /** Once listed, a backup that the list no longer names was deleted by the player, and no start may finish it. */
    public void markListed() throws IOException {
        if (!listed) {
            rename(tries, true);
        }
    }

    public boolean wasListed() {
        return listed;
    }

    private void rename(int newTries, boolean newListed) throws IOException {
        Path renamed = file(copy(), newTries, newListed);
        Files.move(file, renamed);
        file = renamed;
        tries = newTries;
        listed = newListed;
    }

    boolean isComplete() {
        return complete;
    }

    Path copy() {
        return file.resolveSibling(backupId.toString());
    }

    private Path prepared() {
        return copy().resolveSibling(backupId + ".prepared");
    }

    /** Writes what {@link #complete} then puts in place at once. */
    void prepare(BackupManifest manifest, Collection<String> folders, WorldInventory inventory) {
        JsonObject root = new JsonObject();
        JsonObject encodedManifest = new JsonObject();
        BackupManifestJson.write(manifest, encodedManifest);
        root.add("manifest", encodedManifest);
        root.add("folders", GSON.toJsonTree(folders));
        root.add("inventory", FileWorldInventoryStore.encode(manifest.worldId(), inventory));
        String json = GSON.toJson(root);
        String digest = Digests.sha256(ByteBuffer.wrap(json.getBytes(StandardCharsets.UTF_8)));
        try {
            AtomicFiles.writeUtf8(prepared(), digest + "\n" + json, MAXIMUM_BYTES);
        } catch (IOException failure) {
            LOGGER.warn("A later start could not finish this world exit backup: {}", failure.toString());
        }
    }

    /** The backup goes on when this fails: then a game that stops now makes no backup, as before. */
    void complete() {
        try {
            AtomicFiles.replace(prepared(), file);
            complete = true;
        } catch (IOException failure) {
            LOGGER.warn("A later start could not finish this world exit backup: {}", failure.toString());
        }
    }

    /** Empty when the copy was never complete or the record is damaged. The files of the copy are not read. */
    public Optional<BackupCapture> read() throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        int digestLength = 0;
        while (digestLength < bytes.length && bytes[digestLength] != '\n') {
            digestLength++;
        }
        String digest = new String(bytes, 0, digestLength, StandardCharsets.UTF_8);
        int start = Math.min(digestLength + 1, bytes.length);
        ByteBuffer json = ByteBuffer.wrap(bytes, start, bytes.length - start);
        if (!Digests.sha256(json).equals(digest)) {
            return Optional.empty();
        }
        JsonObject root = FIELDS.parseObject(StandardCharsets.UTF_8.decode(json).toString(), "The exit record");
        BackupManifest manifest = BackupManifestJson.read(FIELDS.requiredObject(root, "manifest"), FIELDS);
        for (String folder : FIELDS.requiredStrings(root, "folders")) {
            if (!Files.isDirectory(PortablePath.resolveInside(copy(), folder), LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
        }
        WorldInventory inventory = FileWorldInventoryStore.decode(
                manifest.worldId(), FIELDS.requiredObject(root, "inventory"));
        complete = true;
        return Optional.of(new BackupCapture(copy(), manifest, inventory));
    }

    /** From here on no start finishes the backup. */
    void delete() throws IOException {
        Files.deleteIfExists(file);
    }

    public void discard() throws IOException {
        try {
            delete();
            Files.deleteIfExists(prepared());
        } finally {
            FileSystemSafety.deleteTree(copy());
        }
    }
}
