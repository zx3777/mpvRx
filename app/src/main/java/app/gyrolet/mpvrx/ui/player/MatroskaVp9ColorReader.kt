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
import java.io.RandomAccessFile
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
  private const val ID_SEEK_HEAD = 0x114D9B74L
  private const val ID_SEEK = 0x4DBBL
  private const val ID_SEEK_ID = 0x53ABL
  private const val ID_SEEK_POSITION = 0x53ACL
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
    if (bytes.size < 8) return null
    if (isEbmlMagic(bytes)) {
      return scanTopLevel(bytes, 0, bytes.size, depth = 0)
    }
    if (isIsoBmffMagic(bytes)) {
      return parseMp4Color(bytes, 0, bytes.size, depth = 0)
    }
    return null
  }

  private fun isEbmlMagic(bytes: ByteArray): Boolean =
    bytes.size >= 4 &&
      (bytes[0].toInt() and 0xFF) == 0x1A &&
      (bytes[1].toInt() and 0xFF) == 0x45 &&
      (bytes[2].toInt() and 0xFF) == 0xDF &&
      (bytes[3].toInt() and 0xFF) == 0xA3

  private fun isIsoBmffMagic(bytes: ByteArray): Boolean =
    bytes.size >= 8 &&
      bytes[4] == 'f'.code.toByte() &&
      bytes[5] == 't'.code.toByte() &&
      bytes[6] == 'y'.code.toByte() &&
      bytes[7] == 'p'.code.toByte()

  private fun readBe32(bytes: ByteArray, offset: Int): Long =
    ((bytes[offset].toLong() and 0xFF) shl 24) or
      ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
      ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
      (bytes[offset + 3].toLong() and 0xFF)

  private fun readBe16(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or
      (bytes[offset + 1].toInt() and 0xFF)

  private fun readFourCc(bytes: ByteArray, offset: Int): String =
    String(bytes, offset, 4, Charsets.ISO_8859_1)

  private fun parseMp4Color(
    bytes: ByteArray,
    start: Int,
    end: Int,
    depth: Int,
  ): MkvColorMetadata? {
    if (depth > MAX_DEPTH + 2) return null
    var pos = start
    while (pos <= end - 8) {
      val size32 = readBe32(bytes, pos)
      val type = readFourCc(bytes, pos + 4)
      var headerLen = 8
      val boxSize: Long =
        when (size32) {
          0L -> (end - pos).toLong()
          1L -> {
            if (pos + 16 > end) return null
            headerLen = 16
            ((readBe32(bytes, pos + 8) shl 32) or readBe32(bytes, pos + 12))
          }
          else -> size32
        }
      if (boxSize < headerLen) return null
      val dataStart = pos + headerLen
      val dataEnd = min(end.toLong(), pos.toLong() + boxSize).toInt()
      if (dataEnd < dataStart) return null

      when (type) {
        "moov", "trak", "mdia", "minf", "stbl" -> {
          parseMp4Color(bytes, dataStart, dataEnd, depth + 1)?.let { return it }
        }
        "stsd" -> {
          // FullBox: 4 bytes version/flags + 4 bytes entry_count
          if (dataStart + 8 <= dataEnd) {
            parseMp4StsdEntries(bytes, dataStart + 8, dataEnd, depth + 1)?.let { return it }
          }
        }
        "colr" -> {
          parseMp4ColrBox(bytes, dataStart, dataEnd)?.let { return it }
        }
      }
      if (dataEnd <= pos) return null
      pos = dataEnd
    }
    return null
  }

  private fun parseMp4StsdEntries(
    bytes: ByteArray,
    start: Int,
    end: Int,
    depth: Int,
  ): MkvColorMetadata? {
    var pos = start
    while (pos <= end - 8) {
      val size32 = readBe32(bytes, pos)
      val type = readFourCc(bytes, pos + 4)
      var headerLen = 8
      val boxSize =
        when (size32) {
          0L -> (end - pos).toLong()
          1L -> {
            if (pos + 16 > end) return null
            headerLen = 16
            ((readBe32(bytes, pos + 8) shl 32) or readBe32(bytes, pos + 12))
          }
          else -> size32
        }
      if (boxSize < headerLen) return null
      val dataStart = pos + headerLen
      val dataEnd = min(end.toLong(), pos.toLong() + boxSize).toInt()
      // VisualSampleEntry fixed fields = 78 bytes before child boxes (avcC, hvcC, colr, etc.)
      if (dataStart + 78 <= dataEnd && isLikelyMp4VideoSampleEntry(type)) {
        parseMp4Color(bytes, dataStart + 78, dataEnd, depth + 1)?.let { return it }
      }
      if (dataEnd <= pos) return null
      pos = dataEnd
    }
    return null
  }

  private fun isLikelyMp4VideoSampleEntry(type: String): Boolean =
    type in setOf(
      "avc1", "avc3", "hev1", "hvc1", "vp09", "vp08", "av01", "mp4v",
      "dvh1", "dvhe", "dav1", "dva1", "dvav", "encv", "apch", "apcn", "apcs", "apco", "ap4h",
    )

  private fun parseMp4ColrBox(
    bytes: ByteArray,
    start: Int,
    end: Int,
  ): MkvColorMetadata? {
    val len = end - start
    if (len < 10) return null
    val colourType = readFourCc(bytes, start)
    if (colourType != "nclx" && colourType != "nclc") return null
    val primaries = readBe16(bytes, start + 4).takeIf { it > 0 }
    val transfer = readBe16(bytes, start + 6).takeIf { it > 0 }
    val matrix = readBe16(bytes, start + 8).takeIf { it > 0 }
    val range =
      if (colourType == "nclx" && len >= 11) {
        if ((bytes[start + 10].toInt() and 0x80) != 0) 2 else 1
      } else {
        null
      }
    val metadata = MkvColorMetadata(primaries, transfer, matrix, range)
    return metadata.takeIf { it.hasAnyKnownValue() }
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
      val prefix = FileInputStream(file).use { readUpTo(it, MAX_LOCAL_HEADER_BYTES) }
      if (prefix.size < 8) return prefix
      // For non-faststart local MP4s where `moov` sits after `mdat` beyond the 1MB prefix,
      // jump over top-level boxes via RandomAccessFile so `colr` is still found in <1ms.
      if (isIsoBmffMagic(prefix) && parseMp4Color(prefix, 0, prefix.size, depth = 0) == null) {
        readLocalMp4MoovBox(file)?.let { return it }
      }
      // For local MKVs whose `Tracks` sits after `Cluster` or >1MB attachments, follow SeekHead.
      if (isEbmlMagic(prefix) && scanTopLevel(prefix, 0, prefix.size, depth = 0) == null) {
        readLocalMkvTracksViaSeekHead(file, prefix)?.let { return it }
      }
      prefix
    }.getOrNull()

  private fun readLocalMp4MoovBox(file: File): ByteArray? =
    runCatching {
      RandomAccessFile(file, "r").use { raf ->
        val fileLen = raf.length()
        val hdr = ByteArray(16)
        var pos = 0L
        var hops = 0
        while (pos + 8L <= fileLen && hops < 64) {
          hops++
          raf.seek(pos)
          val toRead = min(16L, fileLen - pos).toInt()
          if (raf.read(hdr, 0, toRead) < 8) return null
          val size32 = readBe32(hdr, 0)
          val type = readFourCc(hdr, 4)
          val boxSize: Long =
            when (size32) {
              0L -> fileLen - pos
              1L -> {
                if (toRead < 16) return null
                (readBe32(hdr, 8) shl 32) or readBe32(hdr, 12)
              }
              else -> size32
            }
          if (boxSize < 8L) return null
          if (type == "moov") {
            val readSize = min(boxSize, MAX_LOCAL_HEADER_BYTES.toLong()).toInt()
            val out = ByteArray(8 + readSize)
            // Prepend synthetic 8-byte ftyp marker so parseVp9Color routes to parseMp4Color.
            out[3] = 8
            out[4] = 'f'.code.toByte()
            out[5] = 't'.code.toByte()
            out[6] = 'y'.code.toByte()
            out[7] = 'p'.code.toByte()
            raf.seek(pos)
            var filled = 0
            while (filled < readSize) {
              val n = raf.read(out, 8 + filled, readSize - filled)
              if (n <= 0) break
              filled += n
            }
            return if (filled >= 8) out.copyOf(8 + filled) else null
          }
          pos += boxSize
        }
        null
      }
    }.getOrNull()

  private fun readLocalMkvTracksViaSeekHead(file: File, prefix: ByteArray): ByteArray? =
    runCatching {
      val (segmentDataOffset, tracksRelativeOffset) = findTracksSeekOffset(prefix) ?: return null
      val targetOffset = segmentDataOffset + tracksRelativeOffset
      if (targetOffset <= 0L || targetOffset >= file.length()) return null
      RandomAccessFile(file, "r").use { raf ->
        val readSize = min(256L * 1024L, file.length() - targetOffset).toInt()
        if (readSize < 16) return null
        val tracksBytes = ByteArray(readSize)
        raf.seek(targetOffset)
        var filled = 0
        while (filled < readSize) {
          val n = raf.read(tracksBytes, filled, readSize - filled)
          if (n <= 0) break
          filled += n
        }
        if (filled < 16) return null
        // Wrap in minimal EBML (5B) + Segment unknown-size (12B) header so scanTopLevel parses Tracks.
        val out = ByteArray(17 + filled)
        out[0] = 0x1A; out[1] = 0x45; out[2] = 0xDF.toByte(); out[3] = 0xA3.toByte(); out[4] = 0x80.toByte()
        out[5] = 0x18; out[6] = 0x53; out[7] = 0x80.toByte(); out[8] = 0x67
        out[9] = 0x01; out[10] = 0xFF.toByte(); out[11] = 0xFF.toByte(); out[12] = 0xFF.toByte()
        out[13] = 0xFF.toByte(); out[14] = 0xFF.toByte(); out[15] = 0xFF.toByte(); out[16] = 0xFF.toByte()
        System.arraycopy(tracksBytes, 0, out, 17, filled)
        out
      }
    }.getOrNull()

  private fun findTracksSeekOffset(bytes: ByteArray): Pair<Long, Long>? {
    var pos = 0
    val end = bytes.size
    var segmentDataOffset = -1L
    var segmentEnd = end
    while (pos <= end - 2) {
      val header = readElementHeader(bytes, pos, end) ?: return null
      val dataEnd = header.clampedDataEnd(end)
      if (dataEnd < header.dataOffset) return null
      if (header.id == ID_SEGMENT) {
        segmentDataOffset = header.dataOffset.toLong()
        segmentEnd = dataEnd
        break
      }
      if (dataEnd <= pos) return null
      pos = dataEnd
    }
    if (segmentDataOffset < 0L) return null
    pos = segmentDataOffset.toInt()
    while (pos <= segmentEnd - 2) {
      val header = readElementHeader(bytes, pos, segmentEnd) ?: return null
      val dataEnd = header.clampedDataEnd(segmentEnd)
      if (dataEnd < header.dataOffset) return null
      when (header.id) {
        ID_SEEK_HEAD -> {
          parseSeekHeadForTracks(bytes, header.dataOffset, dataEnd)?.let { rel ->
            return segmentDataOffset to rel
          }
        }
        ID_CLUSTER -> return null
      }
      if (header.unknownSize || dataEnd <= pos) return null
      pos = dataEnd
    }
    return null
  }

  private fun parseSeekHeadForTracks(bytes: ByteArray, start: Int, end: Int): Long? {
    var pos = start
    while (pos <= end - 2) {
      val header = readElementHeader(bytes, pos, end) ?: return null
      val dataEnd = header.clampedDataEnd(end)
      if (dataEnd < header.dataOffset) return null
      if (header.id == ID_SEEK) {
        var sPos = header.dataOffset
        var seekId: Long? = null
        var seekPosition: Long? = null
        while (sPos <= dataEnd - 2) {
          val sh = readElementHeader(bytes, sPos, dataEnd) ?: break
          val sEnd = sh.clampedDataEnd(dataEnd)
          if (sEnd < sh.dataOffset) break
          val sz = sEnd - sh.dataOffset
          when (sh.id) {
            ID_SEEK_ID -> seekId = readUnsignedInt(bytes, sh.dataOffset, sz)
            ID_SEEK_POSITION -> seekPosition = readUnsignedInt(bytes, sh.dataOffset, sz)
          }
          if (sh.unknownSize || sEnd <= sPos) break
          sPos = sEnd
        }
        if (seekId == ID_TRACKS && seekPosition != null && seekPosition >= 0L) {
          return seekPosition
        }
      }
      if (header.unknownSize || dataEnd <= pos) return null
      pos = dataEnd
    }
    return null
  }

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
      if (!magicChecked && out.size() >= 8) {
        magicChecked = true
        val header = out.toByteArray()
        if (!isEbmlMagic(header) && !isIsoBmffMagic(header)) {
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
