package ai.coswic.aipay

import java.io.IOException

/**
 * Splits a `text/event-stream` body into the data of its events (WHATWG HTML §9.2): `data:` lines joined
 * with "\n", dispatched at a blank line; comments and other fields ignored; LF, CR and CRLF all end a line,
 * also when a CRLF pair is split across reads; text is decoded per line, so multi-byte characters may be
 * split across reads too.
 */
internal class SseDataFrameParser {
  class EventTooLarge : IOException("SSE event exceeded $MAX_EVENT_BYTES bytes")

  private var line = ByteArray(256)
  private var lineLength = 0
  private val dataLines = ArrayList<String>()
  private var eventBytes = 0
  private var afterCR = false

  /** Feeds the next part of the body; returns the events it completed. */
  fun feed(chunk: ByteArray): List<String> {
    val frames = ArrayList<String>()
    for (byte in chunk) {
      if (afterCR) {
        afterCR = false
        if (byte == LF) continue // the LF of a CRLF pair
      }
      if (byte == LF || byte == CR) {
        afterCR = byte == CR
        endLine()?.let(frames::add)
      } else {
        append(byte)
        if (eventBytes + lineLength > MAX_EVENT_BYTES) throw EventTooLarge()
      }
    }
    return frames
  }

  private fun append(byte: Byte) {
    if (lineLength == line.size) line = line.copyOf(line.size * 2)
    line[lineLength++] = byte
  }

  private fun endLine(): String? {
    try {
      if (lineLength == 0) {
        // A blank line dispatches the event (nothing when it had no data lines).
        if (dataLines.isEmpty()) return null
        val frame = dataLines.joinToString("\n")
        dataLines.clear()
        eventBytes = 0
        return frame
      }
      if (line[0] == COLON) return null // a comment
      var colon = -1
      for (index in 0 until lineLength) {
        if (line[index] == COLON) {
          colon = index
          break
        }
      }
      val nameEnd = if (colon >= 0) colon else lineLength
      val isData = nameEnd == 4 && line[0] == 'd'.code.toByte() && line[1] == 'a'.code.toByte() &&
        line[2] == 't'.code.toByte() && line[3] == 'a'.code.toByte()
      if (!isData) return null
      var start = if (colon >= 0) colon + 1 else lineLength
      if (start < lineLength && line[start] == SPACE) start++ // one optional space after the colon
      dataLines.add(String(line, start, lineLength - start, Charsets.UTF_8))
      eventBytes += lineLength + 1
      return null
    } finally {
      lineLength = 0
    }
  }

  companion object {
    /** One event's data may not exceed 8 MiB (audio chunks are large, but not that large). */
    const val MAX_EVENT_BYTES = 8 * 1024 * 1024
    private const val LF: Byte = 0x0A
    private const val CR: Byte = 0x0D
    private const val COLON: Byte = 0x3A
    private const val SPACE: Byte = 0x20
  }
}
