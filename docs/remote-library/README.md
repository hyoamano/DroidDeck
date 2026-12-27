# Remote game libraries

Use a trusted SMB share to run a Windows game in the native Linux runtime. Keep the server available throughout play and use a read-only account.

Only run games you trust together. Guest processes share the app UID and can access other registered games through the file service, including their local changes and deletion markers. This applies across all configured shares.

## Add a game

1. In the custom games library, select **Add game**, then **Remote game libraries**.
2. Choose **Add SMB library**. Enter the server and share separately. Leave credentials blank for guest access. DroidDeck tests the connection before saving it. The app encrypts the connection details and keeps the library label visible.
3. Browse to the installation directory and pick the executable. If it is in a subdirectory, select **Use this game folder** at the installation root first. For a share containing `Bin/Play.exe` and `assets.pak`, select the share root before entering `Bin`. This includes the whole share. For a Steam path under `steamapps/common/<game>/`, DroidDeck always imports just that game.
4. For Steam, keep `steamapps/appmanifest_<id>.acf` next to `steamapps/common/`. DroidDeck checks the manifest against the game directory. A detected or manually supplied AppID can identify the game. Steam still controls ownership and launch eligibility.

Steam can use only one installation per AppID. If a local installation or another remote copy already uses that ID, the additional remote copy keeps its custom shortcut. Changing the AppID preserves manually selected artwork.

Refresh the entry in the game editor after moving or updating files. Launching from DroidDeck also checks the remote directory. Avoid changing remote files while playing. If an import stops after the app saves the game record, the next library scan or import restores a missing shortcut registration when the executable is still present.

## Where data lives

- The guest sees a sparse directory under `/mnt/ddremote/<uuid>/<name>`. Unmodified files use read-only Android proxy descriptors. The memory budget for remote reads defaults to 32 MiB. Disabling this cache leaves local writes enabled.
- Modified files, new files and deletion markers live in app-private storage under `remote-overlays/<uuid>/`. Hard links expose the local files in the guest directory without storing their contents twice. Local changes take precedence on refresh. There is no upload or synchronization.
- Removing a game retains its private overlay. Importing it again creates a new UUID. There is no automatic reattachment or recovery UI. Clearing app data or uninstalling the app removes private files, including any saves written there.

## File semantics and limits

The first writable open that preserves existing content copies the entire file. Copies above 16 MiB fail with `EFBIG`. Explicit truncation skips the download. The service checks size and, when available, version before publishing a completed copy. New files respect the requested permissions and guest umask. Directories retain owner access so the app can manage the overlay.

Startup and subsequent mutations replay interrupted operations. If replay fails for one game, its files stay unavailable through the service until a successful restart. Other games remain available. Refresh stages a new directory and keeps the previous tree until the app saves the corresponding remote path. Recovery rolls back an unfinished switch or cleans up the backup after a successful commit. The two directory moves can leave a brief gap for concurrent readers.

The 256 MiB limit per game counts logical file lengths. The service and guest coordinate copies, intercepted seeks and writes with a shared lock. Common write, positional write, vector write and truncate paths return `ENOSPC` on growth past the limit. This is a best-effort application limit. Direct kernel calls, internal library writes and concurrent reads that move a shared file offset can bypass it. Filesystem metadata and deleted files still held open can consume additional space.

The local filesystem must support hard links and open file description locks. Directory renames, cross-game moves, writable mappings of remote resources, chunk-level copy-on-write and offline play are outside this implementation.

## Implementation

Storage providers supply read-only directory listings and random-access files. The SMB backend uses libsmb2 with a single asynchronous connection per library. The adaptive reader, memory cache and file overlay operate above the provider API. The app serves requests over a same-UID local socket. Guest hooks preserve file identity for Wine and send namespace changes to the app. Local files use regular descriptors.

This approach works without kernel CIFS support or mount privileges. Wine drive mappings expose an existing path to Windows programs. The Android service supplies the remote bytes for that path.

Quota checks become active after the guest receives a writable overlay descriptor. Intercepted operations then check `/proc/self/fd` and acquire a lock only for overlay files. Checking growth can require walking the entire private file tree for that game, including for small appends.
