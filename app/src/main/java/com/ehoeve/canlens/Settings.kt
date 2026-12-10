package com.ehoeve.canlens

import com.ehoeve.canlens.core.RemoteControl
import com.ehoeve.canlens.core.NamingProvider

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import com.ehoeve.canlens.core.LocalFile
import com.ehoeve.canlens.core.RecordingUpload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

/** Naming fallback chain and the local API for an assistant in Termux. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(model: AppModel, onClose: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var car by remember { mutableStateOf(model.carName) }
    var keyDraft by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Settings", style = MaterialTheme.typography.titleLarge)

            SectionTitle("Naming")
            OutlinedTextField(car, { car = it; model.setCar(it) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("The car") },
                placeholder = { Text("Tesla Model Y") })
            Hint("Told with what the model is asked, as a hint for what the fields mean. Left blank, it isn't told.")
            Hint("Entries are tried in order. On rate limits, exhausted credits or a bad key, the next entry is used. Several keys of the same provider are fine.")

            val chain = model.namingChain
            chain.forEachIndexed { index, entry ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${index + 1}. ${entry.provider.label}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { model.moveNamingEntry(entry.id, -1) }, enabled = index > 0) { Text("Up") }
                        TextButton(onClick = { model.moveNamingEntry(entry.id, 1) }, enabled = index < chain.lastIndex) { Text("Down") }
                        TextButton(onClick = { model.removeNamingEntry(entry.id); keyDraft = keyDraft - entry.id }) { Text("Remove") }
                    }
                    var modelId by remember(entry.id, entry.model) { mutableStateOf(entry.model) }
                    OutlinedTextField(
                        modelId,
                        { modelId = it; model.updateNamingEntry(entry.id, model = it) },
                        Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Model") },
                        placeholder = { Text(entry.provider.defaultModel.ifBlank { "model id" }) },
                    )
                    if (entry.provider == NamingProvider.CUSTOM) {
                        var base by remember(entry.id, entry.baseUrl) { mutableStateOf(entry.baseUrl) }
                        OutlinedTextField(
                            base,
                            { base = it; model.updateNamingEntry(entry.id, baseUrl = it) },
                            Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("Base URL") },
                            placeholder = { Text("https://api.groq.com/openai/v1") },
                        )
                        Hint("OpenAI-compatible root; /chat/completions is added if missing.")
                    } else {
                        Hint("Blank model: ${entry.provider.defaultModel.ifBlank { "(set a model)" }}.")
                    }
                    val hasKey = model.entryKey(entry.id).isNotEmpty()
                    if (hasKey) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Hint("API key kept on this phone, encrypted.", Modifier.weight(1f))
                            TextButton(onClick = {
                                model.setEntryKey(entry.id, "")
                                keyDraft = keyDraft - entry.id
                            }) { Text("Forget it") }
                        }
                    } else {
                        val draft = keyDraft[entry.id].orEmpty()
                        OutlinedTextField(
                            draft,
                            { keyDraft = keyDraft + (entry.id to it) },
                            Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("API key") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        )
                        TextButton(
                            enabled = draft.isNotBlank(),
                            onClick = {
                                model.setEntryKey(entry.id, draft)
                                keyDraft = keyDraft - entry.id
                            },
                        ) { Text("Save key") }
                    }
                }
            }

            Text("Add to the chain", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in listOf(NamingProvider.GEMINI, NamingProvider.OPENROUTER, NamingProvider.MISTRAL)) {
                    FilterChip(selected = false, onClick = { model.addNamingEntry(option) }, label = { Text(option.label) })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in listOf(NamingProvider.CLAUDE, NamingProvider.GROK, NamingProvider.CUSTOM)) {
                    FilterChip(selected = false, onClick = { model.addNamingEntry(option) }, label = { Text(option.label) })
                }
            }
            Hint("Cheap defaults: Gemini gemini-3.5-flash-lite, OpenRouter openrouter/free, Mistral mistral-small-latest. Custom covers Groq, DeepSeek, Cerebras and similar.")

            SectionTitle("Local API")
            Row(Modifier.fillMaxWidth().toggleable(model.apiEnabled, role = Role.Switch) { model.enableApi(it) }, verticalAlignment = Alignment.CenterVertically) {
                Text("Answer an assistant in Termux", Modifier.weight(1f))
                Switch(model.apiEnabled, null)
            }
            Hint("HTTP on this phone's own address [::1]:${LocalApi.PORT}, not reachable from the network. Requests need a token: the read-only one is in " +
                "Download/CANLens/${LocalApi.READ_FILE} while this is on. Any app allowed to read all of Downloads can read it too.")
            if (model.apiEnabled) {
                Row(Modifier.fillMaxWidth().toggleable(model.apiWrites, role = Role.Switch) { model.allowApiWrites(it) }, verticalAlignment = Alignment.CenterVertically) {
                    Text("Allow changes (rename, layout, name, plot, open)", Modifier.weight(1f))
                    Switch(model.apiWrites, null)
                }
                Hint(if (model.apiWrites) "Changes need the full token, in Download/CANLens/${LocalApi.WRITE_FILE} while this is on. Renames and layout changes are written to your DBC files."
                    else "Only looking: renaming signals, changing a layout, naming events and plotting are refused.")
                val tokens = model.apiTokens
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { if (tokens >= 0) clipboard.setText(AnnotatedString(model.apiReadToken)) }) { Text("Copy read token") }
                    if (model.apiWrites) OutlinedButton(onClick = { if (tokens >= 0) clipboard.setText(AnnotatedString(model.apiFullToken)) }) { Text("Copy full token") }
                }
                TextButton(onClick = { model.newApiTokens() }) { Text("Make new tokens") }
                Hint("New tokens lock out whoever had the old ones; the files in Downloads get the new ones.")
            }

            SectionTitle("Remote start")
            Row(Modifier.fillMaxWidth().toggleable(model.remoteEnabled, role = Role.Switch) { model.enableRemote(it) }, verticalAlignment = Alignment.CenterVertically) {
                Text("Let another app start and stop a live recording", Modifier.weight(1f))
                Switch(model.remoteEnabled, null)
            }
            Hint("For a rule in PocketPilot or a similar app: a broadcast to ${context.packageName} with action ${RemoteControl.ACTION_START}, " +
                "${RemoteControl.ACTION_STOP} or ${RemoteControl.ACTION_STATUS} and extra token (below); source comma or dashkit for a start. " +
                "Starting from the background needs CANLens's battery use set to Unrestricted.")
            if (model.remoteEnabled) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { clipboard.setText(AnnotatedString(model.remoteToken)) }) { Text("Copy token") }
                    TextButton(onClick = { model.newRemoteToken() }) { Text("Make a new token") }
                }
            }

            UploadSettings(model)
        }
    }
}

/** Uploading finished recordings to a GitHub release ([Uploads]). */
@Composable
private fun UploadSettings(model: AppModel) {
    val context = LocalContext.current
    var tokenDraft by remember { mutableStateOf("") }
    var waiting by remember { mutableStateOf<List<LocalFile>?>(null) }
    // looked at again when a file is done and when a pass ends
    LaunchedEffect(model.uploadEnabled, Uploads.progress?.done, Uploads.progress == null) { waiting = withContext(Dispatchers.IO) { Uploads.waiting(context) } }

    SectionTitle("Recordings")
    Text("New file every", style = MaterialTheme.typography.titleSmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (mib in RecordingUpload.SPLIT_CHOICES) {
            FilterChip(selected = model.splitMiB == mib, onClick = { model.chooseSplit(mib) },
                label = { Text(if (mib == 0) "As big as it loads" else "$mib MiB") })
        }
    }
    Hint(when (model.splitMiB) {
        25 -> "About 4 minutes of a comma drive: small enough to attach to an AI chat."
        0 -> "Up to GitHub's 2 GiB limit; in practice a file ends when it would be too big for this phone to open whole (about 40 minutes). Slow to open; a failed upload starts the whole file again."
        else -> "About 16 minutes of a comma drive. AI sessions can fetch a file from the GitHub release instead of an attachment."
    } + " A file also ends early when it would be too big for this phone to open. Applies from the next recording.")

    SectionTitle("Recordings upload")
    Row(Modifier.fillMaxWidth().toggleable(model.uploadEnabled, role = Role.Switch) { model.enableUpload(it) }, verticalAlignment = Alignment.CenterVertically) {
        Text("Upload finished recordings to GitHub", Modifier.weight(1f))
        Switch(model.uploadEnabled, null)
    }
    Hint((if (model.uploadCellular) "Uses Wi-Fi when it is available, and cellular otherwise (not while roaming). "
        else "Over Wi-Fi only. ") + "Never while a live stream runs. Each file goes as an asset of a release of the repository below " +
        "(${RecordingUpload.FIRST_TAG}, then a new one such as ${RecordingUpload.FIRST_TAG}-2026-12 when one is nearly full), " +
        "and is deleted from the phone only once the file still matches what was sent and GitHub's sha256 digest matches it. " +
        "The repository must be private. comma-rlogs/ stays on the phone.")
    Row(Modifier.fillMaxWidth().toggleable(model.uploadCellular, role = Role.Switch) { model.allowCellularUpload(it) }, verticalAlignment = Alignment.CenterVertically) {
        Text("Allow uploads over cellular", Modifier.weight(1f))
        Switch(model.uploadCellular, null)
    }
    Hint("Recordings are up to 100 MiB each by default and can use a lot of mobile data.")
    var repo by remember { mutableStateOf(model.uploadRepo) }
    OutlinedTextField(repo, { repo = it; model.changeUploadRepo(it) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Repository") },
        placeholder = { Text(RecordingUpload.DEFAULT_REPO) }, isError = repo.isNotBlank() && !RecordingUpload.validRepo(repo.trim()))
    if (model.uploadToken >= 0 && model.hasGitHubToken) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Hint("GitHub token kept on this phone, encrypted, not in backups. A fine-grained token for only the logs repository, Contents: Read and write, short expiry. That permission also allows pushes, so keep the repository for logs only.", Modifier.weight(1f))
            TextButton(onClick = { model.setGitHubToken("") }) { Text("Forget it") }
        }
    } else {
        OutlinedTextField(tokenDraft, { tokenDraft = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("GitHub token") },
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        TextButton(enabled = tokenDraft.isNotBlank(), onClick = { model.setGitHubToken(tokenDraft); tokenDraft = "" }) { Text("Save token") }
        Hint("A fine-grained personal access token (GitHub › Settings › Developer settings › Fine-grained tokens) for only the logs repository, with Contents: Read and write, and a short expiry. Contents: Read and write also allows pushes, so keep that repository for logs only. The repository must be private.")
    }
    val p = Uploads.progress
    if (p != null) {
        Text(p.file?.let { "Uploading $it" } ?: p.step, style = MaterialTheme.typography.bodyMedium)
        if (p.total > 0) {
            LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
            Hint("${Uploads.mib(p.sent)} of ${Uploads.mib(p.total)}")
        }
        Hint("This run: ${p.done} done, ${p.waiting} waiting" + if (p.failed.isNotEmpty()) ", ${p.failed.size} failed: ${p.failed.take(3).joinToString()}" else "")
    } else {
        val status = Uploads.lastStatus(context)
        if (status.isNotEmpty()) Hint("Last: $status")
    }
    val list = waiting
    when {
        list == null -> { }
        list.isEmpty() -> Hint("Nothing waiting.")
        else -> {
            Hint("Waiting: ${list.size} file${if (list.size == 1) "" else "s"}, ${Uploads.mib(list.sumOf { it.size })}")
            for (f in list.sortedBy { it.relativePath + it.name }.take(5)) Hint("· ${f.name}")
            if (list.size > 5) Hint("· and ${list.size - 5} more")
        }
    }
    if (model.uploadEnabled) OutlinedButton(onClick = { model.uploadNow() }) { Text("Upload now") }
}
