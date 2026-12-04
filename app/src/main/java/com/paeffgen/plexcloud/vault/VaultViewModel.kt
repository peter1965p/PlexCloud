package com.paeffgen.plexcloud.vault

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.paeffgen.plexcloud.PlexCloudApp
import com.paeffgen.plexcloud.data.CloudItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class VaultEntry(val id: String, val name: String, val folder: Boolean, val size: Long)

data class VaultState(
    val loaded: Boolean = false,
    val exists: Boolean = false,
    val unlocked: Boolean = false,
    val folder: String = "",
    val parent: String? = null,
    val path: List<String> = emptyList(),
    val entries: List<VaultEntry> = emptyList(),
    val recovery: String? = null,
    val busy: String? = null,
    val error: String? = null,
    val note: String? = null,
    /** Fingerabdruck ist eingerichtet */
    val finger: Boolean = false,
    /** entsperrt, Fingerabdruck noch nicht eingerichtet: jetzt anbieten */
    val offerFinger: Boolean = false,
)

/** Der Schlüssel liegt nur hier im Speicher. Auf die Platte kommt als Zwischenstand Geheimtext (im privaten Cache). */
class VaultViewModel(application: Application) : AndroidViewModel(application) {
    private val api = (application as PlexCloudApp).api
    private val resolver = application.contentResolver
    private var vault: Vault? = null
    private var tree: List<CloudItem> = emptyList()
    private val _state = MutableStateFlow(VaultState())
    val state: StateFlow<VaultState> = _state

