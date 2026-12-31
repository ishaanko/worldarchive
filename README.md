# WorldArchive

WorldArchive is a Fabric client mod that backs up your single-player Minecraft
worlds, as incremental Git snapshots, standalone ZIP archives, or both. A
restore always creates a new world, so your original world is never touched.

## Features

- Backups on demand, on world exit, or on a schedule
- One Git repository per world, with an optional remote to push to
- ZIP archives with SHA-256 checksums, fine to keep in OneDrive or Google Drive
- Labels, verification, and a storage screen that forecasts disk use
- Guided cleanup with a preview; labeled backups are always kept
- Import of Git repositories and ZIP folders after a reinstall or a move
- The Edit World screen's backup buttons use WorldArchive instead of vanilla's

WorldArchive never deletes a backup on its own. You review and confirm every
cleanup.

## Requirements

- Minecraft 26.4.1
- Fabric Loader 0.20.0 or newer
- Fabric API 0.170.0 or newer
- Java 25
- Mod Menu (optional)
- Git 2.29 or newer and Git LFS, for Git backups only (on Windows and Linux, on
  `PATH`)
- Git LFS 3.8.0 or newer if your Git server has the "pure SSH" protocol for Git
  LFS turned on, as some self-hosted GitLab and Gitea servers do. With an older
  version, each import from such a server adds only one more backup

Without Git or Git LFS, the Git destination turns off and ZIP backups still
work. Restart the game after you install them.

### Git on macOS

Apple's Git, which comes with Xcode and its Command Line Tools, does not include
Git LFS. Install [Homebrew](https://brew.sh), then run this in the Terminal app:

```
brew install git git-lfs
```

If you want to keep Apple's Git, `brew install git-lfs` is enough. Git and Git
LFS from MacPorts and from the [Git LFS installer](https://git-lfs.com) work too.
You do not have to change `PATH`: WorldArchive looks in the folders these use.

## Quick start

1. Install Fabric Loader and Fabric API.
2. Put the WorldArchive JAR in your `mods` folder.
3. Click the **World Backups** icon on the title screen, or select a world in
   **Singleplayer** and click **Backups**.

From there you can back up, restore, verify, sync, import, and delete. Open
**Settings** from the backup browser to pick destinations and triggers.

## Triggers

| Trigger | Default | What it does |
| --- | --- | --- |
| Manual | On | Backs up when you click. |
| World exit | On | Backs up after the world saves and closes. If Minecraft closes too early, its next start finishes the backup when the world was already copied. |
| Scheduled | Off | Backs up every 30 minutes while you play, and skips a world that has not run since its last backup. |

Git and ZIP have their own trigger settings, and you can pause single worlds.

## Git remotes

To sync a world to GitHub or another server, create an empty repository there,
open the **Worlds** settings tab, select the world, and paste the clone address
into **Git remote**. These forms work:

- `https://host/path/world.git`
- `ssh://user@host/path/world.git` (a port such as `host:2222` is fine)
- `user@host:path/world.git`
- `file:///path/to/world.git`, or a local path like `D:\Backups\world.git`

The address can't hold a password or token. Git signs in with its credential
helper or your SSH key, and WorldArchive never stores credentials. A failed
push leaves the backup marked **Remote sync pending** until you retry. Point at
the backup in the list to read why, or choose **Sync** for the next step too.

### Sign in to the remote

An upload to an `https://` address needs a sign-in. Select a backup and choose
**Sync**: Git for Windows, or any Git with [Git Credential
Manager](https://github.com/git-ecosystem/git-credential-manager), then opens
its sign-in window and keeps the answer. The window can be behind the game. You
have about five minutes, and one Sync opens it only once. Uploads that start on
their own, for example after a backup, never open it.

If no window opens, run this line in a terminal (on Windows, in Command Prompt or
PowerShell), with your server in place of `github.com`:

```
echo url=https://github.com/ | git credential fill | git credential approve
```

Where Git has no window, it asks in the terminal; GitHub then wants a personal
access token as the password. The token needs write access to the repository:
`repo` for a classic token, or **Contents: Read and write** for a fine-grained
one.

If Git still cannot sign in, or the server refuses the sign-in:

- **macOS:** neither Apple's Git nor Homebrew's opens a window, so run the line in
  the Terminal app. Git keeps the answer in your keychain. If macOS then asks
  whether `git-credential-osxkeychain` may use it, enter the password of your Mac
  and choose **Always Allow**. It asks when the Git in Terminal is not the one that
  WorldArchive uses.
- **Linux:** Git forgets the answer without a credential helper. Set one up
  first, such as Git Credential Manager, and choose **Sync** or run the line
  again.
- **Two accounts on one server:** name the one to use, with
  `git config --global credential.https://github.com.username YOUR-NAME`.
- **GitHub CLI:** if `gh` keeps the sign-in for Git, run `gh auth login`.
- **Azure DevOps:** run `git ls-remote` with your repository's address instead.

### When backups upload

Backups upload as they are made. To upload less often, set **Upload to remote**
on the Git settings tab to **Once a day** or **Only with Sync**; **Sync** then
uploads the backups you select. This matters on GitHub, which keeps every Git
LFS file you ever uploaded until you delete the repository, and whose free plan
holds 10 GiB of them.

## What Delete, cleanup, and restore touch

- **Delete** removes every copy of a backup: the ZIP, the local Git copy, and
  the copy on the remote. If the remote refuses, the Git copies stay and the
  delete reports a failure. If a copy is not in the backup folder, the delete says
  so and only takes it off the list.
- **Cleanup** frees space on this computer only. It never deletes anything from
  the remote and never deletes a labeled backup. When a backup stays only on the
  remote, cleanup first checks that copy: it sends large files that are missing
  there and downloads those that are not on this computer. If the check fails,
  nothing of that backup is deleted.
- **Restore** copies a backup into a new world. It warns when the backup comes
  from a different Minecraft version, but never blocks. A ZIP restore is byte
  for byte. A Git restore has every chunk, but the unused space inside region
  files is not kept.

## Where files live

Paths are relative to the Minecraft instance folder, usually `.minecraft`.

| What | Path |
| --- | --- |
| Settings | `config/worldarchive.json` |
| Git repositories | `worldarchive/git/<world-id>.git` |
| ZIP archives | `worldarchive/archives/<world-id>/` |
| Backup catalog | `worldarchive/catalog.json` |
| World identity | `saves/<world>/.worldarchive/world.json` |

Keep your Git and ZIP folders outside your world folders, and don't point two
computers at the same Git folder at once.

If you move a backup folder, or its drive gets another letter, choose the new
place in the settings. WorldArchive accepts it when it holds all the backups in
your list.

## Build

Install Java 25 and Git, then run `./gradlew build` (or `.\gradlew.bat build`
on Windows). The JAR lands in `build/libs/`.

## License

Copyright 2026 Ishaan Kothari. Licensed under the
[Apache License 2.0](LICENSE).

## Contributing

Bug reports and small pull requests are welcome. Read
[CONTRIBUTING.md](CONTRIBUTING.md) first, and open a discussion before a
larger change.
