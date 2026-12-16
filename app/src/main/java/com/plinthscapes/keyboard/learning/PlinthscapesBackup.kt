/*
 * Plinthscapes Keyboard - password-protected backup of what the keyboard learned (and the saved snippets).
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * The everyday memory file is locked to this phone's Keystore, so it cannot move to a new phone or survive
 * a reinstall with a new signing key. A backup file is instead locked with a password the owner chooses:
 * PBKDF2-HMAC-SHA256 (200,000 rounds, random salt) -> AES-256-GCM. Without the password the file is useless.
 * Layout: "PSKB" | version byte | 16-byte salt | 12-byte IV | sealed(gzip(memory bytes + snippets text + extra files)).
 * Version 2 adds named extra files: the typing journal months ("journal/2026-12") and settings text.
 */
package com.plinthscapes.keyboard.learning

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object PlinthscapesBackup {
    private val MAGIC = byteArrayOf('P'.code.toByte(), 'S'.code.toByte(), 'K'.code.toByte(), 'B'.code.toByte())
    private const val VERSION: Byte = 2
    private const val ROUNDS = 200_000
    const val MIN_PASSWORD = 6

    class WrongPassword : IOException("wrong password or damaged backup")

    class Contents(val snippets: String, val extras: Map<String, ByteArray>)

    fun write(memory: PersonalMemory, snippets: String, password: CharArray, out: OutputStream, extras: Map<String, ByteArray> = emptyMap()) {
        require(password.size >= MIN_PASSWORD) { "password too short" }
        val memBytes = ByteArrayOutputStream().also { b -> DataOutputStream(b).use { memory.writeTo(it) } }.toByteArray()
        val plain = ByteArrayOutputStream()
        DataOutputStream(GZIPOutputStream(plain)).use {
            it.writeInt(memBytes.size); it.write(memBytes)
            val s = snippets.toByteArray(Charsets.UTF_8); it.writeInt(s.size); it.write(s)
            it.writeInt(extras.size)
            for ((name, bytes) in extras) { it.writeUTF(name); it.writeInt(bytes.size); it.write(bytes) }
        }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        cipher.updateAAD(MAGIC + VERSION)
        val sealed = cipher.doFinal(plain.toByteArray())
        out.write(MAGIC); out.write(byteArrayOf(VERSION)); out.write(salt); out.write(iv); out.write(sealed); out.flush()
    }

    /** Reads a backup into [memory] (replacing what it holds) and returns the saved snippets text. */
    fun read(input: InputStream, password: CharArray, memory: PersonalMemory): String = readAll(input, password, memory).snippets

    /** Reads a backup into [memory] (replacing what it holds) and returns the snippets and extra files. */
    fun readAll(input: InputStream, password: CharArray, memory: PersonalMemory): Contents {
        val all = input.readBytes()
        if (all.size < 4 + 1 + 16 + 12 + 16 || !all.copyOfRange(0, 4).contentEquals(MAGIC)) throw IOException("not a Plinthscapes Keyboard backup")
        if (all[4] > VERSION) throw IOException("backup is from a newer version")
        val salt = all.copyOfRange(5, 21)
        val iv = all.copyOfRange(21, 33)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        cipher.updateAAD(MAGIC + all[4])
        val plain = try { cipher.doFinal(all, 33, all.size - 33) } catch (e: AEADBadTagException) { throw WrongPassword() }
        DataInputStream(GZIPInputStream(ByteArrayInputStream(plain))).use { d ->
            val mem = ByteArray(d.readInt()).also { d.readFully(it) }
            val snippets = ByteArray(d.readInt()).also { d.readFully(it) }.toString(Charsets.UTF_8)
            val extras = LinkedHashMap<String, ByteArray>()
            if (all[4] >= 2) repeat(d.readInt()) { val name = d.readUTF(); extras[name] = ByteArray(d.readInt()).also { d.readFully(it) } }
            // check it reads cleanly before replacing anything
            val check = PersonalMemory()
            DataInputStream(ByteArrayInputStream(mem)).use { check.readFrom(it) }
            DataInputStream(ByteArrayInputStream(mem)).use { memory.readFrom(it) }
            memory.markChanged()
            return Contents(snippets, extras)
        }
    }

    private fun key(password: CharArray, salt: ByteArray): SecretKeySpec {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val bytes = f.generateSecret(PBEKeySpec(password, salt, ROUNDS, 256)).encoded
        return SecretKeySpec(bytes, "AES")
    }
}
