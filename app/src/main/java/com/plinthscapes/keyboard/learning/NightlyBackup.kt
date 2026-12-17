/*
 * Plinthscapes Keyboard - nightly password-locked backup into a folder the owner picked.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * The keyboard has no internet permission. It writes plinthscapes-keyboard-YYYY-MM-DD.pskb into the chosen folder
 * (Storage Access Framework); Syncthing or another app copies that folder to the mini PC, which can also send it on
 * to Google Drive. Keeps the newest 30 daily files plus the first file of each of the last 12 months.
 * Each file holds everything (memory, the whole journal, snippets) and is written piece by piece (backup version 3).
 * The backup password is stored encrypted with the phone-bound Keystore key so the job can run unattended.
 */
package com.plinthscapes.keyboard.learning

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import java.time.LocalDate
import java.time.YearMonth
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

object NightlyBackup {
    const val PREF_FOLDER = "plinthscapes_backup_folder"
    private const val PREF_PASSWORD = "plinthscapes_backup_password"
    const val PREF_LAST_BACKUP = "plinthscapes_last_backup"
    const val PREF_SNIPPETS = "plinthscapes_snippets"
    private const val PREFIX = "plinthscapes-keyboard-"
    private const val EXT = ".pskb"

    private fun prefs(c: Context) = helium314.keyboard.latin.utils.DeviceProtectedUtils.getSharedPreferences(c)

    fun isConfigured(c: Context) = prefs(c).getString(PREF_FOLDER, null) != null && prefs(c).getString(PREF_PASSWORD, null) != null

    fun configure(c: Context, folder: Uri, password: CharArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, MemoryStore.keystoreKey())
        val sealed = cipher.iv + cipher.doFinal(String(password).toByteArray(Charsets.UTF_8))
        prefs(c).edit().putString(PREF_FOLDER, folder.toString()).putString(PREF_PASSWORD, Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    fun turnOff(c: Context) { prefs(c).edit().remove(PREF_FOLDER).remove(PREF_PASSWORD).apply() }

    private fun password(c: Context): CharArray? {
        val b64 = prefs(c).getString(PREF_PASSWORD, null) ?: return null
        val sealed = Base64.decode(b64, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, MemoryStore.keystoreKey(), GCMParameterSpec(128, sealed, 0, 12))
        return String(cipher.doFinal(sealed, 12, sealed.size - 12), Charsets.UTF_8).toCharArray()
    }

    /**
     * Writes tonight's file and thins out old ones. Returns a log line, or null when no folder is set.
     * The new file is written under a temporary name first; yesterday's and today's earlier copy stay until it is complete.
     */
    fun run(c: Context): String? {
        val folder = prefs(c).getString(PREF_FOLDER, null)?.let { Uri.parse(it) } ?: return null
        val pw = password(c) ?: return null
        val cr = c.contentResolver
        val tree = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
        val name = PREFIX + LocalDate.now() + EXT
        val tmpName = "$name.partial"
        val snippets = prefs(c).getString(PREF_SNIPPETS, "") ?: ""
        try {
            val existing = list(c, folder, includePartial = true)
            existing[tmpName]?.let { runCatching { DocumentsContract.deleteDocument(cr, it) } }
            val doc = DocumentsContract.createDocument(cr, tree, "application/octet-stream", tmpName)
                ?: return "Backup failed: could not create a file in the folder"
            try {
                cr.openOutputStream(doc)!!.use { PlinthscapesLearning.writeBackup(c, it, pw, snippets, cancellable = true) }
            } catch (e: Throwable) {
                runCatching { DocumentsContract.deleteDocument(cr, doc) }
                throw e
            }
            existing[name]?.let { runCatching { DocumentsContract.deleteDocument(cr, it) } } // replace today's earlier copy
            val renamed = try { DocumentsContract.renameDocument(cr, doc, name) } catch (e: Exception) { null }
            if (renamed == null) {
                // this folder cannot rename files: write again under the final name, then drop the temporary file
                val finalDoc = DocumentsContract.createDocument(cr, tree, "application/octet-stream", name)
                    ?: return "Backup failed: could not create a file in the folder"
                cr.openOutputStream(finalDoc)!!.use { PlinthscapesLearning.writeBackup(c, it, pw, snippets, cancellable = true) }
                runCatching { DocumentsContract.deleteDocument(cr, doc) }
            }
        } finally { pw.fill(' ') }
        prefs(c).edit().putLong(PREF_LAST_BACKUP, System.currentTimeMillis() / 1000).apply()
        val removed = thinOut(c, folder)
        return "Backup saved: $name" + if (removed > 0) " ($removed old copies removed)" else ""
    }

    private fun list(c: Context, folder: Uri, includePartial: Boolean = false): Map<String, Uri> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
        val out = HashMap<String, Uri>()
        c.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cur ->
            while (cur.moveToNext()) {
                val n = cur.getString(1) ?: continue
                if (n.startsWith(PREFIX) && (n.endsWith(EXT) || (includePartial && n.endsWith("$EXT.partial")))) out[n] = DocumentsContract.buildDocumentUriUsingTree(folder, cur.getString(0))
            }
        }
        return out
    }

    /** Names of files to keep: newest 30 days, and the first file of each of the last 12 months. */
    fun keep(names: Collection<String>): Set<String> {
        val dated = names.mapNotNull { n -> runCatching { LocalDate.parse(n.removePrefix(PREFIX).removeSuffix(EXT)) }.getOrNull()?.let { it to n } }.sortedByDescending { it.first }
        val keep = HashSet<String>()
        dated.take(30).forEach { keep += it.second }
        dated.groupBy { YearMonth.from(it.first) }.entries.sortedByDescending { it.key }.take(12).forEach { (_, l) -> keep += l.minByOrNull { it.first }!!.second }
        return keep
    }

    private fun thinOut(c: Context, folder: Uri): Int {
        val files = list(c, folder)
        val keep = keep(files.keys)
        var removed = 0
        for ((n, uri) in files) if (n !in keep && runCatching { DocumentsContract.deleteDocument(c.contentResolver, uri) }.getOrDefault(false)) removed++
        return removed
    }
}
