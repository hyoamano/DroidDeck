# Remote game libraries

Use a trusted SMB share to run a Windows game in the native Linux runtime. Keep the server available throughout play and use a read-only account.

## Add a game

1. In the custom games library, select **Add game**, then **Remote game libraries**.
2. Choose **Add SMB library**. Enter the server and share separately. Leave credentials blank for guest access. DroidDeck tests the connection before saving it. The app encrypts the connection details and keeps the library label visible.
3. Browse to the installation directory and pick the executable. If it is in a subdirectory, select **Use this game folder** at the installation root first.
4. For Steam, keep `steamapps/appmanifest_<id>.acf` next to `steamapps/common/`. DroidDeck checks the manifest against the game directory. A detected or manually supplied AppID can identify the game. Steam still controls ownership and launch eligibility.

Refresh the entry in the game editor after moving or updating files. Launching from DroidDeck also checks the remote directory. Avoid changing remote files while playing.

## Where data lives

- The guest sees a sparse directory under `/mnt/ddremote/<uuid>/<name>`. Unmodified files use read-only Android proxy descriptors. The memory budget for remote reads defaults to 32 MiB. Disabling this cache leaves local writes enabled.
- Modified files, new files and deletion markers live in app-private storage under `remote-overlays/<uuid>/`. Hard links expose the local files in the guest directory without storing their contents twice. Local changes take precedence on refresh. There is no upload or synchronization.
- Removing a game retains its private overlay. Importing it again creates a new UUID. There is no automatic reattachment or recovery UI. Clearing app data or uninstalling the app removes private files, including any saves written there.

## File semantics and limits

The first writable open that preserves existing content copies the entire file. Copies above 16 MiB fail with `EFBIG`. Explicit truncation skips the download. The service checks size and, when available, version before publishing a completed copy. Startup and subsequent mutations replay interrupted operations. Refresh stages a new directory and keeps the previous tree for recovery. The two directory moves can leave a brief gap for concurrent readers.

The 256 MiB limit per game counts logical file lengths. The service and guest serialize copies and intercepted file growth with a shared lock. Common write, positional write, vector write and truncate paths return `ENOSPC` on growth past the limit. This is a best-effort application limit. Direct kernel calls, internal library writes and other unhooked operations can bypass it. Filesystem metadata and deleted files still held open can consume additional space.

The local filesystem must support hard links and open file description locks. Directory renames, cross-game moves, writable mappings of remote resources, chunk-level copy-on-write and offline play are outside this implementation.

## Implementation

Storage providers supply read-only directory listings and random-access files. The SMB backend uses libsmb2 with a single asynchronous connection per library. The adaptive reader, memory cache and file overlay operate above the provider API. The app serves requests over a same-UID local socket. Guest hooks preserve file identity for Wine and send namespace changes to the app. Local files use regular descriptors.
