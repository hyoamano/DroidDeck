package com.droiddeck.launcher.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.droiddeck.launcher.R
import com.droiddeck.launcher.remote.RemoteEntry
import com.droiddeck.launcher.remote.RemoteLibraries
import com.droiddeck.launcher.remote.RemoteLibrary
import com.droiddeck.launcher.remote.RemoteProtocol
import com.droiddeck.launcher.remote.childPath
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface RemotePage {
    data object Libraries : RemotePage
    class Add(val protocol: RemoteProtocol) : RemotePage
    data class Folder(
        val library: RemoteLibrary,
        val path: String,
        val entries: List<RemoteEntry>,
        val root: String? = null,
    ) : RemotePage
}

internal class RemotePickerState(private val catalog: RemoteLibraries, private val scope: CoroutineScope) {
    val protocols = catalog.protocols
    var libraries by mutableStateOf(emptyList<RemoteLibrary>())
        private set
    var page by mutableStateOf<RemotePage>(RemotePage.Libraries)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<Int?>(null)
        private set

    private fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: RemoteLibraries.DuplicateGame) {
                error = R.string.remote_duplicate
            } catch (_: RemoteLibraries.RuntimeUnavailable) {
                error = R.string.remote_runtime
            } catch (_: Exception) {
                error = R.string.remote_error
            } finally {
                busy = false
            }
        }
    }

    fun load() = work {
        libraries = withContext(Dispatchers.IO) { catalog.libraries() }
    }

    fun add(protocol: RemoteProtocol) {
        error = null
        page = RemotePage.Add(protocol)
    }

    fun save(protocol: RemoteProtocol, values: Map<String, String>) = work {
        libraries = withContext(Dispatchers.IO) {
            catalog.add(protocol.id, values)
            catalog.libraries()
        }
        page = RemotePage.Libraries
    }

    fun forget(item: RemoteLibrary) = work {
        if (withContext(Dispatchers.IO) { catalog.forget(item) }) {
            libraries = libraries.filterNot { it.id == item.id }
        } else error = R.string.remote_in_use
    }

    fun browse(library: RemoteLibrary, path: String = "", root: String? = null) = work {
        val entries = withContext(Dispatchers.IO) { catalog.browse(library, path) }
        page = RemotePage.Folder(library, path, entries, root)
    }

    fun chooseRoot(folder: RemotePage.Folder) {
        page = folder.copy(root = folder.path)
    }

    fun select(folder: RemotePage.Folder, entry: RemoteEntry, onAdded: (File) -> Unit) {
        val path = childPath(folder.path, entry.name)
        if (entry.directory) {
            browse(folder.library, path, folder.root)
        } else work {
            val result = withContext(Dispatchers.IO) {
                catalog.importGame(folder.library, folder.root ?: folder.path, path) { ensureActive() }
            }
            onAdded(result)
        }
    }

    fun back(close: () -> Unit) {
        if (busy) return
        error = null
        when (val current = page) {
            RemotePage.Libraries -> close()
            is RemotePage.Add -> page = RemotePage.Libraries
            is RemotePage.Folder -> when {
                current.root == current.path -> page = current.copy(root = null)
                current.path.isEmpty() -> page = RemotePage.Libraries
                else -> browse(current.library, current.path.substringBeforeLast('/', ""), current.root)
            }
        }
    }
}
