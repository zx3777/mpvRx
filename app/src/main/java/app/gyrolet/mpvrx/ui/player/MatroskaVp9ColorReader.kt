/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package app.gyrolet.mpvrx.ui.player

import android.content.Context
import android.net.Uri
import app.gyrolet.mpvrx.utils.logging.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.min

/**
 * Lightweight EBML reader that extracts the Matroska/WebM `Video -> Colour` (0x55B0) metadata
 * from the first `V_VP9` video track so mpv's `vf=format` filter can override Qualcomm MediaCodec
 * colorimetry guesses (e.g., 4K SDR misclassified as BT.2020 or 1080p HDR dropped to SDR).
 */
internal object MatroskaVp9ColorReader {
  private const val TAG = "MatroskaVp9Color"

  private const val MAX_HTTP_HEADER_BYTES = 512 * 1024
  private const val MAX_LOCAL_HEADER_BYTES = 1024 * 1024
  private const val HTTP_CONNECT_TIMEOUT_MS = 1_500
  private const val HTTP_READ_TIMEOUT_MS = 2_000
  private const val MAX_DEPTH = 6

  private const val ID_EBML = 0x1A45DFA3L
  private const val ID_SEGMENT = 0x18538067L
  private const val ID_CLUSTER = 0x1F43B675L
  private const val ID_TRACKS = 0x1654AE6BL
  private const val ID_TRACK_ENTRY = 0xAEL
  private const val ID_TRACK_TYPE = 0x83L
  private const val ID_CODEC_ID = 0x86L
  private const val ID_VIDEO = 0xE0L
  private const val ID_COLOUR = 0x55B0L
  private const val ID_MATRIX_COEFFICIENTS = 0x55B1L
  private const val ID_RANGE = 0x55B9L
  private const val ID_TRANSFER_CHARACTERISTICS = 0x55BAL
  private const val ID_PRIMARIES = 0x55BBL

  private const val TRACK_TYPE_VIDEO = 1L

  internal data class MkvColorMetadata(
    val primaries: Int? = null,
    val transfer: Int? = null,
    val matrix: Int? = null,
    val range: Int? = null,
  ) {
    fun hasColorSpaceValue(): Boolean =
      mapPrimaries(primaries) != null ||
        mapTransfer(transfer) != null ||
        mapMatrix(matrix) != null

    fun hasAnyKnownValue(): Boolean = hasColorSpaceValue() || mapRange(range) != null

    /**
     * Builds an mpv `format` filter specification that only overrides color metadata without
     * setting `fmt=`, keeping hardware frames (`mediacodec` / `mediacodec-copy`) zero-copy.
     * When an MKV Colour block omits either primaries or colormatrix while specifying the other,
     * pair the matching counterpart so Qualcomm's wrong guess does not remain mixed in.
     */
    fun toVfFormatSpec(): String? {
      var mappedPrimaries = mapPrimaries(primaries)
      val mappedTransfer = mapTransfer(transfer)
      var mappedMatrix = mapMatrix(matrix)
      val mappedRange = mapRange(range)

      if (mappedMatrix == null) {
        mappedMatrix =
          when {
            mappedPrimaries == "bt.709" -> "bt.709"
            mappedPrimaries == "bt.2020" || mappedTransfer == "pq" || mappedTransfer == "hlg" -> "bt.2020-ncl"
            mappedPrimaries == "bt.601-625" || mappedPrimaries == "bt.601-525" -> "bt.601"
            else -> null
          }
      }
      if (mappedPrimaries == null) {
        mappedPrimaries =
          when {
            mappedMatrix == "bt.709" -> "bt.709"
            mappedMatrix == "bt.2020-ncl" || mappedMatrix == "bt.2020-cl" -> "bt.2020"
            else -> null
          }
      }

      val parts = ArrayList<String>(4)
      mappedPrimaries?.let { parts.add("primaries=$it") }
      mappedTransfer?.let { parts.add("gamma=$it") }
      mappedMatrix?.let { parts.add("colormatrix=$it") }
      mappedRange?.let { parts.add("colorlevels=$it") }
      if (parts.isEmpty()) return null
      return "format=" + parts.joinToString(":")
    }
  }

  fun read(
    context: Context?,
    mpvPath: String?,
    originalUri: String?,
  ): MkvColorMetadata? {
    val header = readHeaderBytes(context, mpvPath, originalUri) ?: return null
    if (header.size < 16) return null
    return parseVp9Color(header)
  }

