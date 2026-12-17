/*
 * Plinthscapes Keyboard - encrypted saving of the personal memory.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * The memory file is encrypted with AES-256-GCM using a random data key. The data key itself is locked with a key
 * made inside the Android Keystore that can never be read out of the phone, so a copied file is useless without
 * this phone. (Format 1 files, used before 0.7, were encrypted with the Keystore key directly and are still read; format 2 is 0.7.0;
 * format 3, from 0.7.1, also carries the number of the last journal event the file includes.)
 * Using a data key keeps the heavy encryption fast (the Keystore runs in the phone's secure chip).
 * Learning only starts after the phone's first unlock since a restart.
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

class MemoryStore(
    private val dir: File,
    /** The data key; tests pass their own. */
    private val key: () -> SecretKey = { dataKey(dir) },
    private val legacyKey: () -> SecretKey = { keystoreKey() },
) {
    constructor(context: Context) : this(File(context.filesDir, "plinthscapes"))

    private val file = AtomicFile(File(dir, "memory.v1.enc"))

    /**
     * What a loaded memory file says about itself. [cursor] = the last journal event number already included
     * (-1 for files written before 0.7.1, which used the separate memory.mark.txt time instead).
     */
    class Loaded(val cursor: Long, val savedSeconds: Long)

    fun exists() = file.baseFile.exists()

    /** Reads the memory file into [memory]; null if there is none. Throws if it exists but cannot be read. */
    fun load(memory: PersonalMemory): Loaded? {
        if (!file.baseFile.exists()) return null
        val bytes = file.readFully()
        if (bytes.size < 13 || bytes[0] !in FORMAT_LEGACY..FORMAT) throw IllegalStateException("unknown memory file format")
        val iv = bytes.copyOfRange(1, 13)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, if (bytes[0] == FORMAT_LEGACY) legacyKey() else key(), GCMParameterSpec(128, iv))
        if (bytes[0] == FORMAT) cipher.updateAAD(byteArrayOf(FORMAT))
        val plain = cipher.doFinal(bytes, 13, bytes.size - 13)
        DataInputStream(GZIPInputStream(ByteArrayInputStream(plain))).use { d ->
            if (bytes[0] == FORMAT) {
                val cursor = d.readLong(); val saved = d.readLong()
                memory.readFrom(d)
                return Loaded(cursor, saved)
            }
            memory.readFrom(d)
            return Loaded(-1, file.baseFile.lastModified() / 1000)
        }
    }

    /**
     * Saves a memory snapshot ([raw] = PersonalMemory.writeTo bytes, taken under the memory lock) together with
     * [cursor], the number of the last journal event it includes. Compression and encryption happen here, outside
     * the memory lock, so typing is not held up. The old file is replaced only once the new one is complete.
     */
    fun save(raw: ByteArray, cursor: Long, savedSeconds: Long) {
        val packed = ByteArrayOutputStream(raw.size / 4 + 64)
        DataOutputStream(GZIPOutputStream(packed)).use { it.writeLong(cursor); it.writeLong(savedSeconds); it.write(raw) }
        val cipher = Cipher.getInstance(TRANSFORM)
        val iv = ByteArray(12).also { random.nextBytes(it) }
        cipher.init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(128, iv))
        cipher.updateAAD(byteArrayOf(FORMAT))
        val sealed = cipher.doFinal(packed.toByteArray())
        if (!dir.isDirectory) dir.mkdirs()
        val out = file.startWrite()
        try {
            out.write(byteArrayOf(FORMAT)); out.write(iv); out.write(sealed)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    /** Keeps a copy of a memory file that could not be read, so nothing is lost if it can be opened later. */
    fun preserveUnreadable(): File? {
        val f = file.baseFile
        if (!f.exists()) return null
        val copy = File(dir, "memory.unreadable-${System.currentTimeMillis()}.enc")
        f.copyTo(copy, overwrite = false)
        return copy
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

        /** True if the data key can be opened (or made). A false answer clears the cached key. */
        @Synchronized
        fun dataKeyWorks(dir: File): Boolean = try { cachedDataKey = null; dataKey(dir); true } catch (e: Exception) { cachedDataKey = null; false }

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
        /** 2 = data key (0.7.0); 3 = data key + journal cursor inside (0.7.1). */
        private const val FORMAT_2: Byte = 2
        private const val FORMAT: Byte = 3
    }
}
