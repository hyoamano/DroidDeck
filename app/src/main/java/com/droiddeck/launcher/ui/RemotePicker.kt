package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.remote.RemoteLibraries
import com.droiddeck.launcher.remote.RemoteProtocol
import java.io.File

@Composable
internal fun RemotePickerButton(onAdded: (File) -> Unit) {
    var open by remember { mutableStateOf(false) }
    SecondaryButton(stringResource(R.string.remote_library), compact = true) { open = true }
    if (open) RemotePicker(onBack = { open = false }, onAdded = onAdded)
}

@Composable
private fun RemotePicker(onBack: () -> Unit, onAdded: (File) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = remember(context, scope) { RemotePickerState(RemoteLibraries(context), scope) }
    LaunchedEffect(state) { state.load() }
    RemotePickerDialog(state, onBack, onAdded)
}

@Composable
internal fun RemotePickerDialog(state: RemotePickerState, onBack: () -> Unit, onAdded: (File) -> Unit) {
    val shown = rememberShown(onBack)
    val close = { shown.targetState = false }
    val back = { state.back(close) }
    AppDialog(shown, close, "remoteLibrary", wide = false, back = back) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            DialogTitleRow(stringResource(R.string.remote_library), close)
            PickerRow(Icons.AutoMirrored.Outlined.ArrowBack, "..", null, enabled = !state.busy, onClick = back)
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            when (val page = state.page) {
                is RemotePage.Add -> RemoteConnectionForm(page.protocol, state.busy) { state.save(page.protocol, it) }
                RemotePage.Libraries -> RemoteLibraryList(state)
                is RemotePage.Folder -> RemoteFolderList(page, state, onAdded)
            }
        }
    }
}

@Composable
private fun RemoteLibraryList(state: RemotePickerState) {
    Text(stringResource(R.string.remote_intro), color = MaterialTheme.colorScheme.onSurfaceVariant)
    for (protocol in state.protocols) {
        PickerRow(Icons.Filled.Add, stringResource(R.string.remote_add, protocol.name), null,
            enabled = !state.busy, accent = true) { state.add(protocol) }
    }
    for (item in state.libraries) {
        PickerRow(Icons.Outlined.Folder, item.label, null, enabled = !state.busy) { state.browse(item) }
        SecondaryButton(stringResource(R.string.remote_forget), !state.busy, compact = true) { state.forget(item) }
    }
}

@Composable
private fun RemoteFolderList(folder: RemotePage.Folder, state: RemotePickerState, onAdded: (File) -> Unit) {
    Text("${folder.library.label}/${folder.path}", color = MaterialTheme.colorScheme.onSurface,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
    val hint = if (folder.root == null) R.string.remote_choose_folder else R.string.remote_choose_exe
    Text(stringResource(hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (folder.root == null) {
        PrimaryButton(stringResource(R.string.remote_use_folder), enabled = !state.busy) { state.chooseRoot(folder) }
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
        items(folder.entries) { entry ->
            val icon = if (entry.directory) Icons.Outlined.Folder else Icons.AutoMirrored.Outlined.InsertDriveFile
            PickerRow(icon, entry.name, null, file = !entry.directory, enabled = !state.busy) {
                state.select(folder, entry, onAdded)
            }
        }
    }
}

@Composable
private fun RemoteConnectionForm(protocol: RemoteProtocol, busy: Boolean, connect: (Map<String, String>) -> Unit) {
    var values by remember(protocol) { mutableStateOf(emptyMap<String, String>()) }
    for (field in protocol.fields) {
        OutlinedTextField(
            values[field.key].orEmpty(), { values = values + (field.key to it) },
            Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
            label = { Text(stringResource(field.label)) },
            visualTransformation = if (field.secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = if (field.secret) KeyboardOptions(keyboardType = KeyboardType.Password) else KeyboardOptions.Default,
        )
    }
    PrimaryButton(stringResource(R.string.remote_connect), enabled = !busy && protocol.complete(values)) { connect(values) }
}
