/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.domain.playlist

import android.net.Uri
import app.gyrolet.mpvrx.domain.network.NetworkPath

sealed interface PlaylistFolderRef {
  data class Local(
    val path: String,
  ) : PlaylistFolderRef

  data class Network(
    val connectionId: Long,
    val path: String,
    val connectionName: String? = null,
  ) : PlaylistFolderRef
}

/**
 * Encodes local and network folder entries inside `PlaylistItemEntity.filePath` without changing
 * the Room database schema.
 */
object PlaylistFolderUri {
  const val SCHEME = "mpvrx-folder"
  private const val HOST_LOCAL = "local"
  private const val HOST_NETWORK = "network"
  private const val PARAM_PATH = "path"
  private const val PARAM_NAME = "name"

  fun createLocal(path: String): String =
    Uri
      .Builder()
      .scheme(SCHEME)
      .authority(HOST_LOCAL)
      .appendQueryParameter(PARAM_PATH, path)
      .build()
      .toString()

  fun createNetwork(
    connectionId: Long,
    path: String,
    connectionName: String? = null,
  ): String {
    val normalizedPath = NetworkPath.from(path).value
    val builder =
      Uri
        .Builder()
        .scheme(SCHEME)
        .authority(HOST_NETWORK)
        .appendPath(connectionId.toString())
        .appendQueryParameter(PARAM_PATH, normalizedPath)
    if (!connectionName.isNullOrBlank()) {
      builder.appendQueryParameter(PARAM_NAME, connectionName)
    }
    return builder.build().toString()
  }

  fun isFolderUri(raw: String?): Boolean =
    !raw.isNullOrBlank() && raw.startsWith("$SCHEME://", ignoreCase = true)

  fun parse(raw: String?): PlaylistFolderRef? {
    if (!isFolderUri(raw)) return null
    val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
    if (!SCHEME.equals(uri.scheme, ignoreCase = true)) return null
    return when (uri.authority?.lowercase()) {
      HOST_LOCAL -> {
        val path = uri.getQueryParameter(PARAM_PATH)?.takeIf { it.isNotBlank() } ?: return null
        PlaylistFolderRef.Local(path = path)
      }
      HOST_NETWORK -> {
        val connectionId = uri.pathSegments.firstOrNull()?.toLongOrNull() ?: return null
        val path = uri.getQueryParameter(PARAM_PATH)?.takeIf { it.isNotBlank() } ?: "/"
        val connectionName = uri.getQueryParameter(PARAM_NAME)?.takeIf { it.isNotBlank() }
        PlaylistFolderRef.Network(
          connectionId = connectionId,
          path = NetworkPath.from(path).value,
          connectionName = connectionName,
        )
      }
      else -> null
    }
  }
}
