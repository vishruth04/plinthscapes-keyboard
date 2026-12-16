/*
 * Plinthscapes Keyboard - nightly password-locked backup into a folder the owner picked.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * The keyboard has no internet permission. It writes plinthscapes-keyboard-YYYY-MM-DD.pskb into the chosen folder
 * (Storage Access Framework); Syncthing or another app copies that folder to the mini PC, which can also send it on
 * to Google Drive. Keeps the newest 30 daily files plus the first file of each of the last 12 months.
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

    /** Everything a restore needs besides the memory: journal months and the snippets text. */
    fun extras(c: Context): Map<String, ByteArray> {
        val j = PlinthscapesLearning.journal() ?: JournalStore(c)
        return j.months().associate { "journal/$it" to j.exportPlain(it) }
    }

    /** Writes tonight's file and thins out old ones. Returns a log line, or null when no folder is set. */
    fun run(c: Context): String? {
        val folder = prefs(c).getString(PREF_FOLDER, null)?.let { Uri.parse(it) } ?: return null
        val pw = password(c) ?: return null
        val cr = c.contentResolver
        val tree = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
        val name = PREFIX + LocalDate.now() + EXT
        val existing = list(c, folder)
        existing[name]?.let { DocumentsContract.deleteDocument(cr, it) } // replace today's file if run twice
        val doc = DocumentsContract.createDocument(cr, tree, "application/octet-stream", name) ?: return "Backup failed: could not create a file in the folder"
        try {
            cr.openOutputStream(doc)!!.use { out ->
                PlinthscapesBackup.write(PlinthscapesLearning.memory, prefs(c).getString(PREF_SNIPPETS, "") ?: "", pw, out, extras(c))
            }
        } finally { pw.fill(' ') }
        prefs(c).edit().putLong(PREF_LAST_BACKUP, System.currentTimeMillis() / 1000).apply()
        val removed = thinOut(c, folder)
        return "Backup saved: $name" + if (removed > 0) " ($removed old copies removed)" else ""
    }

    private fun list(c: Context, folder: Uri): Map<String, Uri> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
        val out = HashMap<String, Uri>()
        c.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cur ->
            while (cur.moveToNext()) {
                val n = cur.getString(1) ?: continue
                if (n.startsWith(PREFIX) && n.endsWith(EXT)) out[n] = DocumentsContract.buildDocumentUriUsingTree(folder, cur.getString(0))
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
