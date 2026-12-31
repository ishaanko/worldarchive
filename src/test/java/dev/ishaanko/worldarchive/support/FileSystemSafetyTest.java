package dev.ishaanko.worldarchive.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class FileSystemSafetyTest {
    @TempDir
    Path temporaryDirectory;

    /** Only macOS deletes on exFAT by the Unicode form that a name was made with, so the test needs a real drive. */
    @Test
    @EnabledOnOs(OS.MAC)
    void aTreeWithAccentsIsDeletedFromAnExFatDrive() throws Exception {
        String image = temporaryDirectory.resolve("drive.dmg").toString();
        Path drive = Files.createDirectory(temporaryDirectory.resolve("drive"));
        run("hdiutil", "create", "-quiet", "-size", "20m", "-fs", "ExFAT", "-volname", "ACCENTS", image);
        run("hdiutil", "attach", "-quiet", "-nobrowse", "-mountpoint", drive.toString(), image);
        try {
            for (String name : List.of("caf\u00e9", "cafe\u0301")) {
                Path tree = Files.createDirectory(drive.resolve("tree"));
                Files.writeString(Files.createDirectory(tree.resolve(name)).resolve(name + ".txt"), "file");

                FileSystemSafety.deleteTree(tree);

                assertTrue(Files.notExists(tree));
            }
        } finally {
            run("hdiutil", "detach", "-quiet", "-force", drive.toString());
        }
    }

    private static void run(String... command) throws Exception {
        assertEquals(0, new ProcessBuilder(command).inheritIO().start().waitFor(), String.join(" ", command));
    }
}
