## SaveLogic 2.0.0

* **Updated to Minecraft 26.3** (Fabric Loader 0.19.5+, Java 25). The same version is also available for Minecraft 1.21.11.
* **Cloud saves actually upload now.** Fixed a crash when uploading (OkHttp's Kotlin dependency was missing from the jar) and tokens that were never decrypted after loading the config.
* **Keep your saves on a NAS or your own server:** besides a private GitHub repository, *Settings > Storage* can now use a folder (a NAS share, another drive, or a synced folder like iCloud Drive or Dropbox) or an SFTP server. Everything works the same with each.
* **Big worlds:** each world is stored as its own GitHub release, named after the world, and split into 1 GB parts instead of committed to the repo, which was capped at 100 MB and grew forever.
* **Downloads over 1 MB work**, and they unzip into their own world folder instead of spilling into `saves/`.
* **Progress bar for uploads and downloads** at the top of the menus (percent, MB, speed, time left), with the result shown when they finish.
* **Cloud Saves is a ☁ button next to Singleplayer**, so it is always on screen at any GUI scale.
* **Test Connection** now checks what you typed, and warns if the token can't write or the repository is public.
* **Mod updates are checked first:** an update that doesn't work with one of your other mods is left out, and you're told why. When SaveLogic has an update too, it is installed on its own first, so the newest checks are the ones that run.
* **Safe quitting:** closing Minecraft during a cloud save now waits for it to finish, and closing the window from inside a synced world uploads it first.
* **SaveLogic can update itself:** Mod Updates lists newer versions from GitHub and installs them when Minecraft closes, keeping the old jar as a backup. A once-a-day notice can be turned off in Settings.
* **Xaero's waypoints sync with the world:** waypoints from Xaero's Minimap upload and download with each synced world, including its version history, and differing local waypoints are backed up first.
* **Choose Synced Worlds:** see which worlds sync with the cloud, start syncing a world with one click, or stop syncing one (it stays on your computer, and its cloud copy is kept). New worlds stay on your computer until you sync them.
* **Schematics sync:** your Litematica `schematics` folder stays the same on every computer. It syncs automatically at startup and when you leave a world (or with *Sync Schematics*); deletions follow with a local backup, and a schematic changed on two computers keeps both copies.
* **Check for Mod Updates:** finds newer versions of your mods on Modrinth for your Minecraft version (plus any libraries they need) and installs them after Minecraft closes, with a backup.
* **Fast saves:** after a world's first upload, only the files that changed are uploaded, and computers that are in step download only the changes.
* **One question for old copies:** opening an unsynced world that has the same name as a cloud world asks which copy to use, showing when each was last played; prompts everywhere now show last-played times.
* **Version history and safe syncing between computers:** each world keeps its last versions (5 by default) with the computer and time each was saved, and any version can be restored. Uploads ask before overwriting newer progress from another computer, opening a world warns if it's open elsewhere or there's a newer version, and synced worlds upload automatically when you leave them.
* **Sync your mods and configs:** upload your mods and config folders and install them on another computer; the swap happens after Minecraft closes, with a backup of what was there before.
* **Backups don't fill your disk any more:** `savelogic-backups` keeps the newest 3 backups of each world, of your mods and of SaveLogic, and deletes older ones. Change it with *Settings > Backups kept*.
* **Clear message when your disk is full:** loading a world from the cloud checks for free space first and says how much is needed, instead of failing partway with "No space left on device".
* Fixed local auto-backups zipping the wrong folder.
* Removed Google Drive support. Existing users need to paste their GitHub token into Settings again.
