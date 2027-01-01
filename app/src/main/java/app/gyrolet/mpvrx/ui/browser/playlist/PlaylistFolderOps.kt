/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.ui.browser.playlist

import android.content.Context
import app.gyrolet.mpvrx.database.repository.PlaylistItemInput
import app.gyrolet.mpvrx.database.repository.PlaylistRepository
import app.gyrolet.mpvrx.domain.browser.FileSystemItem
import app.gyrolet.mpvrx.domain.network.NetworkPlaybackUri
import app.gyrolet.mpvrx.domain.playlist.PlaylistFolderUri
import app.gyrolet.mpvrx.repository.MediaFileRepository
import app.gyrolet.mpvrx.repository.NetworkRepository
import app.gyrolet.mpvrx.ui.browser.networkstreaming.isPlayableNetworkMedia
import app.gyrolet.mpvrx.utils.sort.SortUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class FolderPlaylistCreationResult(
  val playlistId: Int,
  val playlistName: String,
  val itemCount: Int,
)

object PlaylistFolderOps {
  /**
   * Turns a local folder directly into a playlist containing its direct subfolders (as nested
   * folder items) and direct playable media files.
   */
  suspend fun createPlaylistFromLocalFolder(
    context: Context,
    playlistRepository: PlaylistRepository,
    folderPath: String,
    folderName: String,
    isAudio: Boolean = false,
  ): Result<FolderPlaylistCreationResult> =
    withContext(Dispatchers.IO) {
      try {
        val resolvedName =
          folderName.trim().ifBlank {
            File(folderPath).name.ifBlank { "Folder" }
          }
        val scanned =
          MediaFileRepository
            .scanDirectory(
              context = context,
              path = folderPath,
              showAllFileTypes = false,
              deferFileMetadata = true,
            ).getOrNull()
            .orEmpty()

        val folders =
          scanned
            .filterIsInstance<FileSystemItem.Folder>()
            .sortedWith(compareBy(SortUtils.NaturalOrderComparator.DEFAULT) { it.name })

        val scannedVideos =
          scanned
            .filterIsInstance<FileSystemItem.VideoFile>()
            .map { it.video }
            .filter { if (isAudio) it.isAudio else true }

        val videos =
          if (scannedVideos.isNotEmpty() || folders.isNotEmpty()) {
            scannedVideos
          } else {
            MediaFileRepository
              .getVideosInFolder(
                context = context,
                bucketId = folderPath,
                includeAudioOverride = if (isAudio) true else null,
                deferFileMetadata = true,
              ).filter { if (isAudio) it.isAudio else true }
          }.sortedWith(compareBy(SortUtils.NaturalOrderComparator.DEFAULT) { it.displayName })

        val items =
          buildList {
            folders.forEach { folder ->
              add(
                PlaylistItemInput(
                  filePath = PlaylistFolderUri.createLocal(folder.path),
                  fileName = folder.name,
                ),
              )
            }
            videos.forEach { video ->
              add(
                PlaylistItemInput(
                  filePath = video.path,
                  fileName = video.displayName,
                ),
              )
            }
          }

        if (items.isEmpty()) {
          return@withContext Result.failure(IllegalStateException("empty"))
        }

        val playlistId = playlistRepository.createPlaylist(name = resolvedName, isAudio = isAudio).toInt()
        playlistRepository.addItemsToPlaylist(playlistId, items)
        Result.success(
          FolderPlaylistCreationResult(
            playlistId = playlistId,
            playlistName = resolvedName,
            itemCount = items.size,
          ),
        )
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (e: Exception) {
        Result.failure(e)
      }
    }

  /**
   * Turns a network folder directly into a playlist containing its direct subfolders (as nested
   * folder items) and direct playable media files.
   */
  suspend fun createPlaylistFromNetworkFolder(
    playlistRepository: PlaylistRepository,
    networkRepository: NetworkRepository,
    connectionId: Long,
    connectionName: String,
    folderPath: String,
    folderName: String,
    includeAudio: Boolean = false,
  ): Result<FolderPlaylistCreationResult> =
    withContext(Dispatchers.IO) {
      try {
        val connection =
          networkRepository.getConnectionById(connectionId)
            ?: return@withContext Result.failure(IllegalStateException("Connection not found"))
        val resolvedConnectionName = connection.name.ifBlank { connectionName }
        val resolvedName =
          folderName.trim().ifBlank {
            folderPath.trimEnd('/').substringAfterLast('/').ifBlank { resolvedConnectionName }
          }
        val listed = networkRepository.listFiles(connection, folderPath).getOrThrow()

        val folders =
          listed
            .filter { it.isDirectory }
            .sortedWith(compareBy(SortUtils.NaturalOrderComparator.DEFAULT) { it.name })
        val mediaFiles =
          listed
            .filter { it.isPlayableNetworkMedia(includeAudio) }
            .sortedWith(compareBy(SortUtils.NaturalOrderComparator.DEFAULT) { it.name })

        val items =
          buildList {
            folders.forEach { folder ->
              add(
                PlaylistItemInput(
                  filePath = PlaylistFolderUri.createNetwork(connectionId, folder.path, resolvedConnectionName),
                  fileName = folder.name,
                ),
              )
            }
            mediaFiles.forEach { file ->
              add(
                PlaylistItemInput(
                  filePath = NetworkPlaybackUri.create(connectionId, file.path),
                  fileName = file.name,
                  fileSize = file.size.takeIf { it > 0L },
                ),
              )
            }
          }

        if (items.isEmpty()) {
          return@withContext Result.failure(IllegalStateException("empty"))
        }

        val playlistId = playlistRepository.createPlaylist(name = resolvedName, isAudio = false).toInt()
        playlistRepository.addItemsToPlaylist(playlistId, items)
        Result.success(
          FolderPlaylistCreationResult(
            playlistId = playlistId,
            playlistName = resolvedName,
            itemCount = items.size,
          ),
        )
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (e: Exception) {
        Result.failure(e)
      }
    }
}
