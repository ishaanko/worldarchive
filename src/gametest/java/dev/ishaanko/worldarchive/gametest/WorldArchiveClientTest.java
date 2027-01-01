package dev.ishaanko.worldarchive.gametest;

import static dev.ishaanko.worldarchive.gametest.Player.text;

import com.mojang.blaze3d.platform.InputConstants;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.WorldSelectionList;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.apache.commons.io.FileUtils;

/** One player's story through every WorldArchive screen. Each step uses the worlds and backups of the steps before. */
public final class WorldArchiveClientTest implements FabricClientGameTest {
    private static final String WORLD = "Backed Up World";
    private static final String RESTORED = "Restored World";
    private static final String LABEL = "With the diamond block";
    private static final BlockPos MARKER = new BlockPos(2, -60, 2);
    private static final int LARGE_FILE_MEGABYTES = 200;
    private ClientGameTestContext game;
    private Player player;
    private ScreenCheck screens;

    @Override
    public void runTest(ClientGameTestContext context) {
        game = context;
        player = new Player(game);
        screens = new ScreenCheck(game);
        try {
            openFromModMenu();
            openTheEmptyLists();
            backUpAnOpenWorld();
            restoreAndPlay();
            leaveTheRestoredWorld();
            useTheWorldListAndEditWorld();
            restoreToTheWorldList();
            changeSettings();
            syncDeleteAndImport();
            cleanUp();
            cancelAWorldExitBackup();
            screens.requireEveryScreenSeenAndFitting();
        } catch (AssertionError | RuntimeException failure) {
            game.takeScreenshot("failure");
            throw failure;
        }
    }

    private void openFromModMenu() {
        player.click(text("modmenu.title"));
        player.clickListEntry("WorldArchive");
        player.click(text("modmenu.configure"));
        player.waitForTitle(text("screen.worldarchive.worlds.title"));
        backToTitle();
    }

    private void openTheEmptyLists() {
        screens.look("title");
        player.click(text("screen.worldarchive.backups_button"));
        player.waitForText(text("screen.worldarchive.worlds.empty"));
        screens.look("worlds-empty");
        player.click(text("screen.worldarchive.worlds.done"));
        player.waitFor("the title screen", minecraft -> minecraft.gui.screen() instanceof TitleScreen);
    }

    private void backUpAnOpenWorld() {
        TestSingleplayerContext world = createWorld(WORLD);
        world.getServer().runCommand("setblock 2 -60 2 minecraft:diamond_block");
        waitForMarker(true);
        pause();
        screens.look("pause");
        player.click(text("screen.worldarchive.backups_button"));
        player.waitForText(text("screen.worldarchive.browser.empty"));
        screens.look("browser-empty");
        player.click(text("screen.worldarchive.browser.action.create"));
        player.waitForTitle(text("screen.worldarchive.create.title"));
        player.fill(0, LABEL);
        screens.look("create");
        player.click(text("screen.worldarchive.create.create"));
        player.waitForText("Backup completed");
        screens.look("backup-done");
        player.click(text("gui.done"));
        player.waitForText(text("screen.worldarchive.row.saved_git_and_zip"));
        selectBackup(LABEL);
        screens.look("browser");
        player.click(text("screen.worldarchive.browser.action.verify"));
        player.waitForText("Backup verified");
        player.waitForText("GIT: verified");
        player.waitForText("ZIP: verified");
        player.click(text("gui.done"));
        player.click(text("gui.done"));
        player.click(text("menu.returnToGame"));
        world.getServer().runCommand("setblock 2 -60 2 minecraft:air");
        waitForMarker(false);
    }

