# Changelog

## Unreleased

### Fixed

- On a very busy Linux computer or Mac, cancelling a Git backup or an upload could still leave a Git process
  running in the background.

## 0.7.1 (2027-01-01)

This version fixes problems on macOS and smaller mistakes on every system. The most important fixes:

- On a Mac, backups of worlds on exFAT and FAT drives work again on macOS 26, and no longer mix
  different moments on macOS 15.
- Cancelling a backup really stops it, and no longer leaves a Git process running.
- A very small storage limit no longer turns itself off when you save the Storage screen again.

### Fixed

- Cancelling a backup while the game was still saving the world could be ignored on a busy computer, so
  the backup was made and listed anyway.
- Cancelling a Git backup or an upload just as it started could leave a Git process running in the
  background.
- On a Mac without Apple's developer tools, WorldArchive no longer makes macOS ask to install them.
- When Git or Git LFS is missing on a Mac, the backup list and the settings say how to install it
  there. Apple's Git comes without Git LFS, so many Macs need this for Git backups.
- When Git is too old, the message says so instead of that Git is missing.
- Importing ZIP backups from an exFAT or network drive that a Mac used no longer reports the hidden
  `._` files, which macOS keeps beside each archive, as files that are not backups.
- After a restore from Select World, Back led to the older world list first. It now leads to the title
  screen.
- On the Storage screen, the text about how many backups to keep no longer overlaps the line below it.
  This showed at the size in which Minecraft opens its window.
- A storage limit below 0.005 GiB was shown as 0, and saving the Storage screen again then turned the
  limit off. Other limits were shown with two decimals, and saving again rounded them to that.
- On macOS, the import screen no longer says that a ZIP backup on an exFAT, FAT or HFS+ drive differs
  from the listed one because its world or label has an accent.
- Importing from a Git repository no longer says that a backup differs from the listed one when both
  are the same snapshot.
- After the window or the GUI scale changed, the upper buttons of Select World moved apart, and in a
  small window Create New World was partly outside. They now stay together.
- In a small window, the cleanup warning, the Import Selected button and several other texts were cut
  off. They now fit.
- The backup list says "1 backup" instead of "1 backups", and the Storage screen no longer says that
  a limit is both reached and near.
- On macOS, unfinished restores and unfinished ZIP files with an accent in a name no longer stay
  behind on an exFAT drive.
- On macOS 26, a world on an exFAT or FAT drive can be backed up again when macOS keeps `._` files
  beside its files. Every backup of such a world failed with "This file or folder does not exist".
- On macOS 15, a backup of an open world on an exFAT or FAT drive could mix chunks from slightly
  different moments. The game now pauses for up to a second at the start of such a backup.

## 0.7.0 (2026-12-31)

This version fixes several ways a backup could be wrong or be lost, so please update. The most
important fixes:

- Cleanup checks the copy of a backup that stays before it deletes the others.
- A Git backup is marked as synced only when every large file arrived on the remote.
- A backup of an open world holds the world as of one save, so a restore no longer loses or
  doubles items that were moved during the backup.
- The first upload to a repository that already has other content leaves its `main` branch alone.

**If you use a Git remote, choose Sync once on your older backups after you update.** An earlier
version could mark a backup as synced although the remote had refused one of its large files, and
that mark stays until you sync the backup again.

### Added

- When a Git remote needs a sign-in, **Sync** now lets Git open its sign-in window and then uploads
  the backups. This works where Git has Git Credential Manager, as Git for Windows does. The window
  opens at most once per Sync, and only for Sync: an upload after a backup never opens it.

### Changed

- The first Git backup of a large world is faster. On a 3.3 GB world it took 6.5 seconds instead
  of 11.1 on a computer with 16 logical processors. With fewer processors the gain is smaller.
- Uploading the next Git backup of a large world to a distant remote usually takes less time,
  because WorldArchive asks the remote about its files in four parts at once.
- Sync of many waiting backups is several times faster, because WorldArchive uploads up to ten of
  them together and asks the remote about the files they share only once. When the remote stops
  answering, Sync gives up after a few waits instead of waiting for every backup.
- After many Git backups were deleted, the Storage screen, the review marks in the world list, and
  later deletes and cleanups no longer read the empty folders that the deleted backups left behind.
  They are removed the next time a Git backup is deleted from this computer. This helps most on a
  hard disk.
- With Git backups of many worlds, the backup list is brought up to date sooner after the game
  starts, because several worlds are read at once.
- The world list marks worlds that are near or over their storage limit without starting Git or
  reading the backup list again for each world. With many worlds that have a limit, the marks
  appear much sooner. A world near or over its limit is now also marked when Git cannot read its
  backups.
- ZIP backups pack region files with much less processor time. Archives of a typical world are
  about 0.7% larger.
- The Storage screen finds backups in the old Git format with far fewer Git processes: 2 instead
  of 102 for a world with 101 backups that are all in the new format.
- Closing the game soon after it started no longer waits for the backup scan or for the removal
  of world copies that a crash left behind. The next start does both again.
- The ZIP folder can be changed to a folder that already holds all the listed ZIP backups, for
  example after the settings were reset or a drive got a new letter. If only some of them are
  there, WorldArchive says how many, names one that is missing, and changes nothing. An archive
  that was copied only in part counts as missing.
- The Git folder can be changed in the same way, to a folder that already holds the listed Git
  backups. Before, it could not be changed at all while the list had Git backups.
- Importing many Git backups of one world is faster: files that the backups share are looked up
  and checked once instead of once per backup.
- When Minecraft closes, crashes or is stopped after a world exit backup has copied the world, the
  next start makes that backup from the copy and says so. It keeps the time of the exit, and you can
  cancel it. If the copy was not complete, no backup is made and WorldArchive says so. If one
  destination already had the backup, WorldArchive leaves it as it is and says when another
  destination is missing.

### Fixed

- The **Cancel** button on the message that shows a world exit backup did nothing when it was
  clicked. It now cancels the backup, also while a world that you open again waits for it and
  while Minecraft closes.