  internal fun parseVp9Color(bytes: ByteArray): MkvColorMetadata? {
    if (bytes.size < 4) return null
    // Verify EBML magic bytes (0x1A 0x45 0xDF 0xA3).
    if ((bytes[0].toInt() and 0xFF) != 0x1A ||
      (bytes[1].toInt() and 0xFF) != 0x45 ||
      (bytes[2].toInt() and 0xFF) != 0xDF ||
      (bytes[3].toInt() and 0xFF) != 0xA3
    ) {
      return null
    }
    return scanTopLevel(bytes, 0, bytes.size, depth = 0)
  }

  private fun scanTopLevel(
    bytes: ByteArray,
    start: Int,
    end: Int,
    depth: Int,
  ): MkvColorMetadata? {
    if (depth > MAX_DEPTH) return null
    var pos = start
    while (pos <= end - 2) {
      val header = readElementHeader(bytes, pos, end) ?: return null
      val dataEnd = header.clampedDataEnd(end)
      if (dataEnd < header.dataOffset) return null

      when (header.id) {
        ID_EBML -> {
          // Skip EBML header; Segment follows.
        }
        ID_SEGMENT -> {
          return scanSegment(bytes, header.dataOffset, dataEnd, depth + 1)
        }
      }
      if (dataEnd <= pos) return null
      pos = dataEnd
    }
    return null
  }

  private fun scanSegment(
    bytes: ByteArray,
    start: Int,
    end: Int,
    depth: Int,
  ): MkvColorMetadata? {
    if (depth > MAX_DEPTH) return null
    var pos = start
    while (pos <= end - 2) {
      val header = readElementHeader(bytes, pos, end) ?: return null
      val dataEnd = header.clampedDataEnd(end)
      if (dataEnd < header.dataOffset) return null

      when (header.id) {
        ID_TRACKS -> {
          return parseTracks(bytes, header.dataOffset, dataEnd)
        }
        ID_CLUSTER -> {
          // Media data started without finding Tracks in the header window.
          return null
        }
      }
      if (header.unknownSize || dataEnd <= pos) return null
      pos = dataEnd
    }
    return null
  }

  private fun parseTracks(
    bytes: ByteArray,
    start: Int,
    end: Int,
  ): MkvColorMetadata? {
    var pos = start
    while (pos <= end - 2) {
      val header = readElementHeader(bytes, pos, end) ?: return null
      val dataEnd = header.clampedDataEnd(end)
      if (dataEnd < header.dataOffset) return null

      if (header.id == ID_TRACK_ENTRY) {
        parseTrackEntry(bytes, header.dataOffset, dataEnd)?.let { return it }
      }
      if (header.unknownSize || dataEnd <= pos) return null
      pos = dataEnd
    }
    return null
  }

  private fun parseTrackEntry(
    bytes: ByteArray,
    start: Int,
    end: Int,
  ): MkvColorMetadata? {
    var pos = start
    var trackType: Long? = null
    var codecId: String? = null
    var colour: MkvColorMetadata? = null

    while (pos <= end - 2) {
      val header = readElementHeader(bytes, pos, end) ?: break
      val dataEnd = header.clampedDataEnd(end)
      if (dataEnd < header.dataOffset) break
      val size = dataEnd - header.dataOffset

      when (header.id) {
        ID_TRACK_TYPE -> trackType = readUnsignedInt(bytes, header.dataOffset, size)
        ID_CODEC_ID -> codecId = readAsciiString(bytes, header.dataOffset, size)
        ID_VIDEO -> colour = parseVideo(bytes, header.dataOffset, dataEnd)
      }
      if (header.unknownSize || dataEnd <= pos) break
      pos = dataEnd
    }

    if (trackType == TRACK_TYPE_VIDEO &&
      !codecId.isNullOrBlank() &&
      colour?.hasAnyKnownValue() == true
    ) {
      return colour
    }
    return null
  }

  private fun parseVideo(
    bytes: ByteArray,
    start: Int,
    end: Int,
  ): MkvColorMetadata? {
    var pos = start
    while (pos <= end - 2) {
      val header = readElementHeader(bytes, pos, end) ?: return null
      val dataEnd = header.clampedDataEnd(end)
      if (dataEnd < header.dataOffset) return null

      if (header.id == ID_COLOUR) {
        return parseColour(bytes, header.dataOffset, dataEnd)
      }
      if (header.unknownSize || dataEnd <= pos) return null
      pos = dataEnd
    }
    return null
  }

