package com.paeffgen.plexcloud.vault

import android.app.Activity
import android.net.Uri
import androidx.compose.ui.platform.LocalContext
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import javax.crypto.Cipher
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.paeffgen.plexcloud.PlexCloudApp
import com.paeffgen.plexcloud.data.DEFAULT_ACCENT
import com.paeffgen.plexcloud.domain.Format
import com.paeffgen.plexcloud.ui.theme.LocalPlex
import com.paeffgen.plexcloud.ui.theme.MonoBody
import com.paeffgen.plexcloud.ui.theme.PlexTheme
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn

/** Der Tresor als eigener Bildschirm. Er ist nur entsperrt, solange dieser Bildschirm lebt. */
class VaultActivity : ComponentActivity() {
    private val vm: VaultViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // keine Bildschirmfotos und keine Vorschau in der App-Übersicht (Wiederherstellungsschlüssel, Dateinamen)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        val accent = (application as PlexCloudApp).settings.accent.stateIn(lifecycleScope, SharingStarted.Eagerly, DEFAULT_ACCENT)
        setContent {
            val a by accent.collectAsStateWithLifecycle()
            PlexTheme(a) { VaultScreen(vm) { finish() } }
        }
    }
}

@Composable
private fun VaultScreen(vm: VaultViewModel, close: () -> Unit) {
    val activity = LocalContext.current as Activity
    val ask = { title: String, cipher: Cipher, done: (Cipher) -> Unit -> FingerKey.prompt(activity, title, cipher, done, vm::failed) }
    val scan = {
        GmsBarcodeScanning.getClient(activity, GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())
            .startScan()
            .addOnSuccessListener { code -> code.rawValue?.let(vm::pair) }
            .addOnFailureListener { vm.failed("Scanner nicht verfügbar: ${it.message}") }
        Unit
    }
    val p = LocalPlex.current
    val s by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.load() }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) vm.add(it) }
    var saving by remember { mutableStateOf<VaultEntry?>(null) }
    val saveAs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        val e = saving
        saving = null
        if (uri != null && e != null) vm.save(e, uri)
    }
    var trash by remember { mutableStateOf<VaultEntry?>(null) }
    BackHandler(enabled = s.parent != null) { vm.open(s.parent!!) }

    Column(Modifier.fillMaxSize().background(p.ground).safeDrawingPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Tresor", style = MaterialTheme.typography.headlineMedium, color = p.text)
                Text("Ende-zu-Ende verschlüsselt", style = MaterialTheme.typography.bodySmall, color = p.muted)
            }
            TextButton(onClick = close) { Text(if (s.unlocked) "Sperren" else "Schließen") }
        }
        s.error?.let { Text(it, color = p.danger) }
        s.note?.let { Text(it, color = p.muted) }
        s.busy?.let { Text(it, color = p.accent) }
        val idle = s.busy == null

        when {
            s.recovery != null -> {
                var noted by remember { mutableStateOf(false) }
                Text("Dein Wiederherstellungsschlüssel. Er wird nur jetzt angezeigt.", color = p.text)
                SelectionContainer { Text(s.recovery!!, style = MonoBody, color = p.accent) }
                Text("Aufschreiben und getrennt vom Handy aufbewahren. Sind Kennwort und Schlüssel weg, sind die Daten weg.", color = p.muted)
                Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(noted, { noted = it }); Text("Ich habe ihn notiert.", color = p.text) }
                Button(onClick = vm::recoveryNoted, enabled = noted) { Text("Weiter") }
            }
            !s.loaded -> Unit
            !s.exists -> {
                var pw by remember { mutableStateOf("") }
                var again by remember { mutableStateOf("") }
                Text("Dateien im Tresor werden auf diesem Handy verschlüsselt, samt Namen. Der Server kann sie nicht lesen.", color = p.textSoft)
                Secret(pw, "Neues Tresor-Kennwort (mindestens 10 Zeichen)") { pw = it }
                Secret(again, "Kennwort wiederholen") { again = it }
                Button(onClick = { vm.create(pw, again) }, enabled = idle && pw.length >= 10) { Text("Tresor anlegen") }
            }
            !s.unlocked -> {
                val finger = { vm.cipherForUnlock()?.let { c -> ask("Tresor entsperren", c, vm::unlockFinger) } ?: Unit }
                // gleich beim Öffnen nach dem Finger fragen
                LaunchedEffect(s.finger) { if (s.finger) finger() }
                if (s.finger) Button(onClick = finger, enabled = idle) { Text("Mit Gesicht, Finger oder PIN entsperren") }
                else Button(onClick = scan, enabled = idle) { Text("QR-Code vom Rechner scannen") }
                Text("Am Rechner: Tresor → „Handy verbinden“. Oder hier das Kennwort eingeben.", style = MaterialTheme.typography.bodySmall, color = p.muted)
                var secret by remember { mutableStateOf("") }
                Secret(secret, "Kennwort oder Wiederherstellungsschlüssel") { secret = it }
                Button(onClick = { vm.unlock(secret) }, enabled = idle && secret.isNotEmpty()) { Text("Entsperren") }
            }
            else -> {
                if (s.offerFinger) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.cipherForEnroll()?.let { c -> ask("Schnell entsperren", c, vm::enroll) } }, enabled = idle) { Text("Gesicht / Finger einrichten") }
                    TextButton(onClick = vm::noFinger) { Text("Nicht jetzt") }
                }
                var folder by remember { mutableStateOf("") }
                Text("Tresor" + s.path.joinToString("") { " / $it" }, color = p.muted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { pick.launch(arrayOf("*/*")) }, enabled = idle) { Text("Dateien hinzufügen") }
                    if (s.parent != null) TextButton(onClick = { vm.open(s.parent!!) }) { Text("Zurück") }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(folder, { folder = it }, Modifier.weight(1f), label = { Text("Neuer Ordner") }, singleLine = true)
                    TextButton(onClick = { vm.mkdir(folder); folder = "" }, enabled = idle && folder.isNotBlank()) { Text("Anlegen") }
                }
                if (s.entries.isEmpty()) Text("Noch leer.", color = p.muted)
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(s.entries, key = { it.id }) { e ->
                        Row(Modifier.fillMaxWidth().clickable(enabled = idle) {
                            if (e.folder) vm.open(e.id) else { saving = e; saveAs.launch(e.name) }
                        }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text((if (e.folder) "📁 " else "") + e.name, color = p.text)
                                if (!e.folder) Text(Format.bytes(e.size) + " · Tippen zum Speichern", style = MaterialTheme.typography.bodySmall, color = p.muted)
                            }
                            TextButton(onClick = { trash = e }, enabled = idle) { Text("Löschen") }
                        }
                    }
                }
            }
        }
    }
    trash?.let { e ->
        AlertDialog(
            onDismissRequest = { trash = null },
            title = { Text("In den Papierkorb?") },
            text = { Text("„${e.name}“ lässt sich 30 Tage wiederherstellen.") },
            confirmButton = { TextButton(onClick = { trash = null; vm.trash(e) }) { Text("In den Papierkorb") } },
            dismissButton = { TextButton(onClick = { trash = null }) { Text("Abbrechen") } },
        )
    }
}

@Composable
private fun Secret(value: String, label: String, change: (String) -> Unit) = OutlinedTextField(
    value, change, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
)