- A Git backup could be shown as synced although the remote had refused one of its large files, so
  it could not be restored from there. This happened with a damaged file on servers such as
  Forgejo. A backup is now marked as synced and listed on the remote only when every large file
  arrived. When a file is damaged on this computer, the message says so and what to do. When a
  file was lost here and the remote has it, Sync brings it back. A backup that an earlier version
  marked by mistake keeps its mark until you sync it again.
- When the backup list was damaged and WorldArchive listed the backups again, it could call a Git
  backup synced although the remote did not have all of its large files. Git backups listed this
  way in a world with a remote, except imported ones, now show "Remote sync pending" until you
  choose **Sync**, which asks the remote about every large file and sends only what is missing. Do
  that before a cleanup, which does not count on a copy that was not checked. Repairing the list
  also no longer waits for the remote, and neither does closing the game meanwhile.
- After a world's Git remote was removed from its settings, deleting a backup whose upload had
  failed did not say that a copy may still be on that remote. It now does.
- The question before a delete left out copies on the Git remote that were not marked as synced, for
  example after a failed upload, although the delete removes those too. It now counts them.
- When an upload fails, the message now says what happened and what to do, for example that Git
  could not sign in, that the remote's storage for large files is used up, or that the address has
  no repository. Before, it showed only what Git printed, cut off, and always said to sync again.
  Point at a backup in the list to read why its upload failed. The log has the same text.
- In a small window, the text that appears when you point at a backup with a long label ran out of
  the window. It now leaves out what the list already shows.
- A world that was open in another game window could be backed up from the world list in the
  middle of a save. WorldArchive now asks you to close it there first.
- The first upload to a repository that already had other content replaced its `main` branch.
  Backups now go to their own branches, and `main` moves only when WorldArchive wrote it.
- Cleanup deleted the local Git copy of a protected backup even when its ZIP archive was
  damaged. The backup now keeps both copies, and the result says why.
- Cleanup could delete the last good copy of a backup because it trusted another copy that it had
  not checked. It now checks the copy that stays first, also the one on the Git remote. If that
  copy is missing, damaged, or cannot be reached, nothing of that backup is deleted, the other
  backups are still cleaned, and the result says why.
- With uploads set to Once a day, syncing a backup that the remote already had used up that day's
  upload, so the next backup stayed on this computer only.
- Freeing space after a delete or cleanup could remove files that other Git backups still use
  when Git could not read part of the repository. A finished delete is also no longer reported
  as failed when its space cannot be freed.
- A backup of an open world could hold player data that is newer than its chunks when the game was
  paused or autosaved during the copy, so items moved into a chest could be missing or doubled
  after a restore. A backup now holds the world as of one save. If the game changes a file before
  it is copied, WorldArchive saves the world again, at most twice.
- A backup that still copied a world when it was opened again could mix the old session with the
  new one. That backup now fails and says why.
- Cancelling the first backup after starting the game could make every later backup fail until
  the game was restarted.
- Deleting a converted backup reported success while a protected `main` on the remote still
  showed the backup.
- Deleting a ZIP backup reported success when WorldArchive's default ZIP folder did not exist,
  for example right after the settings were reset, although the archive was still in the folder
  used before. The delete now fails and the backup stays in the list.
- Deleting a backup whose file or Git copy was not in the backup folder said that it was deleted.
  It now says that nothing was found to delete and only takes the backup off the list. The backup
  is listed again when you choose the folder that holds it; before, it stayed hidden. A delete that
  found a Git copy only on the remote says that too.
- Deleting a Git backup fails while WorldArchive's default Git folder does not exist, for example
  right after the settings were reset. Before, the delete said that it was done.
- Deleting a backup when only one of its two copies could be deleted said "No backups were
  deleted". It now says which copy was deleted, which is left, and what to do.
- Deleting a backup after the world's Git remote address changed now says that a copy at the
  earlier address may still be there.
- Sync counted backups as uploaded that it never sent. It now says how many were uploaded or
  already on the remote, and how many were not sent because they are imported or have no copy on
  this computer.
- Making a new world with the same folder name as a deleted one dropped the deleted world's ZIP
  folder and remote address, and could block saving settings.
- Git backups, syncs, and deletes of a world failed on Windows after Git was stopped while it
  wrote a pack file.
- An upload to a Git remote that stopped answering could block verify, restore and the next
  backup of that world for a long time. It now usually stops after about 5 to 7 minutes without
  progress, also on a slow connection. On a very slow one it can take longer; the longest measured
  wait was 20 minutes, with a remote that took all data but never confirmed a file. The backup
  then shows "Remote sync pending", and **Sync** tries the upload again.
- On a very slow connection, uploading a large world now rarely has to send a large file again
  from the start.
- "Find Backups in Repository" on the Import screen stayed grey after an address was entered,
  until the window was resized.
- The Storage screen and the review marks in the world list could fail while a delete or cleanup
  of the same world was freeing space.
- The Storage screen counted the Git backups of a world as 0 bytes when the folder that holds them
  could not be opened. It now shows an error instead.
- Converting old Git backups could report a failure after the backups were converted, when the
  old files could not be removed or the freed space could not be measured. The converted backups
  then still showed as synced, although the remote held their old form. The same could happen to
  one backup when you cancelled just after it was converted.
- The result of a conversion could say "Freed 0 B" when the freed space was not known. It now
  leaves that line out.
- The message about a world exit backup showed only the first two lines of its text, so it could end
  in the middle of a sentence. It now grows with its text and stays longer when there is more to
  read. The progress bar no longer covers the text.
- When the world changed during a backup, the failure screen said so twice. It now says it once.
- When a world exit or scheduled backup failed completely, the message sent you to the Backups
  screen, which did not know the reason either. The message now gives the reason itself.
- A file that WorldArchive may not open or cannot find is now reported as such, not only by its path.
- Cancelling a world exit backup now says that a destination that already finished keeps its copy.
- After a cancelled download or a failed Git backup, large files could be used by later backups before
  they were safely on the disk. A power cut at that moment could damage such a backup. WorldArchive
  now writes them to the disk also after a cancel or a failure.
