// SPDX-License-Identifier: AGPL-3.0-or-later
package app.gyrolet.mpvrx.domain.thumbnail

import android.graphics.Bitmap
import android.net.Uri
import app.gyrolet.mpvrx.domain.media.model.Video
import app.gyrolet.mpvrx.domain.network.NetworkPlaybackUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal fun isLocalArtworkSource(source: String?): Boolean {
  if (source.isNullOrBlank()) return false
  return Uri.parse(source).scheme.let { it == null || it == "file" || it == "content" }
}

/** Playback, widgets and local music use the same generator and cache as browser thumbnails. */
internal suspend fun ThumbnailRepository.getArtwork(
  source: String?,
  artworkUri: String? = null,
  isAudio: Boolean = true,
  widthPx: Int = 960,
  heightPx: Int = widthPx,
): Bitmap? =
  withContext(Dispatchers.IO) {
    if (!isLocalArtworkSource(source)) {
      val embedded = EmbeddedArtworkResolver.decodeArtworkUri(artworkContext, artworkUri)
      if (embedded != null) return@withContext embedded
      if (isAudio) {
        return@withContext source?.let(NetworkPlaybackUri::parse)?.let {
          getNetworkAudioArtwork(it.connectionId, it.path.value, maxOf(widthPx, heightPx))
        }
      }
      val rawNetwork = source?.takeIf { it.isNotBlank() } ?: return@withContext null
      val networkUri = Uri.parse(rawNetwork)
      val networkName =
        NetworkPlaybackUri.parse(rawNetwork)?.path?.segments?.lastOrNull()
          ?: networkUri.lastPathSegment.orEmpty()
      return@withContext getThumbnail(
        Video(
          id = 0L,
          title = networkName,
          displayName = networkName,
          path = rawNetwork,
          uri = networkUri,
          duration = 0L,
          durationFormatted = "",
          size = 0L,
          sizeFormatted = "",
          dateModified = 0L,
          dateAdded = 0L,
          mimeType = "video/*",
          bucketId = "",
          bucketDisplayName = "",
          width = 0,
          height = 0,
          fps = 0f,
          resolution = "",
          isAudio = false,
        ),
        widthPx,
        heightPx,
      )
    }
    val raw = checkNotNull(source)
    val parsed = Uri.parse(raw)
    val path = if (parsed.scheme == "file") parsed.path ?: raw else raw
    val uri = if (parsed.scheme == null) Uri.fromFile(File(path)) else parsed
    val name = uri.lastPathSegment.orEmpty()
    getThumbnail(
      Video(
        id = 0L,
        title = name,
        displayName = name,
        path = path,
        uri = uri,
        duration = 0L,
        durationFormatted = "",
        size = 0L,
        sizeFormatted = "",
        dateModified = 0L,
        dateAdded = 0L,
        mimeType = if (isAudio) "audio/*" else "video/*",
        bucketId = "",
        bucketDisplayName = "",
        width = 0,
        height = 0,
        fps = 0f,
        resolution = "",
        isAudio = isAudio,
      ),
      widthPx,
      heightPx,
    )
  }
