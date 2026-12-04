package com.paeffgen.plexcloud.vault

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Falsches Kennwort, veränderte oder abgeschnittene Daten */
class VaultException(message: String) : Exception(message)

data class KdfParams(val mKib: Int = 64 * 1024, val t: Int = 3, val p: Int = 1) {
    /** Die Schlüsseldatei liegt beim Server: zu schwache oder absurd teure Werte werden abgelehnt */
    fun check() {
        if (mKib !in 19 * 1024..1024 * 1024 || t !in 2..16 || p !in 1..8) throw VaultException("unzulässige Argon2-Werte")
    }
}

/**
 * Tresor-Format 1, gleich wie in PlexCloud Desktop (dort docs/tresor-format.md). Rein, ohne Android.
 * Geprüft gegen dieselben Testdaten wie die Desktop-App.
 */
class Vault private constructor(private val id: ByteArray, private val key: ByteArray) {

    /** Kennung (nicht geheim), um den gespeicherten Schlüssel dem richtigen Tresor zuzuordnen */
    val idB64: String get() = b64(id)

    /** Tresorschlüssel mit einem Schlüssel aus dem Android-Keystore einpacken (er verlässt diese Klasse nie offen) */
    fun wrapKey(cipher: Cipher): ByteArray = cipher.doFinal(key)

    fun encryptName(name: String): String {
        if (!validName(name)) throw VaultException("unzulässiger Name")
        val data = name.toByteArray()
        val padded = data.copyOf(data.size + NAME_PAD - data.size % NAME_PAD)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(seal(subKey("names"), padded, "name".toByteArray()))
    }

    fun decryptName(enc: String): String {
        val data = open(subKey("names"), runCatching { Base64.getUrlDecoder().decode(enc) }.getOrElse { throw VaultException("Name nicht lesbar") }, "name".toByteArray())
        val name = String(data, 0, data.indexOfLast { it != 0.toByte() } + 1, Charsets.UTF_8)
        // der Name landet im Dateisystem: nie einen Pfad durchlassen
        if (!validName(name)) throw VaultException("unzulässiger Name")
        return name
    }

    fun encryptFile(input: InputStream, output: OutputStream, block: Int = BLOCK_SIZE) {
        val fileKey = random(32)
        val start = MAGIC + byteArrayOf(VERSION) + intBytes(block) + random(16)
        output.write(start)
        output.write(seal(subKey("files"), fileKey, start + id))
        var cur = readBlock(input, block)
        var n = 0L
        while (true) {
            // erst wenn der nächste Block gelesen ist, steht fest, ob dieser der letzte war
            val next = if (cur.size == block) readBlock(input, block) else ByteArray(0)
            val last = next.isEmpty()
            output.write(gcm(Cipher.ENCRYPT_MODE, fileKey, blockNonce(n, last), cur, null))
            if (last) break
            cur = next
            n++
        }
    }

    /** Schreibt Block für Block. Bei einem Fehler ist die Ausgabe unvollständig und muss verworfen werden. */
    fun decryptFile(input: InputStream, output: OutputStream) {
        val header = readBlock(input, HEADER_LEN)
        if (header.size != HEADER_LEN || !header.copyOf(4).contentEquals(MAGIC)) throw VaultException("keine Tresor-Datei")
        if (header[4] != VERSION) throw VaultException("unbekannte Dateiversion")
        val block = header.copyOfRange(5, 9).fold(0L) { a, b -> (a shl 8) or (b.toLong() and 0xff) }
        if (block !in MIN_BLOCK..MAX_BLOCK) throw VaultException("unzulässige Blockgröße")
        val fileKey = open(subKey("files"), header.copyOfRange(25, HEADER_LEN), header.copyOf(25) + id)
        val full = block.toInt() + TAG
        var cur = readBlock(input, full)
        var n = 0L
        while (true) {
            val next = if (cur.size == full) readBlock(input, full) else ByteArray(0)
            val last = next.isEmpty()
            if (cur.size < TAG) throw VaultException("Datei ist abgeschnitten")
            output.write(gcm(Cipher.DECRYPT_MODE, fileKey, blockNonce(n, last), cur, null))
            if (last) break
            cur = next
            n++
        }
    }

