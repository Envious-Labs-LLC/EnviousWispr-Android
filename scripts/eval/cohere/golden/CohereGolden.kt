package com.envi.wispr.asr

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Cohere Small (#644) through the app's own sources on the desktop ONNX Runtime. One JSON line per clip, token ids included
// for a parity check. Reads 16 kHz mono 16-bit WAV files with a plain 44-byte header.
private fun readWav(file: File): FloatArray {
    val bytes = file.readBytes()
    val samples = ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return FloatArray(samples.remaining()) { samples.get(it) / 32768f }
}

private fun quoted(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

fun main(args: Array<String>) {
    CohereEngine.open(File(args[0])).use { engine ->
        File(args[2]).bufferedWriter().use { out ->
            for (line in File(args[1]).readLines().filter { it.isNotBlank() }) {
                val (kind, name, path) = line.split("\t")
                val audio = readWav(File(path))
                val started = System.nanoTime()
                val result = engine.transcribe(ArraySampleSource(audio), AsrCancellation(), AsrObserver.NONE)
                val ms = (System.nanoTime() - started) / 1_000_000
                out.write("{\"kind\":${quoted(kind)},\"name\":${quoted(name)},\"ms\":$ms,\"windows\":${result.windows}," +
                    "\"repeatStops\":${result.repeatStops},\"limitHits\":${result.limitHits},\"ids\":${result.tokens},\"text\":${quoted(result.text)}}\n")
            }
        }
    }
}
