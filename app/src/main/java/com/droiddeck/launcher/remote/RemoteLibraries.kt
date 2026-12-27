package com.droiddeck.launcher.remote

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.droiddeck.launcher.frontend.AddedExes
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.remote.overlay.RemoteOverlay
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.NativeGuest
import com.droiddeck.launcher.session.SessionPrefs
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

internal data class RemoteTarget(val library: String, val path: String, val placeholder: File)

internal class RemoteLibraries(context: Context, private val onRecoveryFailure: () -> Unit = {}) {
    private val app = context.applicationContext
    val prefs = app.getSharedPreferences("remote_libraries", Context.MODE_PRIVATE)
    private val connections = RemoteConnections(prefs)
    private val mount = File(LinuxRuntime.rootDir(app), RemoteTree.MOUNT)

    private fun validMount() = mount.canonicalFile == File(LinuxRuntime.rootDir(app).canonicalFile, RemoteTree.MOUNT)

    fun hasGames() = prefs.all.keys.any { it.startsWith("game.") }

    fun observeGames(onChange: (Boolean) -> Unit): Closeable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key.startsWith("game.")) onChange(hasGames())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return Closeable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val protocols get() = connections.protocols

    fun libraries() = connections.libraries()

    fun add(protocol: String, values: Map<String, String>) = connections.add(protocol, values)

    fun connect(id: String, reads: RemoteReadContext = RemoteReadContext()) = connections.connect(id, reads)

    fun browse(library: RemoteLibrary, path: String) =
        connect(library.id).use { it.list(path) }
            .filter { it.directory || it.name.endsWith(".exe", true) }
            .sortedWith(compareByDescending<RemoteEntry> { it.directory }.thenBy { it.name.lowercase() })

    private fun games(): Map<String, JSONObject> = buildMap {
        for ((key, value) in prefs.all) {
            if (!key.startsWith("game.") || !validSegment(key.removePrefix("game.")) || value !is String) continue
            val game = runCatching {
                JSONObject(value).also {
                    require(validSegment(it.getString("name")) && it.getString("library").isNotBlank())
                    checkedPath(it.getString("root"), allowRoot = true)
                    if (it.has("exe")) checkedPath(it.getString("exe"))
                }
            }.getOrNull() ?: continue
            put(key, game)
        }
    }

    fun forget(library: RemoteLibrary): Boolean = synchronized(changes) {
        if (games().values.any { it.getString("library") == library.id }) return false
        connections.remove(library.id)
    }

    class DuplicateGame : Exception()
    class RuntimeUnavailable : Exception()

    private fun JSONObject.gameRoot(): String {
        val root = getString("root")
        return if (root.isEmpty() && !optBoolean("shareRoot")) optString("exe").substringBefore('/', "") else root
    }

    private fun record(folder: File): JSONObject? {
        if (!AddedGames.remoteFolder(app, folder)) return null
        val data = prefs.getString("game.${folder.parentFile!!.name}", null) ?: return null
        return runCatching { JSONObject(data).takeIf { it.getString("name") == folder.name } }.getOrNull()
    }

    private fun JSONObject.steam() = RemoteSteam(
        optInt("manual").takeIf { it > 0 }, optInt("detected").takeIf { it > 0 }, optJSONObject("manifest"),
    )

    private fun JSONObject.updateSteam(steam: RemoteSteam) =
        put("detected", steam.detected).put("manifest", steam.manifest)

    fun steam(folder: File): RemoteSteam? = record(folder)?.steam()

    fun setAppId(folder: File, text: String) = synchronized(changes) {
        val game = requireNotNull(record(folder))
        val id = if (text.isBlank()) null else requireNotNull(RemoteSteam.parse(text))
        game.put("manual", id)
        check(prefs.edit().putString("game.${folder.parentFile!!.name}", game.toString()).commit())
    }

    private fun overlay(folder: File): RemoteOverlay {
        val base = folder.parentFile!!
        require(validMount() && base.parentFile == mount && validSegment(base.name) && validSegment(folder.name))
        val root = File(app.filesDir.canonicalFile, "remote-overlays")
        return RemoteOverlay(File(root, base.name), File(mount.canonicalFile, "${base.name}/${folder.name}"))
    }

    @Volatile var recoveryFailures: Set<String> = emptySet()
        private set

    fun recover() {
        recoverCatalog(replayOverlays = true)
    }

    fun recoverCatalog(entries: List<AddedExes.Entry>? = null, replayOverlays: Boolean = false): Boolean {
        val records = games()
        if (records.isEmpty()) {
            recoveryFailures = emptySet()
            return false
        }
        val failures = mutableSetOf<String>()
        var changed = false
        val registered = (entries ?: AddedExes.list(app)).mapTo(HashSet()) { it.folder }
        val removed = SessionPrefs.removedAddedGames(app).toSet()
        for ((key, saved) in records) {
            val base = File(mount, key.removePrefix("game."))
            val folder = File(base, saved.getString("name"))
            if (!replayOverlays && folder.path !in removed && folder.path in registered &&
                base.name !in recoveryFailures && !prefs.contains("refresh.${base.name}")) continue
            try {
                if (folder.path in removed) {
                    removeGame(folder)
                    changed = true
                    continue
                }
                overlay(folder).locked {
                    synchronized(changes) {
                        val game = record(folder) ?: return@synchronized
                        val root = game.gameRoot()
                        val target = if (game.getString("root").isEmpty() && root.isNotEmpty()) File(folder, checkedPath(root)) else folder
                        require(target.canonicalFile == File(mount.canonicalFile, target.relativeTo(mount).path))
                        restoreView(folder, target, File(mount, ".previous-${base.name}"))
                        if (folder.path !in registered) {
                            restoreRegistration(folder, game)
                            changed = true
                        }
                    }
                }
            } catch (e: Exception) {
                failures += base.name
                Log.w("RemoteFiles", "Recovery failed for ${base.name} (${e.javaClass.simpleName})")
            }
        }
        recoveryFailures = failures
        return changed
    }

    private fun selectedExe(folder: File, target: File, game: JSONObject): File? {
        fun valid(path: String): File? {
            if (!path.startsWith(target.path + "/") || !path.endsWith(".exe", true)) return null
            if (!path.substring(target.path.length + 1).split('/').all(::validSegment)) return null
            val file = File(path)
            return file.takeIf { it.canonicalFile == File(mount.canonicalFile, it.relativeTo(mount).path) }
        }
        return valid(SessionPrefs.addedGameExe(app, folder.path)) ?: valid(folder.path + "/" + game.optString("exe"))
    }

    private fun restoreRegistration(folder: File, game: JSONObject) {
        if (folder.path in SessionPrefs.removedAddedGames(app)) return
        val target = if (game.getString("root").isEmpty()) File(folder, game.gameRoot()) else folder
        val exe = selectedExe(folder, target, game) ?: return
        if (!exe.isFile || AddedGames.guestPath(app, exe) == null) return
        if (SessionPrefs.addedGameExe(app, folder.path) != exe.path) SessionPrefs.setAddedGameExe(app, folder.path, exe.path)
        AddedExes.putIfAbsent(app, AddedExes.Entry(folder.path, exe.path))
    }

    private fun restoreView(folder: File, target: File, backup: File) {
        val base = folder.parentFile!!
        val pending = "refresh.${base.name}"
        val rollback = prefs.contains(pending)
        if (backup.exists()) {
            require(!Files.isSymbolicLink(backup.toPath()) && backup.isDirectory)
            if (rollback && target.exists()) {
                Files.move(target.toPath(), File(base, ".import-${UUID.randomUUID()}").toPath())
            }
            if (target.exists()) removeTree(backup) else Files.move(backup.toPath(), target.toPath())
        } else if (rollback && !prefs.getBoolean(pending, false) && target.exists()) {
            removeTree(target)
            check(!target.exists())
        }
        if (rollback) check(prefs.edit().remove(pending).commit())
        base.listFiles()?.filter { it.name.startsWith(".import-") && it != folder }?.forEach(::removeTree)
    }

    fun <T> modify(request: String, action: RemoteOverlay.(String, String, String) -> T): T {
        val (id, name, path) = checkedPath(request).split('/', limit = 3)
        check(id !in recoveryFailures)
        val folder = File(mount, "$id/$name")
        requireNotNull(record(folder))
        return overlay(folder).locked(onIncomplete = {
            synchronized(changes) {
                recoveryFailures = recoveryFailures + id
                onRecoveryFailure()
            }
        }) {
            check(id !in recoveryFailures && !prefs.contains("refresh.$id"))
            val game = requireNotNull(record(folder))
            action(path, game.getString("library"), game.getString("root"))
        }
    }

    fun refresh(folder: File, checkActive: () -> Unit = {}) {
        val game = requireNotNull(record(folder))
        connect(game.getString("library")).use { refreshFrom(folder, it, checkActive) }
    }

    internal fun refreshFrom(folder: File, storage: RemoteStorage, checkActive: () -> Unit = {}) {
        val game = requireNotNull(record(folder))
        val base = folder.parentFile!!
        val root = game.gameRoot()
        val legacy = game.getString("root").isEmpty() && root.isNotEmpty()
        val target = if (legacy) File(folder, root) else folder
        require(validMount() && target.canonicalFile == File(mount.canonicalFile, target.relativeTo(mount).path))
        val selected = selectedExe(folder, target, game) ?: throw IOException("Executable unavailable")
        val exe = selected.relativeTo(target).invariantSeparatorsPath
        val canMove = !legacy && root.isNotEmpty() && '/' !in root && game.steam().appId != null
        var location = root
        val index = try {
            RemoteTree.scan(storage, root, checkActive).also { remote ->
                if (canMove && remote.files.isEmpty()) overlay(folder).locked { merge(remote).requireExecutable(exe) }
            }
        } catch (error: IOException) {
            checkActive()
            if (!canMove || storage.list("").any { it.name.equals(root, true) }) throw error
            location = "steamapps/common/$root"
            RemoteTree.scan(storage, location, checkActive)
        }
        val scanned = RemoteSteam.detect(storage, location, index, exe, checkActive)
        val moved = location != root
        if (moved && (scanned.installed == null || scanned.appId != game.steam().appId)) {
            throw IOException("Moved game has no matching Steam installation")
        }
        overlay(folder).locked {
            val backup = File(mount, ".previous-${base.name}")
            restoreView(folder, target, backup)
            val merged = merge(index, if (legacy) "$root/" else "")
            merged.requireExecutable(exe)
            val staging = if (merged.matches(target)) null else merged.stage(base, checkActive)
            try {
                synchronized(changes) {
                    checkActive()
                    val current = requireNotNull(record(folder))
                    check(current.gameRoot() == root)
                    check(selectedExe(folder, target, current) == selected)
                    if (moved) {
                        check(current.steam().appId == scanned.appId)
                        checkNew(current.getString("library"), location)
                        current.put("root", location)
                    }
                    check(validMount() && target.canonicalFile == File(mount.canonicalFile, target.relativeTo(mount).path))
                    val previous = current.steam()
                    val changed = moved || scanned.detected != previous.detected || scanned.manifest.toString() != previous.manifest.toString()
                    if (changed) current.updateSteam(scanned)
                    if (staging != null || changed) publishView(folder, target, backup, staging, current)
                }
                if (backup.exists()) removeTree(backup)
            } finally {
                if (staging?.exists() == true) staging.deleteRecursively()
            }
        }
    }

    private fun publishView(folder: File, target: File, backup: File, staging: File?, game: JSONObject) {
        val id = folder.parentFile!!.name
        val pending = "refresh.$id"
        val key = "game.$id"
        val before = requireNotNull(prefs.getString(key, null))
        val existed = target.exists()
        try {
            if (staging != null) {
                // The old route remains authoritative until the same commit clears the rollback marker.
                check(prefs.edit().putBoolean(pending, existed).commit())
                if (existed) Files.move(target.toPath(), backup.toPath())
                Files.move(staging.toPath(), target.toPath())
            }
            if (!prefs.edit().putString(key, game.toString()).remove(pending).commit()) {
                val restore = prefs.edit().putString(key, before)
                if (staging != null) restore.putBoolean(pending, existed)
                restore.commit()
                throw IOException("Remote refresh commit failed")
            }
        } catch (error: Exception) {
            restoreView(folder, target, backup)
            throw error
        }
    }

    fun gameName(folder: File): String? = synchronized(changes) {
        if (prefs.contains("refresh.${folder.parentFile?.name}")) return null
        runCatching { record(folder)?.gameRoot()?.substringAfterLast('/')?.ifEmpty { folder.name } }.getOrNull()
    }

    private fun checkNew(library: String, root: String) {
        check(connections.contains(library))
        if (games().values.any { it.getString("library") == library && it.gameRoot() == root }) {
            throw DuplicateGame()
        }
    }

    fun importGame(library: RemoteLibrary, root: String?, path: String, checkActive: () -> Unit): File {
        if (!LinuxRuntime.isInstalled(app) || !NativeGuest.nextSession(app)) throw RuntimeUnavailable()
        return importFrom(library, root, path, checkActive) { connect(library.id) }
    }

    internal fun importFrom(
        library: RemoteLibrary, selectedRoot: String?, path: String, checkActive: () -> Unit,
        openStorage: () -> RemoteStorage,
    ): File {
        checkedPath(path)
        require(selectedRoot.isNullOrEmpty() || path.startsWith("$selectedRoot/"))
        val root = RemoteSteam.gameRoot(path) ?: selectedRoot ?: path.substringBeforeLast('/', "")
        recoverCatalog()
        checkNew(library.id, root)
        val relative = if (root.isEmpty()) path else path.removePrefix("$root/")
        val name = (if (root.isEmpty()) library.label else root).substringAfterLast('/')
        require(validSegment(name))
        val id = UUID.randomUUID().toString()
        val base = File(mount, id)
        val folder = File(base, name)
        check(validMount())
        check(base.mkdirs())
        val game = try {
            var detected = RemoteSteam()
            val exe = openStorage().use { storage ->
                RemoteTree.create(storage, root, relative, folder, checkActive = checkActive, onScanned = { index ->
                    detected = RemoteSteam.detect(storage, root, index, relative, checkActive)
                })
            }
            synchronized(changes) {
                checkActive()
                checkNew(library.id, root)
                val record = JSONObject().put("library", library.id).put("root", root).put("name", name).put("exe", relative)
                    .updateSteam(detected)
                if (root.isEmpty()) record.put("shareRoot", true)
                try {
                    check(prefs.edit().putString("game.$id", record.toString()).commit())
                    AddedGames.registerRemote(app, folder, exe)
                } catch (e: Exception) {
                    prefs.edit().remove("game.$id").commit()
                    AddedExes.drop(app, folder.path)
                    throw e
                }
            }
        } catch (e: Exception) {
            removeTree(base)
            throw e
        }
        AddedGames.publishRemote(app, game)
        return folder
    }

    fun resolve(request: String): RemoteTarget = resolve(request) { it }

    fun <T> resolve(request: String, read: (RemoteTarget) -> T): T = synchronized(changes) {
        val parts = checkedPath(request).split('/', limit = 3)
        require(parts.size == 3)
        check(parts[0] !in recoveryFailures && !prefs.contains("refresh.${parts[0]}"))
        val game = JSONObject(requireNotNull(prefs.getString("game.${parts[0]}", null)))
        require(parts[1] == game.getString("name"))
        val file = File(mount, request)
        require(validMount() && file.isFile && file.canonicalFile == File(mount.canonicalFile, request))
        val root = game.getString("root")
        read(RemoteTarget(game.getString("library"), if (root.isEmpty()) parts[2] else "$root/${parts[2]}", file))
    }

    fun removeGame(folder: File) {
        val base = folder.parentFile ?: return
        if (record(folder) == null) return
        overlay(folder).locked {
            synchronized(changes) {
                if (record(folder) == null) return@locked
                check(prefs.edit().remove("game.${base.name}").remove("refresh.${base.name}").commit())
                AddedExes.drop(app, folder.path)
            }
            removeTree(base)
            removeTree(File(mount, ".previous-${base.name}"))
        }
    }

    private fun removeTree(base: File) {
        val path = base.relativeTo(mount).path
        checkedPath(path)
        if (validMount() && base.isDirectory && base.canonicalFile == File(mount.canonicalFile, path)) {
            java.nio.file.Files.walk(base.toPath()).use { files ->
                files.sorted(Comparator.reverseOrder()).forEach { it.toFile().delete() }
            }
        }
    }

    private companion object {
        val changes = Any()
    }
}
