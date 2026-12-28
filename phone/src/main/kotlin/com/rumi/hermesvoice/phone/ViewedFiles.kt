package com.rumi.hermesvoice.phone

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.rumi.hermesvoice.core.attachments.FilePreview
import com.rumi.hermesvoice.core.attachments.PreviewKind
import com.rumi.hermesvoice.l10n.tr
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** What the viewer shows: the file's own bytes (bounded by the preview limit), its decided kind, and its cache copy. */
class ViewedAttachment(
    val name: String,
    val mimeType: String,
    val kind: PreviewKind,
    val size: Int,
    /** The bounded text of a [PreviewKind.TEXT] file; null for the others. */
    val text: String?,
    /** The app-cache copy used for PDF rendering and "Open with". */
    val file: File,
    internal val bytes: ByteArray,
)

enum class ViewerPhase { LOADING, READY, FAILED }

class AttachmentViewerState(val title: String, val phase: ViewerPhase, val file: ViewedAttachment? = null, val error: String? = null)

/**
 * C136 (owner126 N03, owner127): the bytes of attachments this phone already received for its viewer, in memory only and bounded
 * ([MAX_ENTRIES], [MAX_BYTES]), so opening the same attachment again does not download it again. An entry is found only by its full
 * identity: the sign-in it was received under, its conversation, the message row and uid that carry it and the reference itself. The
 * caller still checks the conversation's read authority and the sign-in before using it. Only files read whole (within the preview limit)
 * are kept; nothing is written to disk here, and "Delete chat messages" clears it.
 *
 * C138 (review137 F5): it is also emptied when the sign-in ends or changes (sign-out, another account or connection, a sign-in that can no
 * longer be read, a lost authorization), and a removed or revoked conversation's entries leave it ([forget]). Live files are not here.
 */
internal class ViewedAttachmentCache {
    class Entry(val name: String, val mimeType: String, val bytes: ByteArray)

    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > MAX_ENTRIES
    }

    @Synchronized fun get(key: String): Entry? = entries[key]

    @Synchronized fun put(key: String, entry: Entry) {
        if (entry.bytes.size.toLong() > MAX_BYTES) return
        entries[key] = entry
        var total = entries.values.sumOf { it.bytes.size.toLong() }
        // Oldest first (a snapshot: reading an access-ordered map while iterating it would reorder it).
        for (k in entries.keys.toList()) {
            if (total <= MAX_BYTES) break
            if (k == key) continue
            total -= entries.remove(k)?.bytes?.size?.toLong() ?: 0L
        }
    }

    @Synchronized fun clear() = entries.clear()

    /** C138 (F5): every entry of the conversations [sessionIds] (of any sign-in) leaves. */
    @Synchronized fun forget(sessionIds: Set<String>) {
        if (sessionIds.isEmpty()) return
        entries.keys.removeIf { key -> key.split(SEPARATOR).getOrNull(1) in sessionIds }
    }

    /** C138 (F5): how many entries are held (memory only; for the owner's checks). */
    @Synchronized fun size(): Int = entries.size

    companion object {
        private const val SEPARATOR = "\u0000"
        const val MAX_ENTRIES = 8
        const val MAX_BYTES = 32L * 1024 * 1024
        fun key(namespace: String, sessionId: String, rowId: Long, messageUid: String, kind: String, path: String, name: String): String =
            listOf(namespace, sessionId, rowId.toString(), messageUid, kind, path, name).joinToString(SEPARATOR)
    }
}

/**
 * The folder of files being viewed: inside the app's cache ("viewed/"), under names that cannot leave it, emptied when the
 * viewer closes and whenever the app starts. It is the only place the app's FileProvider shares besides the diagnostics.
 */
internal object ViewedFiles {
    const val SUBDIR = "viewed"
    private val counter = AtomicLong(0)

    fun dir(context: Context): File = File(context.cacheDir, SUBDIR)

    /** A new unique path inside the viewed folder; nothing exists there yet. */
    fun reserve(context: Context, name: String): File {
        val dir = dir(context).also { it.mkdirs() }
        val file = File(dir, "${counter.incrementAndGet()}-${FilePreview.safeStorageName(name)}")
        check(file.canonicalFile.parentFile == dir.canonicalFile) { "unsafe cache name" }
        return file
    }

    fun write(context: Context, name: String, bytes: ByteArray): File {
        val file = reserve(context, name)
        try {
            file.writeBytes(bytes)
            return file
        } catch (error: Throwable) {
            runCatching { file.delete() } // A partial write has not transferred ownership to the caller.
            throw error
        }
    }

    /** The first bytes of [file] that classification and the text preview look at: the same decision as for the whole file. */
    fun head(file: File, limit: Int = FilePreview.MAX_TEXT_BYTES + 1): ByteArray =
        file.inputStream().use { input ->
            val buffer = ByteArray(limit)
            var filled = 0
            while (filled < limit) {
                val n = input.read(buffer, filled, limit - filled)
                if (n < 0) break
                filled += n
            }
            if (filled == limit) buffer else buffer.copyOf(filled)
        }

    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { runCatching { it.delete() } }
    }

    /** True when [file] is a direct child of the viewed folder (the only files the provider may hand out for viewing). */
    fun shareable(context: Context, file: File): Boolean =
        runCatching { file.canonicalFile.parentFile == dir(context).canonicalFile && file.isFile }.getOrDefault(false)

    /** The "Open with" chooser for [viewed]: its cache copy as a scoped read-only content:// grant, never a file path or URL. */
    fun openWithIntent(
        context: Context,
        viewed: ViewedAttachment,
        uriFor: (File) -> Uri = { FileProvider.getUriForFile(context, "${context.packageName}.diagshare", it) },
    ): Intent? {
        val file = viewed.file.takeIf { shareable(context, it) } ?: return null
        val uri: Uri = uriFor(file)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, viewed.mimeType).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(view, context.tr("Open with")).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).also {
            it.clipData = android.content.ClipData.newRawUri("attachment", uri)
        }
    }
}
