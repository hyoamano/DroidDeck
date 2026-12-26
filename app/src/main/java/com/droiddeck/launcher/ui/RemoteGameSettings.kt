package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.RemoteGames
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RemoteGameSettings(folder: File, onChanged: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val games = remember(app) { RemoteGames(app) }
    var steam by remember(folder) { mutableStateOf(games.info(folder)) }
    val info = steam ?: return
    val scope = rememberCoroutineScope()
    var busy by remember(folder) { mutableStateOf(false) }
    var message by remember(folder) { mutableStateOf<Int?>(null) }
    var editing by remember(folder) { mutableStateOf(false) }

    fun update(manual: String?) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                steam = withContext(Dispatchers.IO) {
                    games.update(folder, manual) { ensureActive() }
                }
                message = if (manual == null) R.string.remote_refreshed else R.string.remote_saved
                onChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = if (manual == null) R.string.remote_refresh_failed else R.string.remote_save_failed
            } finally {
                busy = false
            }
        }
    }

    val value = info.manual?.toString() ?: info.detected?.let { stringResource(R.string.remote_detected, it.toString()) }
        ?: stringResource(R.string.remote_auto)
    PickerRow(null, stringResource(R.string.remote_appid), value, enabled = !busy) { editing = true }
    info.installed?.let { build ->
        Text(stringResource(R.string.remote_manifest, build.appId, build.buildId),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    SecondaryButton(stringResource(R.string.remote_refresh), !busy, compact = true, modifier = Modifier.testTag("remote-refresh")) {
        update(null)
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    message?.let {
        val error = it == R.string.remote_refresh_failed || it == R.string.remote_save_failed
        Text(stringResource(it), style = MaterialTheme.typography.bodySmall,
            color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (editing) {
        var id by remember { mutableStateOf(info.manual?.toString().orEmpty()) }
        val shown = rememberShown { editing = false }
        val close = { shown.targetState = false }
        AppDialog(shown, close, "remoteSteamId", wide = false) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                DialogTitleRow(stringResource(R.string.remote_appid), close)
                Text(stringResource(R.string.remote_appid_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
                val valid = RemoteGames.validAppId(id)
                OutlinedTextField(id, { id = it }, Modifier.fillMaxWidth().testTag("remote-appid"), singleLine = true,
                    isError = !valid, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text(stringResource(R.string.remote_appid)) },
                    placeholder = { Text(info.detected?.toString() ?: stringResource(R.string.remote_auto)) })
                if (!valid) Text(stringResource(R.string.remote_invalid_id), color = MaterialTheme.colorScheme.error)
                PrimaryButton(stringResource(R.string.common_ok), enabled = valid && !busy, modifier = Modifier.testTag("remote-save-id")) {
                    update(id.trim())
                    close()
                }
            }
        }
    }
}