  private fun parseColour(
    bytes: ByteArray,
    start: Int,
    end: Int,
  ): MkvColorMetadata? {
    var pos = start
    var primaries: Int? = null
    var transfer: Int? = null
    var matrix: Int? = null
    var range: Int? = null

    while (pos <= end - 2) {
      val header = readElementHeader(bytes, pos, end) ?: break
      val dataEnd = header.clampedDataEnd(end)
      if (dataEnd < header.dataOffset) break
      val size = dataEnd - header.dataOffset

      when (header.id) {
        ID_PRIMARIES -> primaries = readUnsignedInt(bytes, header.dataOffset, size)?.toInt()
        ID_TRANSFER_CHARACTERISTICS -> transfer = readUnsignedInt(bytes, header.dataOffset, size)?.toInt()
        ID_MATRIX_COEFFICIENTS -> matrix = readUnsignedInt(bytes, header.dataOffset, size)?.toInt()
        ID_RANGE -> range = readUnsignedInt(bytes, header.dataOffset, size)?.toInt()
      }
      if (header.unknownSize || dataEnd <= pos) break
      pos = dataEnd
    }

    val metadata = MkvColorMetadata(primaries, transfer, matrix, range)
    return metadata.takeIf { it.hasAnyKnownValue() }
  }

  private data class ElementHeader(
    val id: Long,
    val dataOffset: Int,
    val size: Long,
    val unknownSize: Boolean,
  ) {
    fun clampedDataEnd(limit: Int): Int {
      if (unknownSize || size < 0L) return limit
      val endLong = dataOffset.toLong() + size
      return if (endLong > limit.toLong()) limit else endLong.toInt()
    }
  }

  private fun readElementHeader(
    bytes: ByteArray,
    offset: Int,
    limit: Int,
  ): ElementHeader? {
    if (offset >= limit) return null
    val firstIdByte = bytes[offset].toInt() and 0xFF
    if (firstIdByte == 0) return null
    val idLen = vintLength(firstIdByte)
    if (idLen !in 1..4 || offset + idLen > limit) return null

    var id = 0L
    for (i in 0 until idLen) {
      id = (id shl 8) or (bytes[offset + i].toInt() and 0xFF).toLong()
    }

    val sizeOffset = offset + idLen
    if (sizeOffset >= limit) return null
    val firstSizeByte = bytes[sizeOffset].toInt() and 0xFF
    if (firstSizeByte == 0) return null
    val sizeLen = vintLength(firstSizeByte)
    if (sizeLen !in 1..8 || sizeOffset + sizeLen > limit) return null

    val mask = (1 shl (8 - sizeLen)) - 1
    var size = (firstSizeByte and mask).toLong()
    for (i in 1 until sizeLen) {
      size = (size shl 8) or (bytes[sizeOffset + i].toInt() and 0xFF).toLong()
    }

    val allOnes = (1L shl (7 * sizeLen)) - 1L
    val unknownSize = size == allOnes
    return ElementHeader(
      id = id,
      dataOffset = sizeOffset + sizeLen,
      size = size,
      unknownSize = unknownSize,
    )
  }

  private fun vintLength(firstByte: Int): Int {
    var mask = 0x80
    for (len in 1..8) {
      if ((firstByte and mask) != 0) return len
      mask = mask ushr 1
    }
    return 0
  }

  private fun readUnsignedInt(
    bytes: ByteArray,
    offset: Int,
    length: Int,
  ): Long? {
    if (length !in 1..8 || offset + length > bytes.size) return null
    var value = 0L
    for (i in 0 until length) {
      value = (value shl 8) or (bytes[offset + i].toInt() and 0xFF).toLong()
    }
    return value
  }

  private fun readAsciiString(
    bytes: ByteArray,
    offset: Int,
    length: Int,
  ): String? {
    if (length <= 0 || offset + length > bytes.size) return null
    var effectiveLength = length
    while (effectiveLength > 0 && bytes[offset + effectiveLength - 1].toInt() == 0) {
      effectiveLength--
    }
    if (effectiveLength <= 0) return null
    return String(bytes, offset, effectiveLength, Charsets.US_ASCII)
  }

