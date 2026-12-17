package org.jellyfin.mobile.player.source

import android.net.Uri
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.PlayMethod
import java.util.UUID

@Suppress("LongParameterList")
class LocalJellyfinMediaSource(
    itemId: UUID,
    item: BaseItemDto?,
    sourceInfo: MediaSourceInfo,
    playSessionId: String,
    playbackDetails: PlaybackDetails? = null,
    val remoteFileUri: Uri,
    val subtitleFiles: List<LocalSubtitleFile> = emptyList(),
) : JellyfinMediaSource(itemId, item, sourceInfo, playSessionId, playbackDetails) {
    override val playMethod: PlayMethod = PlayMethod.DIRECT_PLAY

    fun hasLocalSubtitle(index: Int): Boolean = subtitleFiles.any { it.index == index }
}

data class LocalSubtitleFile(
    val uri: Uri,
    val index: Int,
    val mimeType: String,
    val displayTitle: String,
    val language: String,
)