- When somebody had added a commit of their own on top of a backup on the remote's `main` branch,
  deleting that backup was reported as done although `main` still held it. When somebody had changed
  the backup's own commit there, the delete removed their commit. WorldArchive now keeps the Git
  copies of such a backup, reports that delete as failed, and says what you can do. Other backups
  can still be deleted.

## 0.6.0 (2026-12-21)

### Changed

- WorldArchive now runs on Minecraft 26.4.1, with Fabric Loader 0.20.0 or newer and Fabric API
  0.170.0 or newer. It no longer runs on 26.3. Backups made on 26.3 still restore.
- **Backups, checks, and restores are much faster.** They use several processor cores and read
  each file fewer times. On an 870 MB world, against 0.5.0:

  | | 0.5.0 | 0.6.0 |
  | --- | --- | --- |
  | First Git backup | 9.9 s | 3.4 s |
  | Next Git backup | 1.1 s | 0.8 s |
  | Git verify | 1.1 s | 0.2 s |
  | Git restore | 1.5 s | 0.2 s |
  | ZIP backup | 14.8 s | 2.5 s |
  | ZIP verify | 2.6 s | 0.7 s |
  | ZIP restore | 3.1 s | 0.8 s |

  On a 3.3 GB world the first Git backup went from about 80 seconds to 10 to 20, and a ZIP
  backup from 59 seconds to 12. The format of backups is the same, and 0.5.0 reads backups
  made by this version.
- Cancelling a world-exit backup while it copies the world shows as cancelled at once.
- A ZIP file whose table of contents is damaged, and whose checksum file is missing, no longer
  opens.

### Fixed

- Cancelling a Sync before its next upload started could show that backup as failed.
- Cancelling a backup while the game was still saving the world let the settings change the
  backup folders before that backup had stopped.
- A backup of a world with a Git remote failed with "not a git repository" when the empty
  `refs` folder of its repository was gone, as some sync programs remove empty folders.
- Temporary folders of a Git import could stay behind on Windows, because Git makes its files
  read-only.

## 0.5.0 (2026-11-14)

### Added

- The World Backups list shows when each world's newest backup was made.
- The Restore screen names the backup it restores. The suggested name for the new world
  includes the backup date, such as `My World - Restored 2026-09-22`.
- Enter confirms in the label box of Create Backup and in the name box of Restore.
- A disabled **Sync** on a backup with no Git copy says why.
- A new Git setting, **Upload to remote**: Every backup, Once a day, or Only with Sync. A
  backup that stays on this computer shows "Remote not synced", and **Sync** uploads it.
- **Sync** works with several selected backups. It uploads them oldest first, shows which one
  it is on, goes on past a failed upload, and names each backup that did not upload.
- The **Storage** screen offers to convert old Git backups to the new storage format described
  below. Each backup is checked before its new form replaces the old one, and the space the
  old form used is freed. Sync a converted backup to upload its new form.

### Changed

- **Git backups no longer store the unused space in region files.** A region file is stored in
  up to 16 pieces, and a later backup stores only the pieces that changed. On a 3.2 GB test
  world, the first backup stored 1.8 GB where it stored 3.2 GB before, and the next backup
  stored 215 MB where it stored 483 MB. The same amounts are uploaded to a remote.
- A world restored from a Git backup has every chunk and every timestamp of the original, but
  its region files are not byte for byte the same: the unused space in them is empty. A ZIP
  restore is still byte for byte.
- Older versions of WorldArchive cannot read Git backups made by this version.
- **Sync** asks the remote every time. Before, it did nothing for a backup the list called
  synced, so a remote that was replaced or emptied never got that backup again.
- After the backup list is rebuilt, a Git backup that the remote does not hold shows as not
  synced. Before, it showed as having no remote.
- Settings accept a folder pasted with quotes around it, as Windows "Copy as path" gives it,
  and a path or Git remote with spaces or a line break around it.
- Settings errors use the names shown on the screen and say what to change.
- The screens use shorter wording, and their text is in the language file, so it can be
  translated. Result summaries are still English only.
- If quitting has to stop a backup, WorldArchive waits up to 5 seconds for that backup to stop
  its Git processes and remove its partial files.
- WorldArchive is built against Fabric Loader 0.20.1, Fabric API 0.166.2, and Mod Menu 21.0.1.
  The oldest versions it runs on are unchanged.

### Fixed

- With a filter on, the backup browser could restore, sync, verify, or delete a selected
  backup that the filter was hiding. Actions now apply only to selected backups you can see.
- Opening a world again right after leaving it could make its world-exit backup fail with
  "World file contents changed". The world now waits on its loading screen, for up to 2
  minutes, until the backup has copied it.
- A world that was still being restored could show up in the world list if the game closed or
  crashed during the restore.
- Quitting from the title screen while a world-exit backup ran froze the window. A message
  now shows until the backup finishes.
- **Cancel** could wait several seconds while Git was silent. It now stops a Git backup,
  verify, or restore at once.
- Git uploads and remote deletes failed when the global Git configuration signs every push
  (`push.gpgSign`).
- A damaged or unknown file in the ZIP folder made every game start open every ZIP backup,
  which in OneDrive or Google Drive can download all of them. The start now opens only the
  archives that the backup list lacks.
- A backup could fail with "Catalog already contains a different record" when a second game
  that uses the same backup folder listed its copy first.
- A restore to a world named `COM0` or `LPT0` made a folder that Windows cannot use.
- The storage screen said that labeled backups are never deleted. It now says that cleanup
  never deletes them. **Delete** still can.

## 0.4.0 (2026-09-22)

### Changed

- **Breaking.** WorldArchive no longer reads settings files from WorldArchive 0.1.0. The
  settings screen says so and offers **Reset settings**, which keeps the old file. Settings
  from 0.1.1 and newer load as before.
- **Breaking.** WorldArchive no longer reads the shared Git repository of WorldArchive 0.1.0.
  Its backups stay out of the backup list until you import them one time. Open **World
  Backups** and click **Import**. Paste the local path of the repository into **Repository
  address**, then click **Find Backups from Repository**. The default path was
  `.minecraft/worldarchive/worldarchive.git`.