    private void restoreAndPlay() {
        pause();
        player.click(text("screen.worldarchive.backups_button"));
        selectBackup(LABEL);
        player.click(text("screen.worldarchive.browser.action.restore"));
        player.waitForTitle(text("screen.worldarchive.restore.title"));
        screens.look("restore");
        player.fill(0, RESTORED);
        player.click(text("screen.worldarchive.restore.restore_and_play"));
        player.waitForTitle(text("screen.worldarchive.restore.confirm_title"));
        screens.look("restore-confirmation");
        player.click(text("screen.worldarchive.restore.restore"));
        // The backup of the world that this leaves. A new backup of that world would have to wait for it.
        waitForToast(text("screen.worldarchive.notice.exit_done"));
        player.waitFor("the restored world", minecraft -> minecraft.level != null && minecraft.gui.screen() == null
                && minecraft.getSingleplayerServer() != null
                && minecraft.getSingleplayerServer().getWorldData().getLevelName().equals(RESTORED));
        waitForMarker(true);
        game.takeScreenshot("restored-world");
    }

    private void leaveTheRestoredWorld() {
        leaveWorld();
        waitForToast(text("screen.worldarchive.notice.exit_done"));
        game.takeScreenshot("exit-backup-done");
        openBrowserFromWorldList(RESTORED);
        waitForBackups(1);
        player.waitForText(text("screen.worldarchive.row.trigger_world_exit"));
        player.click(text("gui.done"));
    }

    private void useTheWorldListAndEditWorld() {
        selectWorld(WORLD);
        screens.look("select-world");
        player.click(text("selectWorld.edit"));
        player.waitForTitle(text("selectWorld.edit.title"));
        screens.look("edit-world");
        player.click(text("screen.worldarchive.edit_world.make_backup"));
        player.click(text("screen.worldarchive.create.create"));
        player.waitForText("Backup completed");
        player.click(text("gui.done"));
        player.click(text("screen.worldarchive.edit_world.backups"));
        waitForBackups(3);
        player.click(text("gui.done"));
        player.click(text("gui.cancel"));
    }

    private void restoreToTheWorldList() {
        openBrowserFromWorldList(WORLD);
        selectBackup(LABEL);
        player.click(text("screen.worldarchive.browser.action.restore"));
        player.fill(0, "Second Restore");
        player.click(text("screen.worldarchive.restore.restore"));
        player.waitForTitle(text("screen.worldarchive.restore.confirm_title"));
        player.click(text("screen.worldarchive.restore.restore"));
        player.waitFor("the restored world to be selected in the world list", minecraft -> Player.widgets(minecraft)
                .filter(WorldSelectionList.class::isInstance)
                .flatMap(list -> ((WorldSelectionList) list).getSelectedOpt().stream())
                .anyMatch(entry -> entry instanceof WorldSelectionList.WorldListEntry world
                        && world.getLevelName().equals("Second Restore")));
        player.click(text("gui.back"));
        player.waitFor("the title screen", minecraft -> minecraft.gui.screen() instanceof TitleScreen);
    }

    private void changeSettings() {
        Path remote = gameFolder().resolve("remote.git");
        run("git", "init", "--bare", "--quiet", remote.toString());
        player.click(text("screen.worldarchive.backups_button"));
        player.waitForText(WORLD);
        screens.look("worlds");
        player.click(text("screen.worldarchive.worlds.settings"));
        player.waitForTitle(text("screen.worldarchive.settings.title"));
        player.waitForText(text("screen.worldarchive.settings.git_enabled"));
        screens.look("settings-git");
        player.click(text("screen.worldarchive.settings.tab.zip"));
        screens.look("settings-zip");
        lookAtTheSectionsOfATinyWindow();
        player.click(text("screen.worldarchive.settings.tab.worlds"));
        player.clickContaining(WORLD);
        player.fill(0, remote.toString());
        screens.look("settings-worlds");
        player.click(text("screen.worldarchive.settings.save"));
        player.waitForTitle(text("screen.worldarchive.worlds.title"));
    }

    private void lookAtTheSectionsOfATinyWindow() {
        screens.resize(ScreenCheck.Size.TINY);
        player.click(text("screen.worldarchive.settings.timing"));
        screens.lookOnce("settings-zip-timing-tiny");
        player.click(text("screen.worldarchive.settings.tab.git"));
        player.click(text("screen.worldarchive.settings.more"));
        screens.lookOnce("settings-git-remote-tiny");
        player.click(text("screen.worldarchive.settings.timing"));
        screens.lookOnce("settings-git-timing-tiny");
        screens.resize(ScreenCheck.Size.NORMAL);
    }

