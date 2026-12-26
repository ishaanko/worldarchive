package dev.ishaanko.worldarchive.e2e;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * A credential helper that Git starts as its own program, and that does what Git Credential Manager does. Its folder
 * holds the {@code saved} sign-in, the {@code answer} that the player will give, and one line with the process ID for
 * each of the {@code windows} that it opened.
 */
public final class FakeCredentialManager {
    static final String CLOSE = "close";
    static final String WAIT = "wait";

    private FakeCredentialManager() {
    }

    /** The value for {@code credential.helper}. It needs no class but this one, so the command line stays short. */
    static String command(Path folder) throws Exception {
        Path classes = Path.of(FakeCredentialManager.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return "!'" + Path.of(System.getProperty("java.home"), "bin", "java") + "' -cp '" + classes + "' "
                + FakeCredentialManager.class.getName() + " '" + folder + "'";
    }

    static List<Long> windows(Path folder) throws IOException {
        Path windows = folder.resolve("windows");
        return Files.exists(windows) ? Files.readAllLines(windows).stream().map(Long::valueOf).toList() : List.of();
    }

    public static void main(String[] arguments) throws Exception {
        Path folder = Path.of(arguments[0]);
        Path saved = folder.resolve("saved");
        String request = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
        switch (arguments[1]) {
            case "get" -> System.out.print(Files.exists(saved) ? Files.readString(saved) : askPlayer(folder));
            case "store" -> Files.write(saved, request.lines()
                    .filter(line -> line.startsWith("username=") || line.startsWith("password=")).toList());
            case "erase" -> Files.deleteIfExists(saved);
            default -> {
            }
        }
    }

    private static String askPlayer(Path folder) throws Exception {
        if ("Never".equalsIgnoreCase(System.getenv("GCM_INTERACTIVE"))) {
            System.err.println("fatal: Cannot prompt because user interactivity has been disabled.");
            System.exit(1);
        }
        Files.writeString(folder.resolve("windows"), ProcessHandle.current().pid() + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        String answer = Files.readString(folder.resolve("answer"));
        if (answer.equals(WAIT)) {
            Thread.sleep(60_000);
        }
        if (answer.equals(CLOSE)) {
            System.err.println("fatal: User cancelled dialog.");
            System.exit(1);
        }
        String[] account = answer.split(":");
        return "username=" + account[0] + "\npassword=" + account[1] + "\n";
    }
}
