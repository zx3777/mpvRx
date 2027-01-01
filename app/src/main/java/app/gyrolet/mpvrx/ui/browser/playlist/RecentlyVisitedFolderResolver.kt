/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.ui.browser.playlist

import android.net.Uri
import app.gyrolet.mpvrx.database.entities.RecentlyPlayedEntity
import app.gyrolet.mpvrx.domain.network.NetworkConnection
import app.gyrolet.mpvrx.domain.network.NetworkPath
import app.gyrolet.mpvrx.domain.network.NetworkPlaybackUri
import app.gyrolet.mpvrx.domain.network.NetworkProtocol
import app.gyrolet.mpvrx.utils.history.RecentlyPlayedOps
import app.gyrolet.mpvrx.utils.media.ScopedHiddenFolderScanner
import app.gyrolet.mpvrx.utils.media.fileExtension
import app.gyrolet.mpvrx.utils.storage.FileTypeUtils
import app.gyrolet.mpvrx.utils.storage.leafStorageName
import app.gyrolet.mpvrx.utils.storage.storagePathKey
import java.io.File

sealed class RecentlyVisitedFolderTarget {
  data class LocalFolder(
    val path: String,
    val name: String,
  ) : RecentlyVisitedFolderTarget()

  data class NetworkFolder(
    val connectionId: Long,
    val connectionName: String,
    val protocol: NetworkProtocol,
    val path: String,
    val name: String,
  ) : RecentlyVisitedFolderTarget()

  data class DirectNetworkFolder(
    val scheme: String,
    val host: String,
    val folderUrl: String,
    val displayPath: String,
    val name: String,
    val sampleVideoUrl: String,
    val sampleVideoTitle: String,
  ) : RecentlyVisitedFolderTarget()
}

data class RecentlyVisitedFolder(
  val key: String,
  val name: String,
  val subtitle: String,
  /** Null means a local folder, unless [isNetwork] is true for an unmatched direct network URL. */
  val protocol: NetworkProtocol?,
  val isNetwork: Boolean,
  val protocolLabel: String? = null,
  val videoCount: Int,
  val lastPlayedAt: Long,
  val lastPlayedVideoName: String,
  val target: RecentlyVisitedFolderTarget,
)

object RecentlyVisitedFolderResolver {
  private val DIRECT_NETWORK_SCHEMES =
    setOf("smb", "ftp", "ftps", "sftp", "webdav", "webdavs")

  private data class FolderAccumulator(
    val key: String,
    val name: String,
    val subtitle: String,
    val protocol: NetworkProtocol?,
    val isNetwork: Boolean,
    val protocolLabel: String?,
    val target: RecentlyVisitedFolderTarget,
    var lastPlayedAt: Long,
    var lastPlayedVideoName: String,
    val videoKeys: MutableSet<String>,
  )

  /**
   * Resolves distinct parent folders for recently played videos (both local storage and network
   * shares such as SMB, FTP, FTPS, SFTP, WebDAV, and DLNA), ordered newest-first.
   */
  fun resolveFolders(
    entities: List<RecentlyPlayedEntity>,
    connections: List<NetworkConnection>,
  ): List<RecentlyVisitedFolder> {
    if (entities.isEmpty()) return emptyList()

    val connectionsById = connections.associateBy(NetworkConnection::id)
    val activeConnections = connections.filterNot(NetworkConnection::isDeleted)
    val accumulators = LinkedHashMap<String, FolderAccumulator>()

    for (entity in entities.sortedByDescending { it.timestamp }) {
      val filePath = entity.filePath.trim()
      if (filePath.isBlank()) continue
      if (isStreamingPlaylist(filePath)) continue
      if (isPureAudioEntity(entity)) continue

      val resolved = resolveSingleEntity(entity, connectionsById, activeConnections) ?: continue
      val existing = accumulators[resolved.key]
      if (existing == null) {
        accumulators[resolved.key] =
          FolderAccumulator(
            key = resolved.key,
            name = resolved.name,
            subtitle = resolved.subtitle,
            protocol = resolved.protocol,
            isNetwork = resolved.isNetwork,
            protocolLabel = resolved.protocolLabel,
            target = resolved.target,
            lastPlayedAt = entity.timestamp,
            lastPlayedVideoName = resolved.lastPlayedVideoName,
            videoKeys = linkedSetOf(resolved.videoKey),
          )
      } else {
        existing.videoKeys.add(resolved.videoKey)
        if (entity.timestamp > existing.lastPlayedAt) {
          existing.lastPlayedAt = entity.timestamp
          existing.lastPlayedVideoName = resolved.lastPlayedVideoName
        }
      }
    }

    return accumulators.values
      .sortedByDescending { it.lastPlayedAt }
      .map { acc ->
        RecentlyVisitedFolder(
          key = acc.key,
          name = acc.name,
          subtitle = acc.subtitle,
          protocol = acc.protocol,
          isNetwork = acc.isNetwork,
          protocolLabel = acc.protocolLabel,
          videoCount = acc.videoKeys.size,
          lastPlayedAt = acc.lastPlayedAt,
          lastPlayedVideoName = acc.lastPlayedVideoName,
          target = acc.target,
        )
      }
  }