    private void syncDeleteAndImport() {
        player.clickContaining(WORLD);
        player.click(text("screen.worldarchive.browser.select_all"));
        player.click(text("screen.worldarchive.browser.action.sync_count", 3));
        player.waitForText(text("screen.worldarchive.operation.sync_batch_done_many", 3));
        player.click(text("gui.done"));
        player.waitForText(text("screen.worldarchive.row.remote_synced"));

        Path copy = gameFolder().resolve("copy-of-remote.git");
        try {
            FileUtils.copyDirectory(gameFolder().resolve("remote.git").toFile(), copy.toFile());
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        selectBackup(LABEL);
        player.click(text("screen.worldarchive.browser.action.delete"));
        player.waitForTitle(text("screen.worldarchive.delete.title_one"));
        screens.look("delete-confirmation");
        player.click(text("screen.worldarchive.browser.action.delete"));
        player.waitForText(text("screen.worldarchive.operation.delete_done_one"));
        player.click(text("gui.done"));
        player.waitForText(text("screen.worldarchive.browser.no_match"));
        player.fill(0, "");
        waitForBackups(2);
        player.click(text("gui.done"));

        player.click(text("screen.worldarchive.worlds.import"));
        player.waitForTitle(text("screen.worldarchive.import.title"));
        screens.look("import");
        player.fill(0, copy.toString());
        player.click(text("screen.worldarchive.import.find_in_repository"));
        player.waitForCount(1, text("screen.worldarchive.import.disposition.add"));
        screens.look("import-preview");
        player.click(text("screen.worldarchive.import.import_selected"));
        player.waitForText("Recovered 1 backup");
        screens.look("import-done");
        player.click(text("gui.back"));
        player.click(text("gui.back"));
        player.clickContaining(WORLD);
        waitForBackups(3);
    }

    private void cleanUp() {
        player.click(text("screen.worldarchive.browser.action.storage"));
        player.waitForText(text("screen.worldarchive.storage.up_to_date"));
        player.fill(0, "0.0001");
        // Keep none for its day, week or month, or the result would depend on the date.
        player.fill(1, "0");
        player.fill(2, "0");
        player.fill(3, "0");
        player.click(text("screen.worldarchive.storage.save"));
        player.waitForText(text("screen.worldarchive.storage.limit_reached"));
        screens.look("storage");
        player.click(text("screen.worldarchive.storage.review"));
        player.waitForTitle(text("screen.worldarchive.cleanup.review_title"));
        screens.look("cleanup-preview");
        player.click(text("gui.continue"));
        player.waitForTitle(text("screen.worldarchive.cleanup.confirm_title"));
        player.clickContaining(text("screen.worldarchive.cleanup.reviewed"));
        screens.look("cleanup-confirmation");
        player.click(text("screen.worldarchive.cleanup.delete_one"));
        player.waitForTitle(text("screen.worldarchive.cleanup.result_title"));
        screens.look("cleanup-result");
        player.click(text("screen.worldarchive.cleanup.back_to", WORLD));
        player.click(text("gui.back"));
        // The world exit backup has no copy left on this computer, but it stays listed for its copy on the remote.
        player.waitForText(text("screen.worldarchive.row.saved_git") + " |");
        waitForBackups(3);
        screens.look("browser-after-cleanup");
        player.click(text("gui.done"));
        player.click(text("screen.worldarchive.worlds.done"));
    }

    // The large file keeps the backup busy long enough to press Cancel.
    private void cancelAWorldExitBackup() {
        Path world = createWorld("Large World").getWorldSave().getSaveDirectory();
        byte[] noise = new byte[1 << 20];
        new Random(1).nextBytes(noise);
        try (OutputStream file = Files.newOutputStream(world.resolve("large.bin"))) {
            for (int megabyte = 0; megabyte < LARGE_FILE_MEGABYTES; megabyte++) {
                noise[megabyte]++;
                file.write(noise);
            }
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        leaveWorld();
        player.waitFor("Cancel on the message of the world exit backup",
                minecraft -> Toasts.cancelButton(minecraft).isPresent());
        game.takeScreenshot("exit-backup-running");
        player.clickAt(game.computeOnClient(minecraft -> Toasts.cancelButton(minecraft).orElseThrow()));
        waitForToast(text("screen.worldarchive.notice.exit_cancelled"));
        game.takeScreenshot("exit-backup-cancelled");
        openBrowserFromWorldList("Large World");
        player.waitForText(text("screen.worldarchive.browser.empty"));
        backToTitle();
    }

    private TestSingleplayerContext createWorld(String name) {
        return game.worldBuilder().adjustSettings(settings -> settings.setName(name)).create();
    }

    private void pause() {
        player.press(InputConstants.KEY_ESCAPE);
        player.waitForTitle(text("menu.game"));
    }

    // What Save and Quit does. A click of the test framework runs where the game cannot wait for the server to stop.
    private void leaveWorld() {
        pause();
        game.runOnClient(minecraft -> minecraft.schedule(
                () -> minecraft.disconnectFromWorld(ClientLevel.DEFAULT_QUIT_MESSAGE)));
        player.waitFor("the title screen", minecraft -> minecraft.gui.screen() instanceof TitleScreen
                && minecraft.getSingleplayerServer() == null);
    }

    private void backToTitle() {
        for (int screen = 0; screen < 5 && !onTitle(); screen++) {
            player.press(InputConstants.KEY_ESCAPE);
        }
        player.waitFor("the title screen", minecraft -> minecraft.gui.screen() instanceof TitleScreen);
    }

    private boolean onTitle() {
        return game.computeOnClient(minecraft -> minecraft.gui.screen() instanceof TitleScreen);
    }

    private void waitForToast(String text) {
        player.waitFor("the message \"" + text + "\"",
                minecraft -> Toasts.texts(minecraft).stream().anyMatch(shown -> shown.contains(text)));
    }

    private void waitForMarker(boolean there) {
        player.waitFor("the marker block " + (there ? "to be there" : "to be gone"), minecraft ->
                minecraft.level != null
                        && minecraft.level.getBlockState(MARKER).is(Blocks.DIAMOND_BLOCK) == there);
    }

    private void openBrowserFromWorldList(String world) {
        selectWorld(world);
        player.click(text("screen.worldarchive.select_world.backups"));
        player.waitForTitle(text("screen.worldarchive.browser.title"));
    }

    private void selectWorld(String name) {
        if (onTitle()) {
            player.click(text("menu.singleplayer"));
        }
        player.waitFor("the world " + name, minecraft -> worldEntry(minecraft, name) != null);
        player.clickAt(game.computeOnClient(minecraft -> Player.centerOf(worldEntry(minecraft, name))));
    }

    private static WorldSelectionList.WorldListEntry worldEntry(Minecraft minecraft, String name) {
        return Player.widgets(minecraft)
                .filter(WorldSelectionList.class::isInstance)
                .flatMap(list -> ((WorldSelectionList) list).children().stream())
                .filter(WorldSelectionList.WorldListEntry.class::isInstance)
                .map(WorldSelectionList.WorldListEntry.class::cast)
                .filter(entry -> entry.getLevelName().equals(name))
                .findFirst()
                .orElse(null);
    }

    /** Selects the only backup that the filter leaves. */
    private void selectBackup(String filter) {
        player.fill(0, filter);
        player.clickContaining(filter);
        player.waitForText(text("screen.worldarchive.browser.page_selected", 1, 1, 1, 1));
    }

    private void waitForBackups(int count) {
        player.waitForText(text("screen.worldarchive.browser.page", 1, (count + 1) / 2, count == 1
                ? text("screen.worldarchive.worlds.one_backup")
                : text("screen.worldarchive.worlds.backups", count)));
    }

    private static Path gameFolder() {
        return FabricLoader.getInstance().getGameDir().toAbsolutePath();
    }

    private static void run(String... command) {
        try {
            int exit = new ProcessBuilder(command).inheritIO().start().waitFor();
            if (exit != 0) {
                throw new AssertionError(String.join(" ", command) + " ended with " + exit);
            }
        } catch (IOException | InterruptedException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
