package com.ehoeve.canlens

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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp

/** Naming (Claude or Grok: the car it is told about, the model asked, the key) and the local API for an assistant in Termux. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(model: AppModel, onClose: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var car by remember { mutableStateOf(model.carName) }
    var claudeModel by remember { mutableStateOf(model.claudeModel) }
    var grokModel by remember { mutableStateOf(model.grokModel) }
    var hasClaudeKey by remember { mutableStateOf(model.claudeKey.isNotEmpty()) }
    var hasGrokKey by remember { mutableStateOf(model.grokKey.isNotEmpty()) }
    val provider = model.namingProvider
    val modelId = if (provider == NamingProvider.GROK) grokModel else claudeModel
    val hasKey = if (provider == NamingProvider.GROK) hasGrokKey else hasClaudeKey
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Settings", style = MaterialTheme.typography.titleLarge)

            SectionTitle("Naming")
            OutlinedTextField(car, { car = it; model.setCar(it) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("The car") },
                placeholder = { Text("Tesla Model Y") })
            Hint("Told with what the model is asked, as a hint for what the fields mean. Left blank, it isn't told.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in NamingProvider.entries) {
                    FilterChip(selected = provider == option, onClick = { model.useNamingProvider(option) }, label = { Text(option.label) })
                }
            }
            Hint("Claude (Anthropic) is the default. Grok uses your own key at api.x.ai; the two keys are kept apart.")
            OutlinedTextField(modelId, { id -> if (provider == NamingProvider.GROK) { grokModel = id; model.useGrokModel(id) } else { claudeModel = id; model.useClaudeModel(id) } },
                Modifier.fillMaxWidth(), singleLine = true, label = { Text("Model") },
                placeholder = { Text(provider.defaultModel) })
            Hint(if (provider == NamingProvider.GROK) "The xAI model asked; blank: ${NamingProvider.GROK.defaultModel}."
                else "The Anthropic model asked; blank: ${NamingProvider.CLAUDE.defaultModel}.")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Hint(if (hasKey) "An API key is kept on this phone, encrypted."
                    else "No API key yet: it is asked for the first time ${provider.label} is.", Modifier.weight(1f))
                if (hasKey) TextButton(onClick = {
                    model.namingKey = ""
                    if (provider == NamingProvider.GROK) hasGrokKey = false else hasClaudeKey = false
                }) { Text("Forget it") }
            }

            SectionTitle("Local API")
            Row(Modifier.fillMaxWidth().toggleable(model.apiEnabled, role = Role.Switch) { model.enableApi(it) }, verticalAlignment = Alignment.CenterVertically) {
                Text("Answer an assistant in Termux", Modifier.weight(1f))
                Switch(model.apiEnabled, null)
            }
            Hint("HTTP on this phone's own address [::1]:${LocalApi.PORT}, not reachable from the network. Requests need a token: the read-only one is in " +
                "Download/CANLens/${LocalApi.READ_FILE} while this is on. Any app allowed to read all of Downloads can read it too.")
            if (model.apiEnabled) {
                Row(Modifier.fillMaxWidth().toggleable(model.apiWrites, role = Role.Switch) { model.allowApiWrites(it) }, verticalAlignment = Alignment.CenterVertically) {
                    Text("Allow changes (rename, name, plot, open)", Modifier.weight(1f))
                    Switch(model.apiWrites, null)
                }
                Hint(if (model.apiWrites) "Changes need the full token, in Download/CANLens/${LocalApi.WRITE_FILE} while this is on. Renames are written to your DBC files."
                    else "Only looking: renaming signals, naming events and plotting are refused.")
                // read again when they are made new
                val tokens = model.apiTokens
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { if (tokens >= 0) clipboard.setText(AnnotatedString(model.apiReadToken)) }) { Text("Copy read token") }
                    if (model.apiWrites) OutlinedButton(onClick = { if (tokens >= 0) clipboard.setText(AnnotatedString(model.apiFullToken)) }) { Text("Copy full token") }
                }
                TextButton(onClick = { model.newApiTokens() }) { Text("Make new tokens") }
                Hint("New tokens lock out whoever had the old ones; the files in Downloads get the new ones.")
            }
        }
    }
}
