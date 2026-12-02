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
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

/** Naming fallback chain and the local API for an assistant in Termux. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(model: AppModel, onClose: () -> Unit) {
    val clipboard = LocalClipboardManager.current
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
        }
    }
}
