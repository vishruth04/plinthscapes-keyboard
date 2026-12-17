/*
 * Plinthscapes Keyboard - encrypted saving of the personal memory.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * The memory file is encrypted with AES-256-GCM using a random data key. The data key itself is locked with a key
 * made inside the Android Keystore that can never be read out of the phone, so a copied file is useless without
 * this phone. (Format 1 files, used before 0.7, were encrypted with the Keystore key directly and are still read.)
 * Using a data key keeps the heavy encryption fast (the Keystore runs in the phone's secure chip).
 * The file lives in credential-protected storage, which Android only opens after the first unlock.
 */
package com.plinthscapes.keyboard.learning

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class MemoryStore(context: Context) {
    private val dir = File(context.filesDir, "plinthscapes")
    private val file = AtomicFile(File(dir, "memory.v1.enc"))

    fun exists() = file.baseFile.exists()

    fun load(memory: PersonalMemory): Boolean {
        if (!file.baseFile.exists()) return false
        val bytes = file.readFully()
        if (bytes.size < 13 || (bytes[0] != FORMAT && bytes[0] != FORMAT_LEGACY)) throw IllegalStateException("unknown memory file format")
        val iv = bytes.copyOfRange(1, 13)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, if (bytes[0] == FORMAT) dataKey(dir) else keystoreKey(), GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(bytes, 13, bytes.size - 13)
        DataInputStream(GZIPInputStream(ByteArrayInputStream(plain))).use { memory.readFrom(it) }
        return true
    }

    fun save(memory: PersonalMemory) {
        val raw = ByteArrayOutputStream()
        DataOutputStream(GZIPOutputStream(raw)).use { memory.writeTo(it) }
        val cipher = Cipher.getInstance(TRANSFORM)
        val iv = ByteArray(12).also { random.nextBytes(it) }
        cipher.init(Cipher.ENCRYPT_MODE, dataKey(dir), GCMParameterSpec(128, iv))
        require(iv.size == 12)
        val sealed = cipher.doFinal(raw.toByteArray())
        dir.mkdirs()
        val out = file.startWrite()
        try {
            out.write(byteArrayOf(FORMAT)); out.write(iv); out.write(sealed)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    fun delete() {
        file.delete()
    }

    companion object {
        private val random = java.security.SecureRandom()
        @Volatile private var cachedDataKey: SecretKey? = null

        /**
         * The data key for the memory file and the journal: 32 random bytes kept in files/plinthscapes/datakey.v1,
         * locked with the Keystore key. Made once; never replaced if the file exists (a failure to open it is an error,
         * not a reason to start over).
         */
        @Synchronized
        fun dataKey(dir: File): SecretKey {
            cachedDataKey?.let { return it }
            val f = AtomicFile(File(dir, "datakey.v1"))
            val key = if (f.baseFile.exists()) {
                val b = f.readFully()
                val c = Cipher.getInstance(TRANSFORM)
                c.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, b, 0, 12))
                javax.crypto.spec.SecretKeySpec(c.doFinal(b, 12, b.size - 12), "AES")
            } else {
                val raw = ByteArray(32).also { random.nextBytes(it) }
                val c = Cipher.getInstance(TRANSFORM)
                c.init(Cipher.ENCRYPT_MODE, keystoreKey())
                val sealed = c.iv + c.doFinal(raw)
                dir.mkdirs()
                val out = f.startWrite()
                try { out.write(sealed); f.finishWrite(out) } catch (e: Exception) { f.failWrite(out); throw e }
                javax.crypto.spec.SecretKeySpec(raw, "AES")
            }
            cachedDataKey = key
            return key
        }

        /** The phone-bound key shared by the memory file and the typing journal. */
        @Synchronized
        fun keystoreKey(): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setUnlockedDeviceRequired(false) }
                .build()
            gen.init(spec)
            return gen.generateKey()
        }
        private const val ALIAS = "plinthscapes_keyboard_memory_v1"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val FORMAT_LEGACY: Byte = 1
        private const val FORMAT: Byte = 2
    }
}
