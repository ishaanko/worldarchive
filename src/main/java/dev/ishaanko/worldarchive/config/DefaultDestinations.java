package dev.ishaanko.worldarchive.config;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

// Never stored in the settings, so a copied or moved game folder uses its own folders.
public final class DefaultDestinations {
    private final Path gitRepository;
    private final Path zipFolder;

    public DefaultDestinations(Path storageRoot) {
        Path root = storageRoot.toAbsolutePath().normalize();
        this.gitRepository = root.resolve("git");
        this.zipFolder = root.resolve("archives");
    }

    public WorldArchiveConfig resolve(WorldArchiveConfig config) {
        GitDestinationConfig git = config.git();
        ZipDestinationConfig zip = config.zip();
        return config
                .withGit(git.withRepository(git.repository().or(() -> Optional.of(gitRepository))))
                .withZip(zip.withDestination(zip.destination().or(() -> Optional.of(zipFolder))));
    }

    public FolderOrigin origin(Path folder) throws IOException {
        Path canonical = PathSafety.canonicalize(folder);
        boolean isDefault = canonical.equals(PathSafety.canonicalize(gitRepository))
                || canonical.equals(PathSafety.canonicalize(zipFolder));
        return isDefault ? FolderOrigin.DEFAULT : FolderOrigin.CHOSEN;
    }

    public WorldArchiveConfig withoutDefaults(WorldArchiveConfig config) throws IOException {
        GitDestinationConfig git = config.git();
        ZipDestinationConfig zip = config.zip();
        return config
                .withGit(git.withRepository(unlessDefault(git.repository(), gitRepository)))
                .withZip(zip.withDestination(unlessDefault(zip.destination(), zipFolder)));
    }

    private static Optional<Path> unlessDefault(Optional<Path> configured, Path defaultFolder) throws IOException {
        if (configured.isPresent()
                && PathSafety.canonicalize(configured.get()).equals(PathSafety.canonicalize(defaultFolder))) {
            return Optional.empty();
        }
        return configured;
    }
}
