package com.sidephone.aviary.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File

/**
 * Exports and restores linked account keys/credentials for Signal, iMessage, and Instagram into
 * [BackupAccounts] so [LocalBackup] can encrypt them inside the passphrase-protected `.rlbk` file.
 *
 * The AndroidKeyStore MasterKey itself is non-extractable hardware/keystore material and is never
 * exported; instead, EncryptedSharedPreferences decrypts entries in memory for re-encryption under
 * the user's backup passphrase, and on restore writes them back into EncryptedSharedPreferences
 * wrapped by the destination phone's own MasterKey. No key or token is ever logged or written to
 * plaintext storage outside the app's encrypted stores / native config directory.
 */
object AccountBackup {

    fun exportAccounts(context: Context): BackupAccounts {
        val signalAccount = readTypedPrefs(encryptedPrefs(context, PREFS_SIGNAL_ACCOUNT))
        val signalStore = readTypedPrefs(encryptedPrefs(context, PREFS_SIGNAL_STORE))
        val contactNames = readStringPrefs(encryptedPrefs(context, PREFS_CONTACT_NAMES))
        val instagramAccount = readStringPrefs(encryptedPrefs(context, PREFS_INSTAGRAM_ACCOUNT))
        val instagramDevice = readStringPrefs(encryptedPrefs(context, PREFS_INSTAGRAM_DEVICE))
        val imessagePrefs = readTypedPrefs(context.getSharedPreferences(PREFS_IMESSAGE, Context.MODE_PRIVATE))
        val imessageFiles = collectFiles(File(context.filesDir, DIR_IMESSAGE), excludeRootDirs = emptySet())
        val imessageAdiFiles = collectFiles(File(context.filesDir, DIR_ADI), excludeRootDirs = setOf("lib"))
        return BackupAccounts(
            signalAccount = signalAccount,
            signalStore = signalStore,
            contactNames = contactNames,
            instagramAccount = instagramAccount,
            instagramDevice = instagramDevice,
            imessagePrefs = imessagePrefs,
            imessageFiles = imessageFiles,
            imessageAdiFiles = imessageAdiFiles,
        )
    }

    /**
     * Restore backed-up account credentials into the local stores. Only touches a transport's store
     * when the backup actually contains data for that transport, so older v1/v2 backups without
     * account keys never wipe current links.
     */
    fun restoreAccounts(context: Context, accounts: BackupAccounts) {
        if (!accounts.hasAny) return
        if (accounts.hasSignal) {
            writeTypedPrefs(encryptedPrefs(context, PREFS_SIGNAL_ACCOUNT), accounts.signalAccount)
            writeTypedPrefs(encryptedPrefs(context, PREFS_SIGNAL_STORE), accounts.signalStore)
        }
        if (accounts.contactNames.isNotEmpty()) {
            writeStringPrefs(encryptedPrefs(context, PREFS_CONTACT_NAMES), accounts.contactNames)
        }
        if (accounts.hasInstagram) {
            writeStringPrefs(encryptedPrefs(context, PREFS_INSTAGRAM_ACCOUNT), accounts.instagramAccount)
            if (accounts.instagramDevice.isNotEmpty()) {
                writeStringPrefs(encryptedPrefs(context, PREFS_INSTAGRAM_DEVICE), accounts.instagramDevice)
            }
        }
        if (accounts.hasImessage) {
            writeTypedPrefs(
                context.getSharedPreferences(PREFS_IMESSAGE, Context.MODE_PRIVATE),
                accounts.imessagePrefs,
            )
            restoreFiles(File(context.filesDir, DIR_IMESSAGE), accounts.imessageFiles, clearExisting = true)
            if (accounts.imessageAdiFiles.isNotEmpty()) {
                restoreFiles(File(context.filesDir, DIR_ADI), accounts.imessageAdiFiles, clearExisting = false)
            }
        }
    }

    private fun encryptedPrefs(context: Context, name: String): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context, name, masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    internal fun readTypedPrefs(prefs: SharedPreferences): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for ((k, v) in prefs.all) {
            if (v == null) continue
            when (v) {
                is String, is Int, is Long, is Boolean, is Float -> out[k] = v
                is Set<*> -> out[k] = v.filterIsInstance<String>().toSet()
            }
        }
        return out
    }

    internal fun readStringPrefs(prefs: SharedPreferences): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in prefs.all) {
            if (v is String) out[k] = v
        }
        return out
    }

    internal fun writeTypedPrefs(prefs: SharedPreferences, entries: Map<String, Any>) {
        val edit = prefs.edit().clear()
        for ((k, v) in entries) {
            when (v) {
                is String -> edit.putString(k, v)
                is Int -> edit.putInt(k, v)
                is Long -> edit.putLong(k, v)
                is Boolean -> edit.putBoolean(k, v)
                is Float -> edit.putFloat(k, v)
                is Set<*> -> edit.putStringSet(k, v.filterIsInstance<String>().toSet())
            }
        }
        check(edit.commit()) { "Couldn't write restored account settings" }
    }

    internal fun writeStringPrefs(prefs: SharedPreferences, entries: Map<String, String>) {
        val edit = prefs.edit().clear()
        for ((k, v) in entries) edit.putString(k, v)
        check(edit.commit()) { "Couldn't write restored account settings" }
    }

    internal fun collectFiles(root: File, excludeRootDirs: Set<String>): List<BackupFile> {
        if (!root.isDirectory) return emptyList()
        val out = ArrayList<BackupFile>()
        fun walk(dir: File, prefix: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    if (prefix.isEmpty() && child.name in excludeRootDirs) continue
                    walk(child, rel)
                } else if (child.isFile && LocalBackup.isSafeRelativeBackupPath(rel)) {
                    val bytes = runCatching { child.readBytes() }.getOrNull() ?: continue
                    out += BackupFile(name = rel, bytes = bytes)
                }
            }
        }
        walk(root, "")
        return out
    }

    internal fun restoreFiles(root: File, files: List<BackupFile>, clearExisting: Boolean) {
        root.mkdirs()
        val canonicalRoot = root.canonicalFile
        if (clearExisting) {
            root.listFiles()?.forEach { child ->
                if (child.isFile) runCatching { child.delete() }
            }
        }
        for (f in files) {
            if (!LocalBackup.isSafeRelativeBackupPath(f.name, allowLib = false)) continue
            val target = File(root, f.name)
            val canonicalTarget = target.canonicalFile
            if (!canonicalTarget.path.startsWith(canonicalRoot.path + File.separator)) continue
            target.parentFile?.mkdirs()
            target.writeBytes(f.bytes)
        }
    }

    private const val PREFS_SIGNAL_ACCOUNT = "aviary_signal"
    private const val PREFS_SIGNAL_STORE = "aviary_signal_store"
    private const val PREFS_CONTACT_NAMES = "aviary_names"
    private const val PREFS_INSTAGRAM_ACCOUNT = "instagram_account"
    private const val PREFS_INSTAGRAM_DEVICE = "instagram_device"
    private const val PREFS_IMESSAGE = "imessage"
    private const val DIR_IMESSAGE = "imessage"
    private const val DIR_ADI = "adi"
}
