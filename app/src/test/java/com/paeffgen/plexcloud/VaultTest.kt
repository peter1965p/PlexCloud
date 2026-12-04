package com.paeffgen.plexcloud

import com.paeffgen.plexcloud.vault.KdfParams
import com.paeffgen.plexcloud.vault.Vault
import com.paeffgen.plexcloud.vault.VaultException
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

class VaultTest {
    private val fast = KdfParams(19 * 1024, 2, 1)
    private val password = "nur-fuer-tests-1234"
    private fun pattern(n: Int) = ByteArray(n) { (it % 251).toByte() }
    private fun enc(v: Vault, plain: ByteArray, block: Int = 1024) = ByteArrayOutputStream().also { v.encryptFile(plain.inputStream(), it, block) }.toByteArray()
    private fun dec(v: Vault, data: ByteArray) = ByteArrayOutputStream().also { v.decryptFile(data.inputStream(), it) }.toByteArray()

    /** Dieselbe Datei, die die Desktop-App (Rust) erzeugt hat */
    @Test fun readsWhatTheDesktopWrote() {
        val x = JSONObject(javaClass.getResource("/tresor-v1.json")!!.readText())
        val keyFile = x.getJSONObject("keyfile")
        for (secret in listOf(x.getString("password"), x.getString("recovery").lowercase())) {
            val v = Vault.unlock(keyFile, secret)
            assertEquals(x.getString("name_plain"), v.decryptName(x.getString("name_encrypted")))
            assertArrayEquals(pattern(x.getInt("plain_len")), dec(v, Base64.getDecoder().decode(x.getString("file_base64"))))
        }
    }

    @Test fun roundTripAndTampering() {
        val (v, keyFile, recovery) = Vault.create(password, fast)
        for (n in listOf(0, 1, 1023, 1024, 1025, 3072)) assertArrayEquals(pattern(n), dec(v, enc(v, pattern(n))))
        val good = enc(v, pattern(3072))
        val head = Vault.HEADER_LEN
        val full = 1024 + 16
        for (pos in listOf(0, 4, 6, 12, 30, 80, head + 5, head + full + 5, good.size - 1)) {
            val bad = good.clone().also { it[pos] = (it[pos].toInt() xor 1).toByte() }
            assertThrows(VaultException::class.java) { dec(v, bad) }
        }
        for (cut in listOf(0, head, head + full, good.size - 1)) assertThrows(VaultException::class.java) { dec(v, good.copyOf(cut)) }
        val swapped = good.copyOf(head) + good.copyOfRange(head + full, head + 2 * full) + good.copyOfRange(head, head + full) + good.copyOfRange(head + 2 * full, good.size)
        assertThrows(VaultException::class.java) { dec(v, swapped) }

        assertEquals("a.jpg", Vault.unlock(keyFile, recovery).decryptName(v.encryptName("a.jpg")))
        assertThrows(VaultException::class.java) { Vault.unlock(keyFile, "falsches-kennwort") }
        for (bad in listOf("", ".", "..", "a/b", "a\\b")) assertThrows(VaultException::class.java) { v.encryptName(bad) }
        assertThrows(VaultException::class.java) { Vault.create("kurz", fast) }
        keyFile.getJSONObject("kdf").put("m_kib", 8)
        assertThrows(VaultException::class.java) { Vault.unlock(keyFile, password) }
    }

    @Test fun pairingCodeFromTheDesktop() {
        val id = ByteArray(16) { it.toByte() }
        val key = ByteArray(32) { (it + 1).toByte() }
        val b = Base64.getEncoder()
        val code = "PXT1:${b.encodeToString(id)}:${b.encodeToString(key)}"
        val v = Vault.fromPairing(code, b.encodeToString(id))
        assertEquals("a", Vault.fromPairing(code, v.idB64).decryptName(v.encryptName("a")))
        for (bad in listOf("https://example.org", "PXT1:x", "PXT1:${v.idB64}:kurz")) assertThrows(VaultException::class.java) { Vault.fromPairing(bad, v.idB64) }
        assertThrows(VaultException::class.java) { Vault.fromPairing(code, "anderer") }
    }

    /** Für die Gegenprobe mit der Desktop-App: schreibt eine Datei, wenn PXTR_OUT gesetzt ist */
    @Test fun writeCrossCheck() {
        val out = System.getenv("PXTR_OUT") ?: return
        val (v, keyFile, recovery) = Vault.create(password)
        File(out).writeText(
            JSONObject().put("password", password).put("recovery", recovery).put("keyfile", keyFile)
                .put("name_plain", "Handy – Foto.jpg").put("name_encrypted", v.encryptName("Handy – Foto.jpg"))
                .put("plain_len", 2500).put("file_base64", Base64.getEncoder().encodeToString(enc(v, pattern(2500)))).toString(),
        )
    }
}
