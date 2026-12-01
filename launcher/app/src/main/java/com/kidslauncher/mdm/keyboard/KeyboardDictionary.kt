package com.kidslauncher.mdm.keyboard

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.FileProvider
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.DeviceCredentials
import com.kidslauncher.mdm.server.createMdmApi
import kotlinx.coroutines.CancellationException
import java.io.File
import java.security.MessageDigest

private const val LOG_TAG = "KeyboardDictionary"

/** The copies' folder in the cache (`res/xml/share_paths.xml`'s `keyboard`), and the one file's name. */
private const val DIR = "keyboard"
private const val FILE = "main_nb.dict"

/** The download's whole call (7.6 MB; the server streams it through from Codeberg). */
private const val CALL_TIMEOUT_MS = 10 * 60_000L

/**
 * Design 154 §3.5 (rev 3): the Norwegian dictionary for HeliBoard - downloaded from the server (which streams it through
 * from its pinned URL and stores nothing), checked by size and SHA-256 against [KEYBOARD_DICTIONARY_NB], and handed to
 * HeliBoard through the `${applicationId}.share` FileProvider, whose "Add dictionary?" the parent answers. Any network:
 * the parent's own tap, once (catalog downloads wait for Wi-Fi because they run unattended). The copy is deleted when the
 * flow resumes and before every download ([deleteCopy]).
 */
object KeyboardDictionary {
    /** One download's end. [retryAfterSec] is a 503's `Retry-After`. */
    sealed interface Download {
        data class Ok(val file: File) : Download
        /** The server doesn't list it (an older server): not retried. */
        data object NotFound : Download
        data class Failed(val retryAfterSec: Long? = null) : Download
    }

    private fun dir(context: Context) = File(context.cacheDir, DIR)

    /** The copy and any partial download gone. Never throws. */
    fun deleteCopy(context: Context) {
        try {
            dir(context).listFiles()?.forEach { it.delete() }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't delete the copy: ${e.javaClass.simpleName}")
        }
    }

    /** HeliBoard's dictionary view, as a probe the flow's screen can show "Åpne" for: `null` unless HeliBoard is
     * installed, not suspended, and declares the view. */
    fun handOffProbe(context: Context): Intent? = try {
        val pm = context.packageManager
        val suspended = pm.isPackageSuspended(HELIBOARD)
        val probe = Intent(Intent.ACTION_VIEW).setPackage(HELIBOARD)
        val resolves = pm.queryIntentActivities(
            Intent(Intent.ACTION_VIEW).setPackage(HELIBOARD).setDataAndType(android.net.Uri.parse("content://x/y.dict"), "application/octet-stream"),
            PackageManager.ResolveInfoFlags.of(0L),
        ).isNotEmpty()
        probe.takeIf { !suspended && resolves }
    } catch (e: Exception) {
        null
    }

    /** One download into the cache, checked; the copy is complete only when it has the size and the hash. Off the main
     * thread. */
    suspend fun download(context: Context, entry: KeyboardDictionaryEntry = KEYBOARD_DICTIONARY_NB): Download {
        val app = context.applicationContext
        deleteCopy(app)
        val dir = dir(app).apply { mkdirs() }
        val part = File(dir, "$FILE.part")
        return try {
            val url = LauncherPreferences.mdm().serverUrl()
            val credential = DeviceCredentials.current()
            if (url.isNullOrBlank() || credential == null) return Download.Failed()
            val response = createMdmApi(url, credential, callTimeoutMs = CALL_TIMEOUT_MS).getKeyboardDictionary(entry.sha256)
            val body = response.body()
            if (response.code() == 404) {
                body?.close()
                Log.w(LOG_TAG, "The server doesn't list the dictionary")
                return Download.NotFound
            }
            if (!response.isSuccessful || body == null) {
                body?.close()
                Log.w(LOG_TAG, "The dictionary: HTTP ${response.code()}")
                return Download.Failed(response.headers()["Retry-After"]?.trim()?.toLongOrNull())
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            body.use { b ->
                b.byteStream().use { input ->
                    part.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            written += n
                            if (written > entry.size) throw IllegalStateException("longer than its size")
                            digest.update(buffer, 0, n)
                            out.write(buffer, 0, n)
                        }
                    }
                }
            }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (written != entry.size || sha != entry.sha256) {
                Log.w(LOG_TAG, "The dictionary didn't check out ($written bytes)")
                part.delete()
                return Download.Failed()
            }
            val file = File(dir, FILE)
            if (part.renameTo(file)) Download.Ok(file) else Download.Failed()
        } catch (e: CancellationException) {
            part.delete()
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "The dictionary's download failed: ${e.javaClass.simpleName}")
            part.delete()
            Download.Failed()
        }
    }

    /** §3.5: HeliBoard's "Add dictionary" for [file] - its own filter (content scheme, `.dict`), read access granted to it
     * alone. */
    fun handOff(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.share", file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/octet-stream")
            .setPackage(HELIBOARD)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