- Each backup copies the world faster, up to four files at the same time, so autosave stops for
  a shorter time. A backup of an open world checks every file twice. A backup of a closed world
  reads each file once.
- A backup never makes a Git or ZIP folder that you chose when that folder is missing, for
  example because its drive is not connected. The backup to that folder fails and says that the
  folder cannot be reached. When you save the settings with a new folder, WorldArchive makes it.
  The default folders in `worldarchive` are still made when a backup needs them.
- **Verify** tells you when the checksum file (`.sha256`) of a ZIP backup is missing.
- Git backups are much faster. A backup starts a few Git commands instead of one for each file,
  and it copies only new Git LFS files. The full repository check with `git fsck` no longer
  runs after each backup. **Verify** still reads every file of the backup.
- A ZIP backup writes its archive one time and reads it back one time to check it. ZIP backups
  no longer use the temporary folder of your system.
- A delete of many backups and the backup scan at start are much faster. A Git delete also
  frees its space on this computer at once.
- **World Backups** checks the storage of each world one time when you open it. Before, it
  scanned every backup folder again each time you came back to it.
- The schedule skips a world that did not run since its last backup, for example while the
  game is paused. A skip makes no save and shows no message. Before, the save before each
  scheduled backup changed the world, so the schedule never skipped.
- **Sync**, **Verify**, and **Restore** now have a **Cancel** button.
- The delete prompt names each backup by date and label. It also says how many copies are on
  the Git remote and how many backups have a label. The delete removes the remote copies too.
- A delete prompt no longer expires. WorldArchive deletes only the copies that the prompt
  showed. If a backup changed after you confirmed, WorldArchive deletes nothing of it and
  says why.
- Delete results name each backup by date and label.
- The cleanup confirmation shows the same date, label, and changes as the preview. The cleanup
  result says why each kept backup stayed. It also warns you when Git could not free the space
  yet.
- The backup filter matches labels, triggers as the list shows them, such as "world exit",
  and the start of a backup ID. It no longer matches the world name, which every row has.
- **Review Cleanup** stays off until you save the storage limits. A storage limit accepts a
  comma as the decimal mark, for example "1,5".
- The settings file no longer stores the default backup folders. A copied or moved game folder
  uses its own backup folders.
- **Defaults** on the settings screen keeps your backup folders.
- Before WorldArchive upgrades an older settings file, it keeps a copy named
  `worldarchive.json.schema<number>.bak`.
- The screens say "remote" where they said "GitHub". The **Worlds** tab now says that
  **Sync** tries a failed upload again. Before, it said that the next backup does.

### Fixed

- A save that replaces `level.dat` while a backup copies the world no longer fails the backup.
  The backup copies the file again.
- WorldArchive can back up a world that contains a `.git` folder or file, for example a data
  pack that is a Git clone. The backup leaves out every `.git` entry.
- A saves folder or a world folder that is a symbolic link or a Windows junction now works.
  WorldArchive uses the real folder. A link inside a world still stops a backup.
- When a file name or a link stops a backup, the message names the file.
- Cancel during a Git upload keeps the copies that are already complete.
- When the backup list cannot be saved after a backup, the result says so. The next start lists
  the backup again.
- A second game that uses the same WorldArchive folder no longer deletes the world copy of a
  backup that the first game makes.
- A backup of the open world no longer turns autosave on again after `/save-off`.
- A schedule that you turned off no longer gives warnings.
- Menus no longer freeze while a backup runs. A change to a backup folder while a backup runs
  gets a message that asks you to try again later.
- An error in WorldArchive while a world opens, saves, or closes no longer reaches the game, also
  a Java error such as a missing class. A backup that the error stops fails with a notice.
- A backup that you start while the previous one gives autosave back no longer leaves autosave
  off. WorldArchive asks you to try again in a moment.
- One file with a date in the future, as in some downloaded maps, no longer lets a backup of a
  closed world miss a change that the game made during the copy.
- When you quit during a backup, the game waits at most about 35 seconds, world copy included.
  A notice at the next start says what did not finish.
- A world whose name has no readable text gets automatic backups. WorldArchive uses the folder
  name.
- A label keeps the exact text that you typed. Before, the credential filter could change it.
- One damaged object in a Git repository, for example after a power loss, no longer makes every
  later Git backup of that world fail.
- A lock file that a stopped Git process left behind no longer blocks backups and deletes.
- Hooks in a world's Git repository never run. A `core.hooksPath` in your global Git settings no
  longer breaks Git backups, and WorldArchive no longer writes Git LFS hooks into that folder.
- A remote that does not allow changes to `main` no longer makes uploads fail.
- When a remote refuses a delete, nothing changes on the remote. Before, `main` could move
  although the delete failed.
- A delete of an imported Git backup also removes it from the world's remote.
- A deleted Git backup no longer comes back after a restart.
- A remote with more than 256 backups can be imported. When one backup of an import cannot be
  downloaded, the other backups still import.
- When this computer's Git copy of a backup is damaged, a restore uses the remote copy and
  repairs the local one.
- WorldArchive writes Git backups to disk before it reports them complete. It also writes the
  Git LFS files that a restore or an import downloads to disk before it records them.
- When **Verify** or a restore finds a damaged Git LFS file, WorldArchive moves it out of the
  way. The next backup writes the file again, and a restore gets it again from the remote.
  Before, later backups used the damaged file and reported success.
- A file that holds the text of a Git LFS pointer, for example in a data pack cloned without
  Git LFS, no longer makes every Git backup of the world fail.
- A cancel right after a Git backup was written no longer reports that backup as failed. It
  waits for its upload as pending sync.
- **Open Folder** no longer makes an empty Git folder. The first Git backup also works when such
  a folder is there.
- A ZIP backup that lost its `.sha256` file stays in the list, and it verifies and restores.
- The next backup removes the files that a crash left in a ZIP folder. It keeps the checksum
  file (`.sha256`) of an archive that is missing for a moment, for example while a sync tool
  delivers it.
