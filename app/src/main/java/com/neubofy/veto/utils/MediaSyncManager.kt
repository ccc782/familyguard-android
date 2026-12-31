package com.neubofy.veto.utils

import android.content.Context
import com.neubofy.veto.transports.Transport
import java.io.File

object MediaSyncManager {
    fun syncRecentMedia(
        context: Context,
        maxAgeMillis: Long = 60_000L,
        commandName: String? = null,
        originatingTransport: Transport<*>? = null
    ) {
        val dirs = listOf(
            MediaStorageManager.getPhotosDir(context),
            MediaStorageManager.getAudioDir(context),
            MediaStorageManager.getVideosDir(context)
        )
        val now = System.currentTimeMillis()
        dirs.forEach { dir ->
            dir.listFiles()?.filter { now - it.lastModified() <= maxAgeMillis }?.forEach { f ->
                originatingTransport?.send(context, "MEDIA_LOCAL:${f.absolutePath}", commandName ?: "media")
            }
        }
    }
}
