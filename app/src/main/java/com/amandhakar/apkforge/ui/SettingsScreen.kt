package com.amandhakar.apkforge.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.amandhakar.apkforge.UiState
import com.amandhakar.apkforge.agent.AgentPrefs
import io.github.amandhakar.agenttools.AgentTools

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: UiState,
    onToggle: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
    onShare: () -> Unit,
    onSave: () -> Unit,
    onCreateKey: () -> Unit,
    onDeleteKey: () -> Unit,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onBack) { Text("← Back") }
        Text("Settings", style = MaterialTheme.typography.headlineSmall)
        var confirmDelete by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Signing key", style = MaterialTheme.typography.titleMedium)
            Text(
                "Modified copies are signed with this key. It stays in the app's private storage and is never logged or shared. " +
                    "Keep it: apps signed with it can only be updated by a copy signed with the same key.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(state.keyFingerprint?.let { "SHA-256: $it" } ?: "No key yet. It is created the first time you build.", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.keyFingerprint == null) OutlinedButton(onCreateKey) { Text("Create key") }
                else OutlinedButton({ confirmDelete = true }) { Text("Delete key") }
            }
        }
        AgentsSetting()
        AgentAppsRow()
        if (confirmDelete) AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete the signing key?") },
            text = { Text("Apps you signed with it can no longer be updated by a copy Apkforge signs, because Android only accepts updates signed with the same key. This cannot be undone.") },
            confirmButton = { TextButton({ confirmDelete = false; onDeleteKey() }) { Text("Delete") } },
            dismissButton = { TextButton({ confirmDelete = false }) { Text("Cancel") } },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Debug log", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Off by default. When on, Apkforge keeps a short log on this phone of what it did: action names, counts and error types. " +
                        "It never records file names, paths or APK contents, and nothing is sent anywhere. Saving or sharing it is your choice, from here.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(state.debugLogEnabled, onToggle)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Button(onSave, enabled = state.logText.isNotBlank()) { Text("Save log") }
            OutlinedButton(onShare, enabled = state.logText.isNotBlank()) { Text("Share") }
            OutlinedButton(onRefresh) { Text("Refresh") }
            OutlinedButton(onClear, enabled = state.logText.isNotBlank()) { Text("Clear") }
        }
        Text("What the log contains now", style = MaterialTheme.typography.labelLarge)
        Surface(Modifier.fillMaxWidth().weight(1f), tonalElevation = 2.dp, shape = MaterialTheme.shapes.small) {
            Text(
                state.logText.ifBlank { "Empty." },
                Modifier.verticalScroll(rememberScrollState()).padding(8.dp),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }
}

/** Settings > AI agents: off by default. Turning it on lets agent apps ask (once each) to use Apkforge's tools. */
@Composable
private fun AgentsSetting() {
    val context = LocalContext.current
    val prefs = remember { AgentPrefs(context) }
    var on by remember { mutableStateOf(prefs.enabled) }
    // The SDK asks "may this agent app use Apkforge?" in a notification, so Android 13+ needs the permission.
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("AI agents", style = MaterialTheme.typography.titleMedium)
            Text(
                "Off by default. When on, agent apps like Agent Bridge can list your installed apps, look inside them (manifest, " +
                    "files, classes, strings), get their APK files, or save them to Download/Apkforge. Each agent app needs your " +
                    "OK once, in a notification.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(on, { v ->
            prefs.enabled = v
            on = v
            if (v && Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) notify.launch(Manifest.permission.POST_NOTIFICATIONS)
        })
    }
}

/** Opens the SDK's Agent access screen. Shown with the switch off too, so past calls can still be read. */
@Composable
private fun AgentAppsRow() {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().clickable { AgentTools.openAccessSettings(context) }.padding(vertical = 4.dp)) {
        Text("Agent apps", style = MaterialTheme.typography.titleMedium)
        Text("Which agent apps can use Apkforge, and what they did.", style = MaterialTheme.typography.bodySmall)
    }
}
