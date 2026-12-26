package com.droiddeck.launcher.remote

import android.content.Context
import android.content.SharedPreferences
import com.droiddeck.launcher.frontend.AddedExes
import com.droiddeck.launcher.frontend.AddedGames
import com.droiddeck.launcher.remote.overlay.RemoteOverlay
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.NativeGuest
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

internal data class RemoteTarget(val library: String, val path: String, val placeholder: File)

internal class RemoteLibraries(context: Context) {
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

    private fun games() = prefs.all.keys.filter { it.startsWith("game.") }.associateWith {
        JSONObject(requireNotNull(prefs.getString(it, null)))
    }

    fun forget(library: RemoteLibrary): Boolean = synchronized(changes) {
        if (games().values.any { it.getString("library") == library.id }) return false
        connections.remove(library.id)
    }

    class DuplicateGame : Exception()
    class RuntimeUnavailable : Exception()

    private fun gameRoot(root: String, exe: String) = root.ifEmpty { exe.substringBefore('/', "") }

    private fun JSONObject.gameRoot() = gameRoot(getString("root"), optString("exe"))

    private fun record(folder: File): JSONObject? {
        if (!AddedGames.remoteFolder(app, folder)) return null
        val data = prefs.getString("game.${folder.parentFile!!.name}", null) ?: return null
        return JSONObject(data).takeIf { it.getString("name") == folder.name }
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

    fun recover() {
        for ((key, game) in games()) {
            val base = File(mount, key.removePrefix("game."))
            val folder = File(base, game.getString("name"))
            val root = game.gameRoot()
            val target = if (game.getString("root").isEmpty() && root.isNotEmpty()) File(folder, checkedPath(root)) else folder
            val backup = File(mount, ".previous-${base.name}")
            overlay(folder).locked {
                require(target.canonicalFile == File(mount.canonicalFile, target.relativeTo(mount).path))
                restoreView(folder, target, backup)
            }
        }
    }

    private fun restoreView(folder: File, target: File, backup: File) {
        if (backup.exists()) {
            require(!Files.isSymbolicLink(backup.toPath()) && backup.isDirectory)
            if (target.exists()) removeTree(backup) else Files.move(backup.toPath(), target.toPath())
        }
        folder.parentFile!!.listFiles()?.filter { it.name.startsWith(".import-") && it != folder }?.forEach(::removeTree)
    }

    fun <T> modify(request: String, action: RemoteOverlay.(String, String, String) -> T): T {
        val (id, name, path) = checkedPath(request).split('/', limit = 3)
        val folder = File(mount, "$id/$name")
        requireNotNull(record(folder))
        return overlay(folder).locked {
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
        val relative = game.getString("exe")
        val legacy = game.getString("root").isEmpty() && root.isNotEmpty()
        val target = if (legacy) File(folder, root) else folder
        val exe = if (legacy) relative.removePrefix("$root/") else relative
        require(validMount() && target.canonicalFile == File(mount.canonicalFile, target.relativeTo(mount).path))
        var location = root
        val index = try {
            RemoteTree.scan(storage, root, exe, checkActive)
        } catch (error: IOException) {
            checkActive()
            if (legacy || root.isEmpty() || '/' in root || game.steam().appId == null ||
                storage.list("").any { it.name.equals(root, true) }) throw error
            location = "steamapps/common/$root"
            RemoteTree.scan(storage, location, exe, checkActive)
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
            val staging = if (merged.matches(target)) null else merged.stage(base, checkActive)
            try {
                synchronized(changes) {
                    checkActive()
                    val current = requireNotNull(record(folder))
                    check(current.gameRoot() == root)
                    if (moved) {
                        check(current.steam().appId == scanned.appId)
                        checkNew(current.getString("library"), location)
                        current.put("root", location)
                    }
                    check(validMount() && target.canonicalFile == File(mount.canonicalFile, target.relativeTo(mount).path))
                    if (staging != null) {
                        if (target.exists()) Files.move(target.toPath(), backup.toPath())
                        try {
                            Files.move(staging.toPath(), target.toPath())
                        } catch (e: Exception) {
                            if (backup.exists()) Files.move(backup.toPath(), target.toPath())
                            throw e
                        }
                    }
                    val previous = current.steam()
                    if (moved || scanned.detected != previous.detected || scanned.manifest.toString() != previous.manifest.toString()) {
                        current.updateSteam(scanned)
                        check(prefs.edit().putString("game.${base.name}", current.toString()).commit())
                    }
                    if (backup.exists()) removeTree(backup)
                }
            } finally {
                if (staging?.exists() == true) staging.deleteRecursively()
            }
        }
    }

    fun gameName(folder: File): String {
        val record = prefs.getString("game.${folder.parentFile?.name}", null) ?: return folder.name
        return JSONObject(record).gameRoot().substringAfterLast('/').ifEmpty { folder.name }
    }

    private fun checkNew(library: String, root: String) {
        check(connections.contains(library))
        if (games().values.any { it.getString("library") == library && it.gameRoot() == root }) {
            throw DuplicateGame()
        }
    }

    fun importGame(library: RemoteLibrary, root: String, path: String, checkActive: () -> Unit): File {
        if (!LinuxRuntime.isInstalled(app) || !NativeGuest.nextSession(app)) throw RuntimeUnavailable()
        return importFrom(library, root, path, checkActive) { connect(library.id) }
    }

    internal fun importFrom(
        library: RemoteLibrary, selectedRoot: String, path: String, checkActive: () -> Unit,
        openStorage: () -> RemoteStorage,
    ): File {
        checkedPath(path)
        require(selectedRoot.isEmpty() || path.startsWith("$selectedRoot/"))
        val root = RemoteSteam.gameRoot(path) ?: gameRoot(selectedRoot, path)
        checkNew(library.id, root)
        val relative = if (root.isEmpty()) path else path.removePrefix("$root/")
        val name = (if (root.isEmpty()) library.label else root).substringAfterLast('/')
        require(validSegment(name))
        val id = UUID.randomUUID().toString()
        val base = File(mount, id)
        val folder = File(base, name)
        check(validMount())
        check(base.mkdirs())
        try {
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
                check(prefs.edit().putString("game.$id", record.toString()).commit())
                try {
                    AddedGames.registerRemote(app, folder, exe)
                } catch (e: Exception) {
                    prefs.edit().remove("game.$id").commit()
                    AddedExes.drop(app, folder.path)
                    throw e
                }
            }
            return folder
        } catch (e: Exception) {
            removeTree(base)
            throw e
        }
    }

    fun resolve(request: String): RemoteTarget {
        val parts = checkedPath(request).split('/', limit = 3)
        require(parts.size == 3)
        val game = JSONObject(requireNotNull(prefs.getString("game.${parts[0]}", null)))
        require(parts[1] == game.getString("name"))
        val file = File(mount, request)
        require(validMount() && file.isFile && file.canonicalFile == File(mount.canonicalFile, request))
        val root = game.getString("root")
        return RemoteTarget(game.getString("library"), if (root.isEmpty()) parts[2] else "$root/${parts[2]}", file)
    }

    fun removeGame(folder: File) {
        val base = folder.parentFile ?: return
        if (record(folder) == null) return
        overlay(folder).locked {
            synchronized(changes) {
                if (record(folder) == null) return@synchronized
                check(prefs.edit().remove("game.${base.name}").commit())
                AddedExes.drop(app, folder.path)
                removeTree(base)
            }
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
