package com.envi.wispr.recovery

import com.envi.wispr.audio.PcmAudio
import com.envi.wispr.audio.RecordingLimits
import java.io.EOFException
import java.io.InputStream
import javax.crypto.SecretKey

/** One bounded PCM allocation. Only [byteCount] bytes are audio; the remainder is unused capacity. */
internal class RecoveryPcmPrefix(
    val pcm: ByteArray,
    val byteCount: Int,
    val firstSample: Long,
    val completedCapture: Boolean,
) : AutoCloseable {
    val sampleCount: Int get() = byteCount / PcmAudio.BYTES_PER_SAMPLE
    val partial: Boolean get() = firstSample != 0L || !completedCapture

    override fun close() { pcm.fill(0) }
}

/** Worker-only reader. A torn or unauthenticated suffix cannot erase an earlier verified prefix. */
internal object RecoveryAudioPrefix {
    fun read(
        input: InputStream,
        identity: RecoveryRecordIdentity,
        key: SecretKey,
        checkpoint: () -> Unit,
    ): RecoveryPcmPrefix = read(input, identity, key, null, checkpoint)

    fun read(
        input: InputStream,
        identity: RecoveryRecordIdentity,
        key: SecretKey,
        fileBytesHint: Long?,
        checkpoint: () -> Unit,
    ): RecoveryPcmPrefix {
        val maxAudio = RecordingLimits.MAX_AUDIO_BYTES.toInt()
        val accumulator = if (fileBytesHint != null) {
            val initialCap = if (fileBytesHint <= RecoveryFrameLimits.OVERHEAD_BYTES) 0
            else minOf(fileBytesHint - RecoveryFrameLimits.OVERHEAD_BYTES, RecordingLimits.MAX_AUDIO_BYTES).toInt()
            HintedAccumulator(initialCap, maxAudio)
        } else {
            ChunkedAccumulator(maxAudio)
        }
        var bytes = 0
        var frames = 0L
        var firstSample = 0L
        var completed = false
        try {
            while (true) {
                checkpoint()
                val frame = try {
                    RecoveryFrameCodec.readAudioFrame(input, identity, key)
                } catch (_: EOFException) {
                    break
                } catch (failure: RecoveryFrameException) {
                    when (failure.reason) {
                        RecoveryFrameFailure.MALFORMED, RecoveryFrameFailure.WRONG_RECORD,
                        RecoveryFrameFailure.AUTHENTICATION_FAILED -> break
                        RecoveryFrameFailure.CRYPTO_UNAVAILABLE -> throw failure
                    }
                } ?: break
                try {
                    val header = frame.header
                    when (header.kind) {
                        RecoveryFrameKind.CONTEXT -> break
                        RecoveryFrameKind.AUDIO -> {
                            if (header.sequence != frames) break
                            if (frames == 0L) firstSample = header.startSample
                            if (header.startSample != firstSample + bytes / PcmAudio.BYTES_PER_SAMPLE) break
                            if (frame.payloadBytes > maxAudio - bytes) break
                            accumulator.append(frame, bytes)
                            bytes += frame.payloadBytes
                            frames++
                        }
                        RecoveryFrameKind.COMPLETED_CAPTURE -> {
                            completed = frames > 0L && header.sequence == frames &&
                                header.sampleCount == bytes / PcmAudio.BYTES_PER_SAMPLE &&
                                header.startSample == firstSample + header.sampleCount && input.read() == -1
                            break
                        }
                    }
                } finally {
                    frame.clearPayload()
                }
            }
            checkpoint()
            return RecoveryPcmPrefix(accumulator.finish(bytes), bytes, firstSample, completed)
        } catch (failure: Throwable) {
            accumulator.clear()
            throw failure
        }
    }

    private interface PcmAccumulator {
        fun append(frame: RecoveryFrameCodec.AuthenticatedFrame, offset: Int)
        fun finish(byteCount: Int): ByteArray
        fun clear()
    }

    private class HintedAccumulator(initialCap: Int, private val maxAudio: Int) : PcmAccumulator {
        private var pcm = ByteArray(initialCap)

        override fun append(frame: RecoveryFrameCodec.AuthenticatedFrame, offset: Int) {
            val needed = offset + frame.payloadBytes
            if (needed > pcm.size) {
                val grown = ByteArray(minOf(maxAudio, maxOf(pcm.size * 2, needed)))
                pcm.copyInto(grown, 0, 0, offset)
                pcm.fill(0)
                pcm = grown
            }
            frame.copyPayloadInto(pcm, offset)
        }

        override fun finish(byteCount: Int): ByteArray {
            if (byteCount == 0 && pcm.isNotEmpty()) {
                pcm.fill(0)
                pcm = ByteArray(0)
            } else if (byteCount > 0 && pcm.size > RecoveryFrameLimits.PAYLOAD_BYTES && byteCount < pcm.size / 2) {
                val trimmed = pcm.copyOf(byteCount)
                pcm.fill(0)
                pcm = trimmed
            }
            return pcm
        }

        override fun clear() { pcm.fill(0) }
    }

    private class ChunkedAccumulator(private val maxAudio: Int) : PcmAccumulator {
        private val chunks = ArrayList<ByteArray?>()

        override fun append(frame: RecoveryFrameCodec.AuthenticatedFrame, offset: Int) {
            check(offset + frame.payloadBytes <= maxAudio)
            chunks.add(frame.copyPayload())
        }

        override fun finish(byteCount: Int): ByteArray {
            if (byteCount == 0 || chunks.isEmpty()) return ByteArray(0)
            if (chunks.size == 1) {
                val only = checkNotNull(chunks[0])
                chunks[0] = null
                return only
            }
            val pcm = ByteArray(byteCount)
            var offset = 0
            for (i in chunks.indices) {
                val chunk = checkNotNull(chunks[i])
                chunk.copyInto(pcm, offset)
                offset += chunk.size
                chunk.fill(0)
                chunks[i] = null
            }
            return pcm
        }

        override fun clear() {
            chunks.forEach { it?.fill(0) }
            chunks.clear()
        }
    }
}