- **Verify** and import refuse a ZIP archive with a folder entry that has the name of a file. No
  restore can write such an archive.
- **Verify** and import refuse a ZIP backup whose checksum file is gone and whose end is cut
  short, because other ZIP programs cannot open it. WorldArchive can still restore it.
- The ZIP folder of a world can be a link to another drive. Before, the list and delete did
  not see the archives there.
- **Verify** says "unavailable" instead of "damaged" when it cannot read a ZIP archive, for
  example on a drive that is not connected.
- Messages for a full drive, a missing ZIP folder, and a failed delete say what happened and
  what to do.
- An import never writes into the folder that you choose. Identical copies of one archive
  import one time.
- On Windows, WorldArchive tries again for a short time when another program, such as an
  antivirus scanner, holds a file.
- A delete that leaves a copy now reports that it failed. Before, a backup whose remote refused
  the delete counted as deleted.
- A delete fails when a backup folder that you chose cannot be reached, for example on a drive
  that is not connected, and nothing is made in its place. Before, the delete said that the
  backup was deleted, and the backup came back later. If you remove a world's folder by hand
  from WorldArchive's default backup folders, you can still delete its backups.
- A deleted backup whose files are on a drive that was not connected at a start no longer comes
  back when the drive is back.
- A delete that you confirmed before a sync finished no longer deletes the remote copy that the
  sync made. WorldArchive deletes nothing and says that the backup changed.
- A delete of a ZIP backup whose archive has a new name now also deletes that archive when only
  the checksum file kept the old name.
- A failure message with a line break no longer stops a delete.
- After you remove a world's remote from its settings, a delete removes the copies on this
  computer and says that the copy on the old remote stays. A backup whose only copy is on that
  remote stays in the list, and the result tells you to add the remote again.
- Cleanup decides from the files on disk. A backup whose last copy is gone leaves the backup
  list. Before, cleanup could promise a copy that no longer existed.
- Cleanup never offers the last intact copy of a labeled backup. Before, it could offer the Git
  copy of a labeled backup whose ZIP archive **Verify** had found damaged.
- WorldArchive moves a damaged backup list to `catalog.json.corrupt-<time>`, keeps every entry
  that it can still read, and lists the other backups from the files again. A Git copy that it
  lists again stays synced when the world's remote has it. It still refuses a backup list from
  a newer WorldArchive.
- The backup scan continues when one repository or ZIP folder cannot be read. A backup that
  completes during the scan keeps its record.
- When no copy can restore a backup, the message gives the reason for each copy.
- A restore from **Edit World** keeps the original world in the world list.
- A settings save during a restore no longer makes the restore fail, and the unfinished folder
  of a restore never becomes a world in the settings.
- A default backup folder that is a link to a drive that is not connected no longer makes the
  settings unreadable. Only the backups to that folder fail.
- **Reset settings** keeps a settings file that can be read again, for example after another
  game window fixed it.
- A restore into a saves folder that is a link puts the new world into the real folder.
- An import no longer reports a failure when only the world's remote could not be saved. The
  backups are imported.
- An import error shows the reason.
- The backup list reloads when a background backup of the world completes. The filter keeps its
  cursor while the list reloads.
- WorldArchive never saves over a settings file that it cannot read. Backups pause, and the
  settings screen shows the reason. **Reset settings** keeps the old file as
  `worldarchive.json.unreadable-<time>`. After you fix the file and open the settings screen
  again, backups start without a restart.
- Settings that name a folder on a drive that is not connected now load.
- A copy of a world folder gets its own backup history. Before, the copy and the original
  shared one history.
- Two open game windows no longer erase each other's settings changes.
- World names such as "Basic Survival" or "Secret=Base" can be saved. WorldArchive looks for
  credentials only in remote addresses.
- The remote forms `ssh://user@host:port/path` and `host:path` are accepted, and so is a local
  path that contains `%`.
- An import no longer replaces a remote that a world already has.

## 0.3.9 (2026-09-15)

### Changed

- WorldArchive now runs on Minecraft 26.3 with Fabric Loader 0.19.5 and Fabric API
  0.160.5. Mod Menu is optional; the World Backups icon on the title screen opens
  the mod without it. The folder picker uses the dialog that ships with Minecraft
  26.3.
- Git backups need Git 2.29 or newer. An older Git is reported on the settings
  screen instead of failing in the middle of a backup.

### Fixed

- A world that contains a `.gitignore` file, or a computer with a global Git
  excludes file, no longer loses files from its Git snapshots. Before, the
  ignored files were left out and every Git backup of that world failed.
- A world name or label such as "Secret: Base" no longer corrupts the Git
  snapshot manifest. Before, the credential filter rewrote the stored text and
  the backup could not be verified or restored.
- A world name such as "Task100% Done" can be backed up to ZIP again. Before,
  the credential filter treated the name as an encoded secret.
- Settings that save cleanly can always be loaded again; the same credential
  check now runs at save time.
- A configuration upgraded from schema 4 keeps each world's separate ZIP folder.
- Batch delete: a world whose deletion never started keeps its confirmation, so
  the same tokens work when you retry.
- Batch delete reports a backup whose remote copy is still pending as partly
  deleted instead of fully deleted.
- Storage cleanup no longer fails for a world that has a backup with a failed
  ZIP or Git destination.
- Storage cleanup treats a ZIP archive that is already gone as deleted instead
  of reporting a failure.
- A local Git remote path may contain characters such as an apostrophe or an
  ampersand, for example "OneDrive - Bob's Laptop".
- A Git repository that another program holds open now fails with a clear
  message instead of waiting forever.
- Temporary Git work trees left behind by a killed Git process are removed.
- A ZIP or Git backup destination can no longer be placed inside a source
  world through a different spelling of the same path on a case-insensitive
  disk.
- Restore works on volumes that refuse extended attributes, such as exFAT and
  some network shares.
- Restore no longer refuses a network share that cannot report its free space.
- Catalog and change-inventory files may grow past 64 MiB.
- Metadata files use the same line endings on every platform, so a synced
  data folder is byte-identical everywhere.
