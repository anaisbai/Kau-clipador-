package com.coldclipador.capture

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore

/**
 * Lists and bounds Cold Clipador's gallery videos.
 *
 * Only videos inside Movies/ColdClipador are managed. The oldest entries are
 * removed first when the configured limit is exceeded; unrelated gallery media
 * is never touched.
 */
class GalleryClipRepository(
    private val resolver: ContentResolver,
    private val maxClips: Int = DEFAULT_MAX_CLIPS
) {
    data class Clip(
        val uri: Uri,
        val displayName: String,
        val dateAddedSeconds: Long,
        val sizeBytes: Long
    )

    init {
        require(maxClips in 1..DEFAULT_MAX_CLIPS) {
            "O limite de vídeos deve ficar entre 1 e $DEFAULT_MAX_CLIPS."
        }
    }

    fun listNewestFirst(): List<Clip> {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.RELATIVE_PATH
        )
        val clips = mutableListOf<Clip>()
        resolver.query(
            collection,
            projection,
            "${MediaStore.Video.Media.RELATIVE_PATH}=?",
            arrayOf(GALLERY_RELATIVE_PATH),
            "${MediaStore.Video.Media.DATE_ADDED} DESC, ${MediaStore.Video.Media._ID} DESC"
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idColumn)
                clips += Clip(
                    uri = ContentUris.withAppendedId(collection, id),
                    displayName = cursor.getString(nameColumn) ?: "ColdClip_$id.mp4",
                    dateAddedSeconds = cursor.getLong(dateColumn),
                    sizeBytes = cursor.getLong(sizeColumn)
                )
            }
        }
        return clips
    }

    /** Deletes only oldest Cold Clipador videos until at most maxClips remain. */
    fun enforceLimit(): Int {
        val newestFirst = listNewestFirst()
        if (newestFirst.size <= maxClips) return 0
        var deleted = 0
        newestFirst.drop(maxClips).asReversed().forEach { clip ->
            if (resolver.delete(clip.uri, null, null) == 1) deleted++
        }
        return deleted
    }

    fun delete(clip: Clip): Boolean {
        // Refuse URIs outside the app's own gallery folder.
        val owned = listNewestFirst().any { it.uri == clip.uri }
        return owned && resolver.delete(clip.uri, null, null) == 1
    }

    companion object {
        const val DEFAULT_MAX_CLIPS = 100
        const val GALLERY_RELATIVE_PATH = "Movies/ColdClipador/"
    }
}
