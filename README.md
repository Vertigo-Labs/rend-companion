# Rend Companion

Android companion for Project Rend, the desktop stats app for *The Tower*.

A sideloaded app for cloud phones. It reads The Tower's `tool_export.json` each time the game
rewrites it (about every 5 minutes) and appends each reading to one timeline file,
`Download/RendCompanion/rend_timeline.json.gz` (the last 7 days by default), with a copy of the
export beside it. The player's FolderSync pair uploads that folder to Drive, and Rend replays the
readings into Run Monitor when it next reads the Drive folder. From Rend 1.8.13 the timeline alone
keeps Rend fed: its newest reading is imported as the export, and the readings Rend did not see
fill in the days of progress history, battle reports and tournament placements it missed. A
private 90-day archive stays on the phone for longer gaps (Send Archive To Sync Folder). File
format: [FORMAT.md](FORMAT.md).

No support libraries: plain Android framework plus Kotlin, so the APK is under 1 MB.

## Install

Download [rend-companion.apk](https://github.com/Vertigo-Labs/rend-companion/releases/latest/download/rend-companion.apk) on the phone and open it
(allow installs from the browser when Android asks). Each release lists the APK's SHA-256 and its signing certificate's SHA-256.

## Build

Needs JDK 17 and the Android SDK (platform 35, build-tools 35). Point `local.properties` at the SDK:

```
sdk.dir=C:/Users/<you>/AppData/Local/Android/Sdk
```

```
./gradlew testDebugUnitTest assembleRelease
```

The APK lands in `app/build/outputs/apk/release/`. Release builds are signed with the key named in
`keystore.properties` (gitignored, see `app/build.gradle.kts`); without it they fall back to the
debug key, so a local build cannot update an installed release. Keep one release key forever:
Android refuses an update signed with a different key, so players would have to uninstall first.

`RTL_FRAMES=<folder of real exports>` makes `realExportsRoundTrip` replay real files. Never commit
real exports; they carry a Tower ID.

## How it reaches the export

| Android | Route |
| --- | --- |
| 10 and older | Storage permission, plain path (an Android 10 device honors `requestLegacyExternalStorage`) |
| 11 to 14 | Grant Game Folder: the phone's own file picker grants `Android/data/com.TechTreeGames.TheTower/files`, the same grant FolderSync uses. Root when the picker refuses |
| 15 and later | Root, when the cloud phone offers it: Android hides the folder from every picker |

Which picker answers matters on 11 to 14. Google's copy (`com.google.android.documentsui`), updated
through Play system updates, has refused to open inside `Android/data` since late 2023 and opens
the last folder used instead. The phone's own copy (`com.android.documentsui`) stays as the phone's
Android image built it and still grants the folder. A phone can carry both, with Google's as the
default, so Grant Game Folder asks the phone's own picker first. A grant that does not reach the
game's folder is dropped, and the next tap tries the phone's other picker. The game's package
folder works too: the app reads its `files` folder.

Output goes to `Download/RendCompanion` by default, with a copy of `tool_export.json` (only a
copy of an export that parsed, so never a half-written one). Rend 1.8.13 and later do not need the
copy; it stays on for older versions (Copy tool_export.json Here). Any app may create its own files in
Download, and a sync tool reads that folder with ordinary storage access, so FolderSync no longer
needs the `Android/data` grant. Reading the game's folder still needs the route above. The Output
section can instead write beside the export (the old behaviour) or into any folder the player picks.

On Android 11 and later the files in `Download/RendCompanion` belong to the install that wrote them.
Updating the APK in place keeps them; uninstalling and reinstalling does not, and the new install
cannot overwrite the old `tool_export.json` copy. Delete the folder before reinstalling.

## Running beside the game

The companion shares the phone with the game, so between exports it costs next to nothing:
- One background-priority thread that sleeps between checks; a check is a single file stat.
- No wake lock: the game keeps the phone awake while it plays, and a sleeping phone's game writes
  nothing to miss.
- On a rooted phone, checks go to one long-lived `su` shell instead of a new root process each time.
- Each reading compresses only its own few KB onto the open gzip stream; the 600 KB export is not
  serialized again. The archive appends to the end of its file.
- Folders are resolved once, and again only when a setting changes or a check fails.
- Nothing animates while the app is not on screen, and the notification changes only on a reading.

## Player setup

1. Turn on Auto Export in the game.
2. Install the APK, open Rend Companion, grant access, tap Start Recording.
3. In FolderSync, point the pair's left side at `Download/RendCompanion` and drop its filters.
   (With output beside the export instead, keep the pair and add the include filter
   `File Name Contains rend_timeline`.)
4. Turn off battery optimization for Rend Companion (Battery Settings button).
5. After the computer has been off longer than the sync file holds (7 days by default), tap Send
   Archive To Sync Folder so Rend can fill the gap from the 90-day archive.

## Releasing

Bump `versionCode` and `versionName` in `app/build.gradle.kts`, then push the tag `v<versionName>`.
`.github/workflows/release.yml` tests, signs with the release key from the repository secrets,
refuses a debug-signed APK, and publishes `rend-companion.apk` to the release.

## License

MIT for the code (see [LICENSE](LICENSE)). The Project Rend name and logo are not covered by the
license.