- Ownership markers left behind by an interrupted capture are cleaned up.
- The ZIP folder override checkbox on the Worlds settings tab keeps the typed
  folder when unticked and can be ticked while the global ZIP folder is empty.
  Its Browse button is disabled while the override is off.
- The settings screen reports a settings file that cannot be opened instead of
  offering defaults that cannot be saved.
- The schedule interval accepts surrounding spaces, and folder fields accept a
  path that starts with "~".
- The import screen no longer crashes the game when a button is pressed before
  WorldArchive has finished loading.
- A scheduled backup that comes due while a save is pending runs on the next
  tick instead of skipping a full interval.
- An error inside the scheduled backup tick is logged instead of crashing the
  game.
- A plain click in the backup browser always selects the clicked row, and
  "Select all" replaces the selection instead of adding to it.
- The storage screen's Back button and Escape key wait while a save or review
  runs.
- The World Backups icon returns to the pause screen you came from.
- Dates on the import and cleanup preview screens follow the game's locale.

## 0.3.8 (2026-09-15)

### Added

- The Create Backup screen has a Cancel button while a manual backup runs. Cancel
  stops the world copy or the destination writes, removes the partial files, and
  reports "Backup cancelled". A destination that had already finished is kept.

## 0.3.7.3 (2026-09-14)

### Fixed

- The World Backups icon on the pause and title screens stays at the end of
  the icon row when other mods add or move icons after WorldArchive placed
  it. Before, a mod that changed the row later could leave the icon off to
  the right of the others.

## 0.3.7.2 (2026-09-10)

### Changed

- Storage cleanup no longer deletes anything from the configured remote.
  0.3.7.1 removed the remote copy of an unprotected backup together with its
  local copies. Cleanup now frees space on this computer only. A backup whose
  snapshot is on the remote stays listed as a remote-only entry, and the
  Delete button is the way to remove it from the remote. A backup with no copy
  left anywhere still leaves the catalog.

## 0.3.7.1 (2026-09-10)

### Fixed

- Storage cleanup now deletes the backups it lists. Before, it only removed
  the ZIP copy of a backup and left the Git snapshot and the catalog entry in
  place, so the backup was still there after the cleanup and after a restart.
  A backup the keep settings do not protect is now deleted the same way the
  Delete button deletes it: Git snapshot, remote copy, ZIP, and catalog entry.
- Cleanup frees the Git LFS space of deleted snapshots. Only the objects a
  remaining snapshot still points at are kept.
- A protected backup that loses its local Git copy keeps its synchronized
  remote copy in the catalog, so it stays visible and can be deleted later.

## 0.3.7 (2026-09-10)

### Added

- The backup toast that appears after you leave a world has a Cancel button.
  It stops the backup while the world is copied or while the destinations
  write. A destination that had already finished is kept and recorded. Once
  the backup is being recorded in the catalog it can no longer be cancelled.

## 0.3.6 (2026-09-08)

### Added

- A World Backups icon sits at the far right of the square icons on the title
  screen and on the pause screen. On the title screen it opens the list of
  backed-up worlds; in a world it opens that world's backups.
- The backup browser can select several backups at once. Ctrl or Cmd click
  toggles a row, Shift click extends the selection, and "Select all" picks
  every backup that matches the filter. One confirmation deletes all of them,
  and the result screen shows how many were removed and which ones failed.

### Changed

- The storage screen opens in seconds on large archives. Before, it copied,
  hashed, and fully unpacked every ZIP backup on each visit, which took more
  than ten minutes on big stores. The scan now reads only each archive's
  filename, checksum sidecar, and embedded manifest. Import still verifies
  every archive in full.
- Deleting several backups runs them together inside one per-world lock
  instead of one full operation per backup. Git and ZIP work overlaps.
- The worlds screen and the ZIP health check use the same fast scan.
- Measuring the Git repository size reads one set of file attributes per file
  instead of three.

## 0.3.5.1 (2026-08-24)

### Fixed

- The mod now accepts Fabric API 0.157.0 or newer. Before, it required the
  exact Fabric API version it was built with, so each Fabric API update
  stopped the mod from loading until a new WorldArchive release.

## 0.3.5 (2026-08-22)

### Changed

- A backup that writes the Git and the ZIP destination together now shows one
  combined progress. Before, the two destinations reported to the same toast
  and the bar moved backward.
- Sync returns immediately when the backup is already synchronized with the
  remote. The mod no longer verifies and pushes the snapshot again.

## 0.3.4 (2026-08-19)

### Added

- A persistent progress toast now shows the state of a world-exit backup, so a
  backup that runs while you leave a world stays visible until it completes.

### Changed

- Worlds are captured off the server thread, and progress redraws are
  coalesced. Backups cause less stutter in game.
- The storage, cleanup, and settings screens use plainer language.
- The project now has CI, contributing guidelines, and issue and pull request
  templates on GitHub.

### Fixed

- Backups no longer fail when the world writes files during the capture phase.
- Autosave stays paused while overlapping captures are in flight, and resumes
  when the last capture finishes. Overlapping manual, scheduled, and exit
  backups can no longer let a save run during a capture.
- A still-running capture from a previous world no longer blocks backups in
  the next world you open.
- The remote main branch points at the newest backup after every sync and
  after a backup deletion. If the remote main branch is protected and cannot
  be moved off a deleted backup, the deletion fails with a clear message and
  nothing is removed.

## 0.3.3 (2026-08-13)

### Added

- Record the Minecraft version and data version every backup was made with, and
  show it on the restore screen. Restoring across versions still works, because
  restores only ever create a new world; the screen notes that an older backup
  will be upgraded when opened, and warns that a backup from a newer version may
  not open at all. Backups written by earlier releases carry no version and are
  reported as recorded before version tracking.

### Changed

- WorldArchive now takes over the backup buttons on the Edit World screen.
  **Make Backup** creates a WorldArchive backup of that world, and vanilla's
  **Open Backups Folder** is replaced by **Backups**, which opens the world's
  backup browser. Vanilla's own zip-to-`backups/` feature is no longer
  reachable from that screen.