  private fun readHeaderBytes(
    context: Context?,
    mpvPath: String?,
    originalUri: String?,
  ): ByteArray? {
    val candidates = listOfNotNull(mpvPath, originalUri).distinct()
    for (candidate in candidates) {
      val trimmed = candidate.trim()
      if (trimmed.isEmpty()) continue

      if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
      ) {
        readHttpPrefix(trimmed)?.let { return it }
        continue
      }

      if (trimmed.startsWith("content://", ignoreCase = true)) {
        if (context != null) {
          readContentPrefix(context, trimmed)?.let { return it }
        }
        continue
      }

      val localPath =
        if (trimmed.startsWith("file://", ignoreCase = true)) {
          runCatching { Uri.parse(trimmed).path }.getOrNull()
        } else if (!trimmed.contains("://")) {
          trimmed
        } else {
          null
        }
      if (!localPath.isNullOrBlank()) {
        readLocalPrefix(localPath)?.let { return it }
      }
    }
    return null
  }

  private fun readLocalPrefix(path: String): ByteArray? =
    runCatching {
      val file = File(path)
      if (!file.isFile || !file.canRead()) return null
      FileInputStream(file).use { readUpTo(it, MAX_LOCAL_HEADER_BYTES) }
    }.getOrNull()

  private fun readContentPrefix(
    context: Context,
    uriString: String,
  ): ByteArray? =
    runCatching {
      context.contentResolver.openInputStream(Uri.parse(uriString))?.use {
        readUpTo(it, MAX_LOCAL_HEADER_BYTES)
      }
    }.getOrNull()

  private fun readHttpPrefix(urlString: String): ByteArray? {
    var conn: HttpURLConnection? = null
    return try {
      conn = (URL(urlString).openConnection() as? HttpURLConnection) ?: return null
      conn.requestMethod = "GET"
      conn.connectTimeout = HTTP_CONNECT_TIMEOUT_MS
      conn.readTimeout = HTTP_READ_TIMEOUT_MS
      conn.instanceFollowRedirects = true
      conn.setRequestProperty("Range", "bytes=0-${MAX_HTTP_HEADER_BYTES - 1}")
      conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) mpvRx")
      val code = conn.responseCode
      if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
        return null
      }
      conn.inputStream.use { readUpTo(it, MAX_HTTP_HEADER_BYTES) }
    } catch (error: Exception) {
      Log.d(TAG, "Skipped HTTP EBML header read (${error::class.java.simpleName})")
      null
    } finally {
      conn?.disconnect()
    }
  }

  private fun readUpTo(
    input: InputStream,
    maxBytes: Int,
  ): ByteArray {
    val out = ByteArrayOutputStream(min(maxBytes, 64 * 1024))
    val buf = ByteArray(16 * 1024)
    var remaining = maxBytes
    var magicChecked = false
    while (remaining > 0) {
      val read = input.read(buf, 0, min(buf.size, remaining))
      if (read <= 0) break
      out.write(buf, 0, read)
      remaining -= read
      if (!magicChecked && out.size() >= 4) {
        magicChecked = true
        val header = out.toByteArray()
        if ((header[0].toInt() and 0xFF) != 0x1A ||
          (header[1].toInt() and 0xFF) != 0x45 ||
          (header[2].toInt() and 0xFF) != 0xDF ||
          (header[3].toInt() and 0xFF) != 0xA3
        ) {
          return ByteArray(0)
        }
      }
    }
    return out.toByteArray()
  }

  internal fun mapPrimaries(code: Int?): String? =
    when (code) {
      1 -> "bt.709"
      4 -> "bt.470m"
      5 -> "bt.601-625"
      6, 7 -> "bt.601-525"
      9 -> "bt.2020"
      11 -> "dci-p3"
      12 -> "display-p3"
      else -> null
    }

  internal fun mapTransfer(code: Int?): String? =
    when (code) {
      1, 6, 14, 15 -> "bt.1886"
      8 -> "linear"
      13 -> "srgb"
      16 -> "pq"
      18 -> "hlg"
      else -> null
    }

  internal fun mapMatrix(code: Int?): String? =
    when (code) {
      0 -> "rgb"
      1 -> "bt.709"
      5, 6 -> "bt.601"
      7 -> "smpte-240m"
      9 -> "bt.2020-ncl"
      10 -> "bt.2020-cl"
      else -> null
    }

  internal fun mapRange(code: Int?): String? =
    when (code) {
      1 -> "limited"
      2 -> "full"
      else -> null
    }
}
