package com.example.sdtech_android_native.data

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlin.coroutines.coroutineContext

private const val TAG = "AdtsAacEncoder"
private const val IDLE_POLL_MS = 100L
private const val PCM_CHUNK_BYTES = 4096 // ~128ms at 16kHz mono 16-bit
private const val ADTS_HEADER_SIZE = 7

// The ADTS sampling_frequency_index for each rate it can carry.
private val ADTS_SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

/**
 * Encodes a raw 16-bit PCM file that is still growing ([AudioRecordingEngine]'s
 * scratch file) into one continuous AAC-LC stream in ADTS format, written to a
 * file that grows as it goes: the audio format the server's upload API takes.
 * Each ADTS frame carries its own 7-byte header, so the file can be uploaded
 * in pieces cut anywhere, and the server appends them and decodes the whole.
 *
 * It runs independently of the network: the file is written whether or not
 * anything is being uploaded, so an outage only delays the upload.
 */
class AdtsAacEncoder(
    private val sampleRate: Int,
    private val channelCount: Int,
    private val bitRate: Int,
) {
    private val frequencyIndex = ADTS_SAMPLE_RATES.indexOf(sampleRate).also {
        require(it >= 0) { "ADTS can't carry a sample rate of $sampleRate Hz" }
    }

    /**
     * Encodes [pcmFile] into [aacFile] as it grows, until [inputComplete]
     * reports that nothing more will be written to [pcmFile] and all of it
     * has been encoded. [inputComplete] must only turn true once the PCM
     * writer has flushed its last byte.
     */
    suspend fun run(pcmFile: File, aacFile: File, inputComplete: () -> Boolean) {
        while (!pcmFile.exists()) {
            if (inputComplete()) return
            delay(IDLE_POLL_MS)
        }
        val codec = createCodec() ?: return
        try {
            FileOutputStream(aacFile).use { out ->
                RandomAccessFile(pcmFile, "r").use { pcm ->
                    encode(codec, pcm, out, inputComplete)
                }
            }
        } finally {
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            codec.release()
        }
    }

    private suspend fun encode(codec: MediaCodec, pcm: RandomAccessFile, out: FileOutputStream, inputComplete: () -> Boolean) {
        val info = MediaCodec.BufferInfo()
        val bytesPerSample = 2 * channelCount
        var offset = 0L
        var samplesQueued = 0L
        var eosQueued = false

        while (true) {
            coroutineContext.ensureActive()
            var didWork = false

            if (!eosQueued) {
                // Read the flag before the length: once it is true, the length
                // read after it is final, so no trailing bytes are missed.
                val complete = inputComplete()
                val available = pcm.length() - offset
                // Whole samples only; a partial one is still being written.
                val wanted = (minOf(available, PCM_CHUNK_BYTES.toLong()).toInt() / bytesPerSample) * bytesPerSample
                if (wanted > 0 && (available >= PCM_CHUNK_BYTES || complete)) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)!!
                        buffer.clear()
                        val size = minOf(wanted, (buffer.capacity() / bytesPerSample) * bytesPerSample)
                        val bytes = ByteArray(size)
                        pcm.seek(offset)
                        pcm.readFully(bytes)
                        buffer.put(bytes)
                        val ptsUs = samplesQueued * 1_000_000L / sampleRate
                        codec.queueInputBuffer(index, 0, size, ptsUs, 0)
                        offset += size
                        samplesQueued += size / bytesPerSample
                        didWork = true
                    }
                } else if (complete) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val ptsUs = samplesQueued * 1_000_000L / sampleRate
                        codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                        didWork = true
                    }
                }
            }

            while (true) {
                val index = codec.dequeueOutputBuffer(info, 0)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
                if (index < 0) continue // format/buffers changed: nothing to write
                didWork = true
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (!isConfig && info.size > 0) {
                    val buffer = codec.getOutputBuffer(index)!!
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    // One write per frame, header included, so a reader of the
                    // growing file never sees a header without its frame for long.
                    val frame = ByteArray(ADTS_HEADER_SIZE + info.size)
                    writeAdtsHeader(frame, frame.size)
                    buffer.get(frame, ADTS_HEADER_SIZE, info.size)
                    out.write(frame)
                }
                val endOfStream = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(index, false)
                if (endOfStream) return
            }

            if (!didWork) delay(IDLE_POLL_MS)
        }
    }

    /** The 7-byte ADTS header (MPEG-4, no CRC) for one AAC-LC frame of [frameLength] bytes, header included. */
    private fun writeAdtsHeader(frame: ByteArray, frameLength: Int) {
        val profile = MediaCodecInfo.CodecProfileLevel.AACObjectLC - 1 // ADTS stores the object type minus 1
        frame[0] = 0xFF.toByte()
        frame[1] = 0xF1.toByte()
        frame[2] = ((profile shl 6) or (frequencyIndex shl 2) or (channelCount shr 2)).toByte()
        frame[3] = (((channelCount and 3) shl 6) or (frameLength shr 11)).toByte()
        frame[4] = ((frameLength shr 3) and 0xFF).toByte()
        frame[5] = (((frameLength and 7) shl 5) or 0x1F).toByte()
        frame[6] = 0xFC.toByte()
    }

    private fun createCodec(): MediaCodec? = try {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_CHUNK_BYTES * 2)
        }
        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    } catch (e: Exception) {
        Log.e(TAG, "Error creating AAC encoder", e)
        null
    }
}