  private data class ResolvedEntry(
    val key: String,
    val name: String,
    val subtitle: String,
    val protocol: NetworkProtocol?,
    val isNetwork: Boolean,
    val protocolLabel: String?,
    val target: RecentlyVisitedFolderTarget,
    val lastPlayedVideoName: String,
    val videoKey: String,
  )

  private fun resolveSingleEntity(
    entity: RecentlyPlayedEntity,
    connectionsById: Map<Long, NetworkConnection>,
    activeConnections: List<NetworkConnection>,
  ): ResolvedEntry? {
    val filePath = entity.filePath
    val displayTitle =
      entity.videoTitle?.takeIf { it.isNotBlank() }
        ?: entity.fileName.takeIf { it.isNotBlank() }
        ?: filePath.substringAfterLast('/')

    // 1. Saved network connection URI (mpvrx-network://<connectionId>/<path>)
    NetworkPlaybackUri.parse(filePath)?.let { reference ->
      val connection = connectionsById[reference.connectionId]
      val parentSegments = reference.path.segments.dropLast(1)
      val parentPath =
        if (parentSegments.isEmpty()) {
          NetworkPath.ROOT.value
        } else {
          "/${parentSegments.joinToString("/")}"
        }
      val connectionName = connection?.name?.takeIf { it.isNotBlank() } ?: "Network #${reference.connectionId}"
      val folderName = parentSegments.lastOrNull() ?: connectionName
      val protocol = connection?.protocol
      val subtitle = if (parentPath == "/") connectionName else "$connectionName · $parentPath"
      val target =
        if (connection != null && !connection.isDeleted) {
          RecentlyVisitedFolderTarget.NetworkFolder(
            connectionId = connection.id,
            connectionName = connectionName,
            protocol = connection.protocol,
            path = parentPath,
            name = folderName,
          )
        } else {
          RecentlyVisitedFolderTarget.DirectNetworkFolder(
            scheme = protocol?.name?.lowercase() ?: NetworkPlaybackUri.SCHEME,
            host = connection?.host ?: connectionName,
            folderUrl = parentPath,
            displayPath = subtitle,
            name = folderName,
            sampleVideoUrl = filePath,
            sampleVideoTitle = displayTitle,
          )
        }
      return ResolvedEntry(
        key = "network:${reference.connectionId}:$parentPath",
        name = folderName,
        subtitle = subtitle,
        protocol = protocol,
        isNetwork = true,
        protocolLabel = protocol?.displayName,
        target = target,
        lastPlayedVideoName = displayTitle,
        videoKey = filePath,
      )
    }

    val uri = Uri.parse(filePath)
    val scheme = uri.scheme?.lowercase()

    // 2. Direct SMB/FTP/FTPS/SFTP/WebDAV URI
    if (scheme != null && scheme in DIRECT_NETWORK_SCHEMES) {
      val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
      val decodedPath = uri.path.orEmpty()
      val segments = decodedPath.split('/').filter { it.isNotEmpty() }
      val parentSegments = segments.dropLast(1)
      val parentPath = if (parentSegments.isEmpty()) "/" else "/${parentSegments.joinToString("/")}"
      val protocol = protocolForScheme(scheme)

      // Try matching an existing saved connection on the same host & protocol
      val matchedConnection =
        activeConnections.firstOrNull { conn ->
          conn.protocol == protocol && conn.host.equals(host, ignoreCase = true)
        }
      if (matchedConnection != null) {
        val folderName = parentSegments.lastOrNull() ?: matchedConnection.name
        val subtitle = if (parentPath == "/") matchedConnection.name else "${matchedConnection.name} · $parentPath"
        return ResolvedEntry(
          key = "network:${matchedConnection.id}:$parentPath",
          name = folderName,
          subtitle = subtitle,
          protocol = matchedConnection.protocol,
          isNetwork = true,
          protocolLabel = matchedConnection.protocol.displayName,
          target =
            RecentlyVisitedFolderTarget.NetworkFolder(
              connectionId = matchedConnection.id,
              connectionName = matchedConnection.name,
              protocol = matchedConnection.protocol,
              path = parentPath,
              name = folderName,
            ),
          lastPlayedVideoName = displayTitle,
          videoKey = filePath,
        )
      }

      val folderName = parentSegments.lastOrNull() ?: host
      val displayPath = "$host$parentPath"
      val folderUrl = "$scheme://$host$parentPath"
      return ResolvedEntry(
        key = "uri:$scheme://$host$parentPath",
        name = folderName,
        subtitle = displayPath,
        protocol = protocol,
        isNetwork = true,
        protocolLabel = protocol?.displayName ?: scheme.uppercase(),
        target =
          RecentlyVisitedFolderTarget.DirectNetworkFolder(
            scheme = scheme,
            host = host,
            folderUrl = folderUrl,
            displayPath = displayPath,
            name = folderName,
            sampleVideoUrl = filePath,
            sampleVideoTitle = displayTitle,
          ),
        lastPlayedVideoName = displayTitle,
        videoKey = filePath,
      )
    }

    // 3. Local file path or MediaStore/SAF content URI
    val localPath =
      when {
        scheme == "content" ->
          RecentlyPlayedOps.localPathForKey(filePath).takeIf { it.startsWith("/") }
            ?: ScopedHiddenFolderScanner.localPathOf(uri)
        scheme == "file" -> uri.path ?: filePath.removePrefix("file://")
        filePath.startsWith("/") -> filePath
        else -> null
      } ?: return null

    val parentFile = File(localPath).parentFile ?: return null
    if (!parentFile.isDirectory) return null

    val folderPath = parentFile.absolutePath
    val folderName = leafStorageName(folderPath)
    val canonicalKey = storagePathKey(folderPath) ?: folderPath
    val canonicalVideoKey = storagePathKey(localPath) ?: localPath

    return ResolvedEntry(
      key = "local:$canonicalKey",
      name = folderName,
      subtitle = folderPath,
      protocol = null,
      isNetwork = false,
      protocolLabel = null,
      target =
        RecentlyVisitedFolderTarget.LocalFolder(
          path = folderPath,
          name = folderName,
        ),
      lastPlayedVideoName = displayTitle,
      videoKey = canonicalVideoKey,
    )
  }

