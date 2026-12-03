package com.example.sdtech_android_native.data

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.coroutines.coroutineContext

private const val TAG = "Mp4Chunker"
private const val IDLE_POLL_MS = 100L
private const val KEYFRAME_JITTER_US = 200_000L

/**
 * Cuts [VideoRecordingEngine]'s raw scratch file (already-encoded H.264, one
 * [VIDEO_RECORD_HEADER_SIZE]-prefixed record per frame) into a numbered
 * series of self-contained MP4 files ("chunks"), each starting on a keyframe:
 * the video format the server's upload API takes. No re-encoding; each frame
 * is muxed as it was encoded.
 *
 * A chunk is written as `<n>.partial` and renamed to [chunkFile]`(n)` once
 * its muxer has finished, so a chunk file that exists is complete;
 * [finishedChunks] counts them. A new chunk starts at the first keyframe at
 * least [chunkDurationUs] after the current one's start, so the chunk length
 * depends on the encoder's keyframe interval as well.
 *
 * Like [AdtsAacEncoder], it runs independently of the network.
 */
class Mp4Chunker(private val chunksDir: File, private val chunkDurationUs: Long) {

    /** How many chunks are finished: chunks 0 until this exist and are complete. */
    @Volatile
    var finishedChunks = 0
        private set

    fun chunkFile(number: Int): File = File(chunksDir, String.format(Locale.US, "%06d.mp4", number))

    private fun partialFile(number: Int): File = File(chunksDir, String.format(Locale.US, "%06d.partial", number))

    private var muxer: MediaMuxer? = null
    private var track = -1
    private var samplesInChunk = 0
    private var chunkStartUs = 0L

    /**
     * Chunks the file [getVideoFile] returns (polled, since video capture may
     * start after this does), muxed with [getVideoFormat] (the encoder's output
     * format, carrying SPS/PPS), until [inputComplete] reports that nothing
     * more will be written to it and all of it has been chunked. Returns at
     * once, with no chunks, if video never started.
     */
    suspend fun run(getVideoFile: () -> File?, getVideoFormat: () -> MediaFormat?, inputComplete: () -> Boolean) {
        chunksDir.mkdirs()
        var videoFile: File?
        var format: MediaFormat?
        while (true) {
            val complete = inputComplete()
            videoFile = getVideoFile()
            format = getVideoFormat()
            if (videoFile != null && videoFile.exists() && format != null) break
            if (complete) {
                Log.i(TAG, "No video was recorded: no chunks")
                return
            }
            delay(IDLE_POLL_MS)
        }

        try {
            RandomAccessFile(videoFile, "r").use { raw -> chunk(raw, format!!, inputComplete) }
        } catch (e: CancellationException) {
            abandonChunk()
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error chunking video; keeping the $finishedChunks chunks finished", e)
            abandonChunk()
        }
    }

    private suspend fun chunk(raw: RandomAccessFile, format: MediaFormat, inputComplete: () -> Boolean) {
        var offset = 0L
        while (true) {
            coroutineContext.ensureActive()
            // The flag before the length: once true, the length read after it is final.
            val complete = inputComplete()
            val available = raw.length() - offset
            if (available < VIDEO_RECORD_HEADER_SIZE) {
                if (complete) break
                delay(IDLE_POLL_MS)
                continue
            }
            raw.seek(offset)
            val presentationTimeUs = raw.readLong()
            val isKeyFrame = raw.readBoolean()
            val size = raw.readInt()
            val recordSize = VIDEO_RECORD_HEADER_SIZE + size
            if (available < recordSize) {
                // The header is in but its frame isn't yet; a frame cut off
                // for good (recording stopped mid-write) is dropped.
                if (complete) break
                delay(IDLE_POLL_MS)
                continue
            }
            val frame = ByteArray(size)
            raw.readFully(frame)
            offset += recordSize
            writeFrame(format, frame, presentationTimeUs, isKeyFrame)
        }
        finishChunk()
    }

    private fun writeFrame(format: MediaFormat, frame: ByteArray, presentationTimeUs: Long, isKeyFrame: Boolean) {
        // Keyframes land a few ms either side of their nominal interval, so
        // one due at exactly chunkDurationUs must still count, not wait a
        // whole keyframe interval more.
        if (muxer != null && isKeyFrame && presentationTimeUs - chunkStartUs >= chunkDurationUs - KEYFRAME_JITTER_US) {
            finishChunk()
        }
        if (muxer == null) {
            // Every chunk must start on a keyframe to be decodable on its own.
            if (!isKeyFrame) return
            startChunk(format, presentationTimeUs)
        }
        val info = MediaCodec.BufferInfo().apply {
            offset = 0
            size = frame.size
            this.presentationTimeUs = presentationTimeUs
            flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        }
        muxer!!.writeSampleData(track, ByteBuffer.wrap(frame), info)
        samplesInChunk++
    }

    private fun startChunk(format: MediaFormat, startUs: Long) {
        val m = MediaMuxer(partialFile(finishedChunks).absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        track = m.addTrack(format)
        m.start()
        muxer = m
        samplesInChunk = 0
        chunkStartUs = startUs
    }

    /** Finishes the chunk being written, if it has anything in it, and makes it [chunkFile]. */
    private fun finishChunk() {
        val m = muxer ?: return
        muxer = null
        val number = finishedChunks
        val partial = partialFile(number)
        if (samplesInChunk == 0) {
            m.release()
            partial.delete()
            return
        }
        m.stop()
        m.release()
        if (!partial.renameTo(chunkFile(number))) {
            throw IllegalStateException("Could not rename ${partial.name} to ${chunkFile(number).name}")
        }
        finishedChunks = number + 1
    }

    private fun abandonChunk() {
        val m = muxer ?: return
        muxer = null
        try {
            m.release()
        } catch (_: Exception) {
        }
        partialFile(finishedChunks).delete()
    }
}