    private fun run(label: String, block: suspend () -> Unit) {
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = label, error = null, note = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                _state.update { it.copy(error = e.message ?: "Fehler") }
            } catch (e: OutOfMemoryError) {
                _state.update { it.copy(error = "Dafür reicht der Speicher des Handys nicht.") }
            } finally {
                _state.update { it.copy(busy = null) }
            }
        }
    }

    private suspend fun reload(folderId: String = _state.value.folder) {
        tree = api.treeWithVault()
        val root = tree.firstOrNull { it.tresorRoot }
        val v = vault
        if (root == null || v == null) {
            _state.update { it.copy(loaded = true, exists = root != null, unlocked = false, entries = emptyList(), path = emptyList(), parent = null) }
            return
        }
        val here = tree.firstOrNull { it.itemId == folderId && it.tresor && it.folder } ?: root
        fun name(i: CloudItem) = runCatching { v.decryptName(i.name) }.getOrDefault("(nicht lesbar)")
        val path = generateSequence(here) { c -> tree.firstOrNull { it.itemId == c.parentId } }.take(64).takeWhile { !it.tresorRoot }.map(::name).toList().reversed()
        val entries = tree.filter { it.parentId == here.itemId }.map { VaultEntry(it.itemId, name(it), it.folder, it.size) }
            .sortedWith(compareByDescending<VaultEntry> { it.folder }.thenBy { it.name.lowercase() })
        _state.update { it.copy(loaded = true, exists = true, unlocked = true, folder = here.itemId, parent = if (here.tresorRoot) null else here.parentId, path = path, entries = entries) }
    }

    fun load() = run("Lädt …") {
        reload()
        _state.update { it.copy(finger = FingerKey.exists(getApplication())) }
    }

    private suspend fun keyFile(): org.json.JSONObject {
        val root = tree.firstOrNull { it.tresorRoot } ?: throw VaultException("Es gibt noch keinen Tresor.")
        return api.keyFile(root.itemId)
    }

    private suspend fun opened(v: Vault) {
        vault = v
        reload("")
        _state.update { it.copy(offerFinger = FingerKey.possible(getApplication()) && !FingerKey.exists(getApplication())) }
    }

    /** Cipher für den Fingerabdruck-Dialog; null, wenn nichts (mehr) gespeichert oder nutzbar ist */
    fun cipherForUnlock() = FingerKey.decryptCipher(getApplication()).also { if (it == null) _state.update { s -> s.copy(finger = FingerKey.exists(getApplication())) } }

    fun cipherForEnroll() = runCatching { FingerKey.encryptCipher() }
        .onFailure { _state.update { s -> s.copy(offerFinger = false, error = "Schnelles Entsperren lässt sich nicht einrichten. Hat das Handy eine Bildschirmsperre?") } }.getOrNull()

    fun enroll(cipher: javax.crypto.Cipher) = run("Wird gespeichert …") {
        val v = unlocked()
        FingerKey.store(getApplication(), v.idB64, v.wrapKey(cipher), cipher.iv)
        _state.update { it.copy(finger = true, offerFinger = false, note = "Ab jetzt reicht Gesicht, Finger oder Handy-PIN.") }
    }

    fun noFinger() = _state.update { it.copy(offerFinger = false) }

    fun unlockFinger(cipher: javax.crypto.Cipher) = run("Wird entsperrt …") {
        reload()
        val (id, wrapped) = FingerKey.stored(getApplication()) ?: throw VaultException("Hier ist noch nichts gespeichert.")
        if (keyFile().getString("vault_id") != id) {
            FingerKey.forget(getApplication())
            throw VaultException("Der Tresor hat sich geändert. Bitte neu verbinden.")
        }
        opened(Vault.unwrap(id, cipher, wrapped))
    }

    fun pair(code: String) = run("Wird verbunden …") {
        reload()
        val v = Vault.fromPairing(code, keyFile().getString("vault_id"))
        // Gegenprobe: mit falschem Schlüssel ließe sich kein vorhandener Name lesen
        val sample = tree.firstOrNull { it.tresor && !it.tresorRoot }
        if (sample != null) v.decryptName(sample.name)
        opened(v)
    }

    fun failed(message: String) = _state.update { it.copy(error = message) }
    fun open(folderId: String) = run("Lädt …") { reload(folderId) }
    fun recoveryNoted() = _state.update { it.copy(recovery = null) }

    fun create(password: String, again: String) = run("Tresor wird angelegt …") {
        if (password != again) throw VaultException("Die beiden Kennwörter sind verschieden.")
        reload()
        if (_state.value.exists) throw VaultException("Es gibt schon einen Tresor.")
        val (v, keyFile, recovery) = Vault.create(password)
        api.createVault(keyFile)
        vault = v
        _state.update { it.copy(recovery = recovery) }
        reload("")
    }

    fun unlock(secret: String) = run("Wird entsperrt …") {
        reload()
        opened(Vault.unlock(keyFile(), secret))
    }

    private fun temp() = File.createTempFile("tresor", ".tmp", getApplication<Application>().cacheDir)

    /** Nie in einen normalen Ordner schreiben */
    private fun requireVaultFolder(id: String) {
        if (tree.none { it.itemId == id && it.tresor && it.folder }) throw VaultException("Dieser Ordner liegt nicht im Tresor.")
    }

    private fun unlocked() = vault ?: throw VaultException("Der Tresor ist gesperrt.")

    private fun displayName(uri: Uri): String =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Datei"

    fun add(uris: List<Uri>) = run("Verschlüsseln und Hochladen …") {
        val folder = _state.value.folder
        reload(folder)
        requireVaultFolder(folder)
        val v = unlocked()
        var done = 0
        for (uri in uris) {
            val name = displayName(uri)
            val replace = tree.firstOrNull { it.parentId == folder && !it.folder && runCatching { v.decryptName(it.name) }.getOrNull() == name }?.itemId
            val cipher = temp()
            try {
                cipher.outputStream().buffered().use { out -> resolver.openInputStream(uri)!!.use { v.encryptFile(it, out) } }
                upload(cipher, v.encryptName(name), folder, replace)
                done++
            } finally {
                cipher.delete()
            }
        }
        reload(folder)
        _state.update { it.copy(note = "$done Datei(en) verschlüsselt hochgeladen. Die Originale bleiben, wo sie sind.") }
    }

    private suspend fun upload(cipher: File, encName: String, folder: String, replace: String?) {
        val size = cipher.length()
        val start = api.startVaultUpload(encName, size, folder, replace)
        val id = start.getString("itemId")
        if (start.optBoolean("multipart")) {
            val partSize = start.getLong("partSize")
            for (n in 1..start.getInt("parts")) {
                val url = api.partUrls(id, listOf(n)).getValue(n)
                val off = (n - 1) * partSize
                put(url, cipher, off, minOf(partSize, size - off), null)
            }
        } else {
            put(start.getString("url"), cipher, 0, size, "application/octet-stream")
        }
        api.completeUpload(id)
    }

    private fun put(url: String, file: File, offset: Long, length: Long, contentType: String?) {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "PUT"
            c.doOutput = true
            c.connectTimeout = 15_000
            c.readTimeout = 120_000
            c.setFixedLengthStreamingMode(length)
            if (contentType != null) c.setRequestProperty("Content-Type", contentType)
            file.inputStream().use { input ->
                input.channel.position(offset)
                c.outputStream.use { out ->
                    val buf = ByteArray(256 * 1024)
                    var left = length
                    while (left > 0) {
                        val r = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                        if (r < 0) throw VaultException("Zwischendatei ist zu kurz")
                        out.write(buf, 0, r)
                        left -= r
                    }
                }
            }
            if (c.responseCode !in 200..299) throw VaultException("Speicher hat den Upload abgelehnt (${c.responseCode})")
        } finally {
            c.disconnect()
        }
    }

    /** Erst vollständig entschlüsseln, dann ans Ziel schreiben: Beschädigtes hinterlässt dort nichts Halbes */
    fun save(entry: VaultEntry, target: Uri) = run("Herunterladen und Entschlüsseln …") {
        val v = unlocked()
        val cipher = temp()
        val plain = temp()
        try {
            val c = URL(api.downloadUrl(entry.id, false)).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 15_000
                c.readTimeout = 120_000
                if (c.responseCode !in 200..299) throw VaultException("Download fehlgeschlagen (${c.responseCode})")
                c.inputStream.use { input -> cipher.outputStream().use { input.copyTo(it) } }
            } finally {
                c.disconnect()
            }
            cipher.inputStream().buffered().use { input -> plain.outputStream().buffered().use { v.decryptFile(input, it) } }
            resolver.openOutputStream(target, "wt")!!.use { out -> plain.inputStream().use { it.copyTo(out) } }
            _state.update { it.copy(note = "„${entry.name}“ gespeichert.") }
        } catch (e: Exception) {
            // den schon angelegten leeren Eintrag am Ziel wieder entfernen
            runCatching { android.provider.DocumentsContract.deleteDocument(resolver, target) }
            throw e
        } finally {
            cipher.delete()
            plain.delete()
        }
    }

    fun mkdir(name: String) = run("Ordner wird angelegt …") {
        val folder = _state.value.folder
        reload(folder)
        requireVaultFolder(folder)
        api.createVaultFolder(unlocked().encryptName(name.trim()), folder)
        reload(folder)
    }

    fun trash(entry: VaultEntry) = run("In den Papierkorb …") {
        unlocked()
        if (tree.none { it.itemId == entry.id && it.tresor && !it.tresorRoot }) throw VaultException("Nicht im Tresor")
        api.trash(entry.id)
        reload()
    }

    override fun onCleared() {
        vault = null
        // Reste abgebrochener Läufe
        getApplication<Application>().cacheDir.listFiles { f -> f.name.startsWith("tresor") && f.name.endsWith(".tmp") }?.forEach { it.delete() }
    }
}