  private fun protocolForScheme(scheme: String): NetworkProtocol? =
    when (scheme.lowercase()) {
      "smb" -> NetworkProtocol.SMB
      "ftp", "ftps" -> NetworkProtocol.FTP
      "sftp" -> NetworkProtocol.SFTP
      "webdav", "webdavs" -> NetworkProtocol.WEBDAV
      else -> null
    }

  private fun isPureAudioEntity(entity: RecentlyPlayedEntity): Boolean {
    val pathExt = entity.filePath.fileExtension().lowercase()
    if (pathExt in FileTypeUtils.VIDEO_EXTENSIONS) return false
    if (pathExt in FileTypeUtils.AUDIO_EXTENSIONS) return true

    val nameExt = entity.fileName.fileExtension().lowercase()
    if (nameExt in FileTypeUtils.VIDEO_EXTENSIONS) return false
    if (nameExt in FileTypeUtils.AUDIO_EXTENSIONS) return true

    if (entity.filePath.contains("/audio/", ignoreCase = true) && !entity.filePath.contains("/video/", ignoreCase = true)) {
      return true
    }
    return false
  }

  private fun isStreamingPlaylist(url: String): Boolean {
    val lower = url.lowercase()
    return lower.endsWith(".m3u") ||
      lower.endsWith(".m3u8") ||
      lower.endsWith(".mpd")
  }
}