- Updated build and runtime dependencies: Fabric API 0.157.0+26.2, Loom
  1.17.19, Gradle 9.7.0, JUnit 6.1.3, Checkstyle 13.10.0.
- Changed the Java package and Maven group from `dev.ishaankot` to
  `dev.ishaanko`.

### Fixed

- The Edit World backup buttons come back after returning from the backup
  browser or the backup prompt they open. Previously the screen returned with
  neither WorldArchive's buttons nor vanilla's, because the takeover was not
  undone when the screen was left.
- Worlds restored onto a folder that an earlier world used, and worlds whose
  save folder was renamed or moved, can be backed up again. Identity claims
  that verifiably no longer match any folder on disk are released instead of
  permanently rejecting the world with "Backups are unavailable for this
  world" or "The world identity is registered to a different folder".
- The backup browser's **Create** button now reports that the original world
  is unavailable when its save folder is missing, instead of asking for a
  destination to be configured.
- The Edit World backup buttons now wait for world identity loading to finish.
  Previously, both buttons stayed disabled if the Edit World screen opened while
  the world identity was still loading.
- The **Backups** button on the world list kept its selection tracking after
  the window was resized. Previously a resize silently disconnected it.

## 0.3.2.2 (2026-08-11)

### Fixed

- Restore system Git credential helpers for remote commands while keeping other
  system configuration disabled, so non-interactive HTTPS authentication works
  with standard macOS and Windows Git installations.

## 0.3.2.1 (2026-08-08)

### Fixed

- Find Git and Git LFS installed in common package-manager locations (Homebrew,
  MacPorts, Nix, snap, Linuxbrew, Chocolatey, Scoop, Git for Windows, and
  user-local installs) even when the game is started from a GUI launcher whose
  minimal `PATH` does not include them. Known install folders that exist are
  appended to the Git process `PATH`; an operator-configured `PATH` still wins.

## 0.3.2 (2026-08-08)

### Added

- Add per-world managed-local storage budgets with separate Git and ZIP usage,
  a history-based days-remaining forecast, and weekly near-budget review notices.
- Add guided cleanup previews that keep 7 daily, 4 weekly, and 12 monthly story
  anchors by default, permanently protect labeled milestones, and rank lighter
  automatic sessions before manual or higher-change backups.
- Require an exact selectable artifact list and a second explicit confirmation
  before cleanup, while preserving at least one verified local restore point.

### Changed

- Treat configured Git remotes, imports from earlier releases that reference
  storage WorldArchive does not own, and legacy shared repositories as
  unmetered storage that guided cleanup never deletes.
- Allow synchronized Git snapshots to be evicted locally and rehydrated from
  their unchanged remote ref when a later verification or restore needs them.

### Fixed

- Harden backup capture, catalog repair, import, verification, restore, and
  deletion against interrupted work, unsafe paths, stale confirmations, and
  remote repositories that change during an operation.
- Keep guided cleanup catalog records, deletion markers, and ZIP artifacts
  consistent when a catalog update or physical deletion fails.
- Release abandoned cleanup previews so storage configuration changes do not
  remain blocked until the preview expires.
- Let normal deletion remove synchronized snapshots that guided cleanup kept
  only on the configured remote.
- Keep import conflicts from changing world remotes, and do not connect
  read-only `git://` import sources as writable backup remotes.

### Removed

- Remove zip link-in-place import mode; only copy-into-managed-storage import
  remains. Existing link-imported records are reported as missing (not a
  crash) and can be re-imported with copy.
- Remove the recovery-only and remote-backed Git import options. Repository
  imports now always copy and verify Git and Git LFS objects into managed
  storage and connect the repository as that world's remote. Already-imported
  remote-backed records keep working for verification, restore, and deletion.

## 0.3.1 (2026-07-22)

### Changed

- Keep the title and pause menus unchanged. Open WorldArchive through Mod Menu,
  or use **Backups** for a selected world in the Singleplayer menu.
- Simplify backup import labels and actions for nontechnical users, with a
  single **Import** entry and clear choose, import, and back actions.
- Let users select the exact backups to import from repository, folder, and
  stored-backup searches instead of importing every discovered backup.
- Render all text in selectable backup rows in white for better contrast.

### Fixed

- Keep manually deleted backups deleted across restarts, even when recoverable
  Git history or managed ZIP storage still exists for catalog repair.
- Preserve exact repository selections across restart repair, reject duplicate
  backup identities, and revalidate linked ZIP files when Import is clicked.
- Release abandoned import previews and superseded runtime storage states, and
  prevent completed background scans from reopening a screen the user left.
- Hide deleted worlds after their final backup is removed, and report import
  failures without claiming that earlier completed items were rolled back.
- Bound repository history inspection so unexpectedly large remotes fail safely.
- Reset the import-page guidance after returning from a found-backups preview.

### Removed

- Remove the client-side `/backup` command system; all supported operations remain
  available through the WorldArchive screens.
- Remove WorldArchive shortcut buttons from Minecraft's title and pause screens.

## 0.3.0 (2026-07-21)

### Added

- Recover complete WorldArchive Git histories from any supported Git remote or
  absolute local repository, with full-download and remote-backed modes.
- Import folders of WorldArchive ZIP archives either by copying them into
  managed storage or linking them read-only in their existing location.
- Preview every recovery operation before it changes the catalog, show exact
  additions, merges, unchanged records, conflicts, and rejected artifacts, and
  never overwrite conflicting backup identities.
- Rebuild the local backup catalog and missing Git snapshot refs from managed
  storage without contacting a network.
- Show archived worlds that no longer have a live save folder in the World
  Backups screen, so their recovered histories remain restorable.
- Add recovery workflows to the backup UI and the `/backup import` and
  `/backup rebuild` commands.

### Changed

- Track managed, imported-managed, and external artifact ownership plus durable
  import-source provenance in catalog schema 3.
- Deleting a linked ZIP or remote-backed Git backup now removes only
  WorldArchive's local reference; the source archive or remote is never deleted.