    private fun subKey(label: String): ByteArray {
        // HKDF-SHA256 mit einem Block (32 Byte)
        val prk = hmac(id, key)
        return hmac(prk, label.toByteArray() + byteArrayOf(1))
    }

    companion object {
        const val BLOCK_SIZE = 1 shl 20
        const val HEADER_LEN = 85
        private const val MIN_BLOCK = 1024L
        private const val MAX_BLOCK = 4L shl 20
        private const val TAG = 16
        private const val VERSION: Byte = 1
        private const val NAME_PAD = 32
        private val MAGIC = "PXTR".toByteArray()
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

        /** Neuer Tresor: geöffneter Tresor, Schlüsseldatei, Wiederherstellungsschlüssel (nur jetzt sichtbar) */
        fun create(password: String, kdf: KdfParams = KdfParams()): Triple<Vault, JSONObject, String> {
            if (password.codePointCount(0, password.length) < 10) throw VaultException("Das Tresor-Kennwort braucht mindestens 10 Zeichen")
            val id = random(16)
            val key = random(32)
            val recovery = random(32)
            val salt = random(16)
            val file = JSONObject()
                .put("version", 1)
                .put("vault_id", b64(id))
                .put("kdf", JSONObject().put("m_kib", kdf.mKib).put("t", kdf.t).put("p", kdf.p))
                .put("salt", b64(salt))
                .put("by_password", b64(seal(passwordKey(password, salt, kdf), key, wrapAad("password", id))))
                .put("by_recovery", b64(seal(recovery, key, wrapAad("recovery", id))))
            return Triple(Vault(id, key), file, recoveryText(recovery))
        }

        /** Mit Kennwort oder Wiederherstellungsschlüssel */
        fun unlock(file: JSONObject, secret: String): Vault {
            if (file.getInt("version") != 1) throw VaultException("unbekannte Tresor-Version")
            val id = unb64(file.getString("vault_id"))
            val k = file.getJSONObject("kdf")
            val kdf = KdfParams(k.getInt("m_kib"), k.getInt("t"), k.getInt("p"))
            runCatching {
                return Vault(id, open(passwordKey(secret, unb64(file.getString("salt")), kdf), unb64(file.getString("by_password")), wrapAad("password", id)))
            }
            val recovery = recoveryParse(secret) ?: throw VaultException("Kennwort oder Wiederherstellungsschlüssel stimmt nicht.")
            return runCatching { Vault(id, open(recovery, unb64(file.getString("by_recovery")), wrapAad("recovery", id))) }
                .getOrElse { throw VaultException("Kennwort oder Wiederherstellungsschlüssel stimmt nicht.") }
        }

        /** Nach dem Fingerabdruck: eingepackten Schlüssel wieder auspacken */
        fun unwrap(idB64: String, cipher: Cipher, wrapped: ByteArray): Vault = Vault(unb64(idB64), cipher.doFinal(wrapped))

        /** QR-Code vom Rechner: „PXT1:<Kennung>:<Tresorschlüssel>“ */
        fun fromPairing(code: String, expectedId: String): Vault {
            val parts = code.split(':')
            if (parts.size != 3 || parts[0] != "PXT1") throw VaultException("Das ist kein PlexCloud-Tresor-Code.")
            if (parts[1] != expectedId) throw VaultException("Dieser Code gehört zu einem anderen Tresor.")
            val key = runCatching { unb64(parts[2]) }.getOrNull()
            if (key == null || key.size != 32) throw VaultException("Der Code ist beschädigt.")
            return Vault(unb64(parts[1]), key)
        }

        fun validName(n: String) = n.isNotEmpty() && n.toByteArray().size <= 255 && n != "." && n != ".." && n.none { it == '/' || it == '\\' || it == '\u0000' }

        private fun recoveryText(key: ByteArray): String {
            val data = key + MessageDigest.getInstance("SHA-256").digest(key).copyOf(2)
            var acc = 0
            var bits = 0
            val out = StringBuilder()
            for (b in data) {
                acc = ((acc shl 8) or (b.toInt() and 0xff)) and 0x1fff
                bits += 8
                while (bits >= 5) { bits -= 5; out.append(ALPHABET[(acc shr bits) and 31]) }
            }
            if (bits > 0) out.append(ALPHABET[(acc shl (5 - bits)) and 31])
            return out.chunked(4).joinToString("-")
        }

        /** Verzeiht Kleinschreibung, Leerzeichen, Bindestriche und die Verwechsler O/0, I/L/1 */
        private fun recoveryParse(text: String): ByteArray? {
            var acc = 0
            var bits = 0
            val data = ArrayList<Byte>()
            for (c in text) {
                if (c.isWhitespace() || c == '-') continue
                val v = ALPHABET.indexOf(when (val u = c.uppercaseChar()) { 'O' -> '0'; 'I', 'L' -> '1'; else -> u })
                if (v < 0) return null
                acc = ((acc shl 5) or v) and 0x1fff
                bits += 5
                if (bits >= 8) { bits -= 8; data.add((acc shr bits).toByte()) }
            }
            if (data.size != 34) return null
            val key = data.subList(0, 32).toByteArray()
            val sum = MessageDigest.getInstance("SHA-256").digest(key)
            return if (sum[0] == data[32] && sum[1] == data[33]) key else null
        }

        private fun passwordKey(password: String, salt: ByteArray, kdf: KdfParams): ByteArray {
            kdf.check()
            val gen = Argon2BytesGenerator()
            gen.init(
                Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withMemoryAsKB(kdf.mKib).withIterations(kdf.t).withParallelism(kdf.p).withSalt(salt).build(),
            )
            return ByteArray(32).also { gen.generateBytes(password.toByteArray(Charsets.UTF_8), it) }
        }

        private fun wrapAad(kind: String, id: ByteArray) = "plexcloud-tresor-v1 $kind".toByteArray() + id
        private fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
        private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
        private fun unb64(s: String) = Base64.getDecoder().decode(s)
        private fun intBytes(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

        private fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }

        private fun gcm(mode: Int, key: ByteArray, nonce: ByteArray, data: ByteArray, aad: ByteArray?): ByteArray = try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce))
                if (aad != null) updateAAD(aad)
                doFinal(data)
            }
        } catch (e: java.security.GeneralSecurityException) {
            throw VaultException("falscher Schlüssel oder Daten verändert")
        }

        /** nonce (12) | Geheimtext mit Prüfsumme */
        private fun seal(key: ByteArray, msg: ByteArray, aad: ByteArray): ByteArray {
            val nonce = random(12)
            return nonce + gcm(Cipher.ENCRYPT_MODE, key, nonce, msg, aad)
        }

        private fun open(key: ByteArray, sealed: ByteArray, aad: ByteArray): ByteArray {
            if (sealed.size < 12 + TAG) throw VaultException("Daten zu kurz")
            return gcm(Cipher.DECRYPT_MODE, key, sealed.copyOf(12), sealed.copyOfRange(12, sealed.size), aad)
        }

        /** Zähler + Kennzeichen „letzter Block“ */
        private fun blockNonce(n: Long, last: Boolean) = ByteArray(12).also {
            for (i in 0 until 8) it[3 + i] = (n ushr (56 - 8 * i)).toByte()
            it[11] = if (last) 1 else 0
        }

        private fun readBlock(input: InputStream, len: Int): ByteArray {
            val buf = ByteArray(len)
            var off = 0
            while (off < len) {
                val r = input.read(buf, off, len - off)
                if (r < 0) break
                off += r
            }
            return if (off == len) buf else buf.copyOf(off)
        }
    }
}
