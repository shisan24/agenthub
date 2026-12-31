package com.tangxy.agenthub.data

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi

/** Result of a save-to-device attempt. */
sealed class SaveOutcome {
    data class Saved(val displayName: String, val relativePath: String, val uri: String) : SaveOutcome()
    data class Failed(val message: String) : SaveOutcome()
    /** Pre-API 29: MediaStore inserts without permissions are unavailable — use ACTION_CREATE_DOCUMENT. */
    object NeedsDocumentPicker : SaveOutcome()
}

/**
 * Saves previewed text/images into shared storage through MediaStore (API 29+):
 * text → Downloads/AgentHub, image → Pictures/AgentHub. Never overwrites: an existing name gets
 * " (1)", " (2)"… before the extension. API < 29 falls back to ACTION_CREATE_DOCUMENT (caller).
 */
object FileSaver {

    fun saveText(context: Context, name: String, mime: String?, text: String): SaveOutcome {
        val clean = SaveNames.sanitize(name)
        val bytes = text.toByteArray(Charsets.UTF_8)
        val mimeType = SaveNames.mimeFor(clean, mime?.takeIf { it.isNotBlank() } ?: "text/plain")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return SaveOutcome.NeedsDocumentPicker
        return saveBytes(context, clean, mimeType, SaveNames.downloadsRelative(), bytes, MediaStore.Downloads.EXTERNAL_CONTENT_URI)
    }

    fun saveImage(context: Context, name: String, mime: String?, bytes: ByteArray): SaveOutcome {
        val clean = SaveNames.sanitize(name, fallback = "image.png")
        val mimeType = SaveNames.mimeFor(clean, mime?.takeIf { it.isNotBlank() } ?: "image/png")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return SaveOutcome.NeedsDocumentPicker
        return saveBytes(context, clean, mimeType, SaveNames.picturesRelative(), bytes, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveBytes(
        context: Context,
        cleanName: String,
        mimeType: String,
        relativePath: String,
        bytes: ByteArray,
        collection: Uri,
    ): SaveOutcome {
        val resolver = context.contentResolver
        return try {
            val taken = existingNames(resolver, collection, relativePath)
            var index = 0
            var candidate = cleanName
            while (candidate in taken && index < 500) {
                index++
                candidate = SaveNames.withIndex(cleanName, index)
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, candidate)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: return SaveOutcome.Failed("系统未允许写入保存目录")
            try {
                val stream = resolver.openOutputStream(uri)
                    ?: throw IllegalStateException("无法打开输出流")
                stream.use { it.write(bytes) }
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
            SaveOutcome.Saved(displayName = candidate, relativePath = relativePath, uri = uri.toString())
        } catch (e: Exception) {
            SaveOutcome.Failed(e.message?.takeIf { it.isNotBlank() } ?: "保存失败")
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun existingNames(resolver: ContentResolver, collection: Uri, relativePath: String): Set<String> {
        val rel = if (relativePath.endsWith("/")) relativePath else "$relativePath/"
        val out = HashSet<String>()
        runCatching {
            resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                arrayOf(rel),
                null,
            )?.use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.let { out.add(it) }
                }
            }
        }
        return out
    }

    /** Writes text through a SAF uri returned by ACTION_CREATE_DOCUMENT (pre-API 29 fallback). */
    fun writeToDocument(context: Context, uri: Uri, text: String): SaveOutcome {
        return try {
            val stream = context.contentResolver.openOutputStream(uri, "wt")
                ?: return SaveOutcome.Failed("无法写入所选位置")
            stream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "document"
            SaveOutcome.Saved(displayName = name, relativePath = "", uri = uri.toString())
        } catch (e: Exception) {
            SaveOutcome.Failed(e.message?.takeIf { it.isNotBlank() } ?: "保存失败")
        }
    }
}