- Git imports can optionally connect existing live worlds to the imported remote
  for future backups, while archived worlds remain recovery-only.

## 0.2.1 (2026-07-21)

### Changed

- Replace the one-world-at-a-time settings page with a visible world list and
  selected-world editor.
- Allow each world to override the default ZIP folder while keeping the ZIP tab
  as the inherited default for existing and newly discovered worlds.
- Capitalize destination health labels and states in the settings footer.
- Simplify the `/backup` dashboard and chat formatting, add dedicated command
  help, expose per-backup actions directly from list rows, and add managed-folder
  access so the command surface matches the backup GUI more closely.

### Fixed

- Keep the inherited ZIP-folder hint inside its field and make the per-world
  toggle positive: selected enables a separate folder, while unselected inherits
  the ZIP-tab default.
- Clarify that the Git folder is a parent for isolated per-world repositories and
  that configured remotes synchronize automatically after each new Git backup.

## 0.2.0 (2026-07-21)

### Changed

- Add compact WorldArchive icon shortcuts beside Mod Menu on the title screen
  and beside the lower mod-icon row on the pause screen.
- Give remote backup branches readable UTC date/time names and automatically
  migrate matching legacy UUID-style branches during synchronization.
- Synchronize every newly created Git commit immediately when its world has a
  remote configured.
- Configure an ordinary Git remote URL independently for each world instead of
  using a global `{worldId}` template.
- Show automatic six-character world codes while retaining full internal UUIDs
  for collision-safe backup compatibility.
- Replace the mod icon with crisp 16-by-16-grid Minecraft-style artwork.
- Restore the visible Git remote-name field, simplify setup guidance, and use
  concise backup progress and completion notices.

### Fixed

- Keep remote setup guidance wrapped inside the settings layout instead of
  allowing long hint text to spill over the panorama.
- Remove cramped cloud-folder and automatic-world-code explanatory copy.
- Center the entire pause-menu mod-icon row after adding WorldArchive, including
  layouts with one or no existing lower-row icons.
- Remove integrity and changed-file controls from the backup browser, simplify
  each backup row, and warn that large worlds may take a while to back up.
- Tell players to keep Minecraft open while a backup runs and explicitly
  confirm when it is safe to quit after Save & Quit.

## 0.1.3 (2026-07-21)

### Fixed

- Retry world discovery while a newly created world's `level.dat` is still
  being published, so backup features become available without a restart.
- Apply Git command timeouts to blocked standard-input writes as well as the
  process itself.
- Keep Git commands non-interactive even when a caller supplies conflicting
  environment values.
- Configure the release JAR's bundled license in a way that remains compatible
  with Gradle 10.

## 0.1.2 (2026-07-20)

### Changed

- Refactor runtime lifecycle, navigation, recovery, and storage internals into
  focused components without changing supported behavior or data formats.

### Fixed

- Stabilize private-capture cancellation coverage so test teardown does not
  interrupt cleanup a second time.

## 0.1.1 (2026-07-18)

### Changed

- Store new Git backups in a separate bare repository and linear history for
  each world.
- Sync each world to its own existing remote repository with a `{worldId}` URL
  template.
- Replace the redundant General settings tab with direct Git and ZIP timing
  controls.
- Give ZIP archives readable timestamp, world, and label names while retaining
  their exact backup identity.

### Fixed

- Keep legacy shared Git repositories and remotes available after the safe
  schema 3 to schema 4 migration without moving or deleting them.
- Show wrapped, higher-contrast settings and backup-browser text.
- Preserve a visible selection border without washing out backup-row text.
- Confirm Save & Quit backup results with an in-game toast.
- Report delete, sync, and verify outcomes with operation-specific wording.
- Rename **Restore & Select** to **Restore**.
- Remove stale injected **Backups** buttons after rapid world selection and
  Escape navigation.
- Offer guidance and a Retry action when live world files change during a
  private capture.

## 0.1.0 (2026-07-18)

### Added

- Manual backups from the backup browser and `/backup create`.
- Automatic backups when a world closes.
- Optional scheduled backups. Unchanged worlds are skipped.
- Git snapshots stored in a shared bare repository.
- Git LFS support for large Minecraft files.
- Optional Git remotes with retryable sync.
- ZIP backups with SHA-256 integrity metadata.
- Independent Git and ZIP destinations. A backup can succeed in one destination
  when the other fails.
- Backup verification for Git and ZIP copies.
- Copy-only restore. Restored backups are created as new worlds.
- Per-world backup settings and stable world IDs.
- Configurable destination paths with folder selection.
- Backup labels and changed-file counts.
- Backup creation, restore, deletion, sync, and verification from the in-game
  browser.
- Client-side `/backup` commands.
- Windows, Linux, and macOS builds in GitHub Actions.

### Fixed

- Wait for the integrated server to stop before taking an exit backup.
- Save and disconnect the active world before starting a restore.
- Accept valid directory timestamp behavior on Windows and macOS.
- Check file contents when only a file timestamp changes during capture.
- Restore Git snapshots that exist only on the configured remote.
- Report missing Git or Git LFS as a Git destination failure after startup.
- Keep ZIP backups successful when the Git destination fails.
- Recover interrupted captures without deleting unrelated files.
- Preserve retry state when a remote snapshot cannot be confirmed as deleted.
- Block backup operations when configured storage paths are unsafe.
- Refresh storage warnings after settings are corrected.
- Register restored and newly discovered worlds without restarting Minecraft.
- Correct the size and position of the **Backups** button on the world list.

### Security

- Reject path traversal, symbolic links, Windows reparse points, and special
  files during backup and restore.
- Reject destination paths that overlap a world directory.
- Detect path collisions before publishing a backup or restored world.
- Verify backup contents against their manifests.
- Publish backups and restored worlds atomically.
- Serialize backup operations with process and filesystem locks.
- Reject remote URLs containing credentials.
- Redact credentials and other sensitive values from process errors.
- Require confirmation before deleting backup data.
- Leave stale Git lock files in place for manual review.
