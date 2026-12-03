package com.example.sdtech_android_native.data

import android.media.MediaFormat
import android.net.Network
import android.util.Log
import com.example.sdtech_android_native.pairing.HttpReply
import com.example.sdtech_android_native.pairing.RequestBody
import com.example.sdtech_android_native.pairing.ServerHttp
import com.example.sdtech_android_native.pairing.ServerSession
import com.example.sdtech_android_native.pairing.WifiConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.coroutines.coroutineContext

private const val TAG = "UploadEngine"

// How often what was recorded since the last upload goes up, live. The
// server's transcript lags the recording by about this much.
private const val UPLOAD_INTERVAL_MS = 2_000L
private const val MAX_BACKOFF_MS = 8_000L

private const val AUDIO_SAMPLE_RATE = 16000
private const val AUDIO_CHANNEL_COUNT = 1
private const val AUDIO_BIT_RATE = 48_000 // plenty for speech; AAC-LC at 16 kHz mono tops out at 96 kbps

// The server's video service lags the recording by about one chunk.
private const val VIDEO_CHUNK_DURATION_US = 4_000_000L

private const val VIDEO_UPLOAD_READ_TIMEOUT_MS = 60_000

/**
 * Uploads a session's audio and video to the server over its HTTP API (see
 * the server's README, "Client API") — not streamed: recorded to files and
 * uploaded as it goes, so nothing recorded during a network outage is lost,
 * however long it lasts.
 *
 * Audio: [AdtsAacEncoder] turns [AudioRecordingEngine]'s raw PCM scratch file
 * into one growing AAC (ADTS) file, uploaded in byte ranges:
 * `PUT <audio_upload_url>?offset=<n>`.
 * Video: [Mp4Chunker] cuts [VideoRecordingEngine]'s raw H.264 scratch file
 * into MP4 chunks, each starting on a keyframe, uploaded one per request:
 * `PUT <video_upload_url>/<n>`.
 *
 * Both are written whether or not anything is being uploaded. Every upload
 * reply carries `received`, what the server holds (bytes of audio, chunks of
 * video); that is the only upload pointer kept, so a lost reply costs only a
 * retry. On a network error the uploader backs off (1 s, 2 s, 4 s, ... up to
 * [MAX_BACKOFF_MS]) and asks the server what it holds before going on.
 * Uploading waits for [wifiState] to report [WifiConnectionState.Connected],
 * piggybacking on [com.example.sdtech_android_native.pairing.WifiConnector]'s
 * own retry loop. When catching up, the audio's backlog goes before the
 * video's, since the transcript and the extraction need only the audio.
 */
class UploadEngine(
    private val scope: CoroutineScope,
    private val wifiState: StateFlow<WifiConnectionState>,
    private val workRoot: File,
) {
    @Volatile private var running = false
    private var jobs: List<Job> = emptyList()
    private var workDir: File? = null

    // Set once recording has stopped (see finishAndAwaitDrain): nothing more
    // will be written to the scratch files.
    @Volatile private var recordingStopped = false
    @Volatile private var audioEncoded = false
    @Volatile private var videoChunked = false
    @Volatile private var uploadsDone = false
    private var onFullyUploaded: (() -> Unit)? = null

    /** The server's count of the audio bytes it holds, as of its last reply. */
    @Volatile var audioReceived = 0L
        private set

    /** The server's count of the video chunks it holds, as of its last reply. */
    @Volatile var videoReceived = 0
        private set

    /**
     * Starts encoding, chunking and uploading the session recorded to
     * [pcmFile] (audio) and to whatever [getVideoFile] returns (video; may
     * not exist yet, since video capture can start later, or ever) for
     * [session]. [getVideoFormat] gives the video encoder's output format.
     */
    fun start(session: ServerSession, pcmFile: File, getVideoFile: () -> File?, getVideoFormat: () -> MediaFormat?) {
        if (running) return
        running = true
        recordingStopped = false
        audioEncoded = false
        videoChunked = false
        uploadsDone = false
        audioReceived = 0L
        videoReceived = 0

        val dir = File(workRoot, "upload_${session.sessionId}").apply {
            deleteRecursively()
            mkdirs()
        }
        workDir = dir
        val aacFile = File(dir, "audio.aac")
        val chunker = Mp4Chunker(File(dir, "video"), VIDEO_CHUNK_DURATION_US)
        val encoder = AdtsAacEncoder(AUDIO_SAMPLE_RATE, AUDIO_CHANNEL_COUNT, AUDIO_BIT_RATE)

        jobs = listOf(
            scope.launch(Dispatchers.IO) {
                try {
                    encoder.run(pcmFile, aacFile) { recordingStopped }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Error encoding audio", e)
                } finally {
                    audioEncoded = true
                }
            },
            scope.launch(Dispatchers.IO) {
                try {
                    chunker.run(getVideoFile, getVideoFormat) { recordingStopped }
                } finally {
                    videoChunked = true
                }
            },
            scope.launch(Dispatchers.IO) {
                try {
                    Uploader(session, aacFile, chunker).run()
                } finally {
                    uploadsDone = true
                    maybeCompleteDrain()
                }
            },
        )
    }

    /**
     * Signals that recording has stopped: no more audio or video will be
     * written. The rest is encoded, chunked and uploaded, then [onComplete] is
     * invoked (on a background thread) — or at once, if that has happened
     * already. Does not stop the engine; call [stop] from [onComplete].
     */
    fun finishAndAwaitDrain(onComplete: () -> Unit) {
        synchronized(this) { onFullyUploaded = onComplete }
        recordingStopped = true
        maybeCompleteDrain()
    }

    private fun maybeCompleteDrain() {
        val callback = synchronized(this) {
            if (!uploadsDone) return
            onFullyUploaded.also { onFullyUploaded = null }
        } ?: return
        callback()
    }

    /** Stops everything and deletes the upload files. Does not affect local recording, which is owned elsewhere. */
    fun stop() {
        // First, so a cancelled upload job's cleanup doesn't report the session as fully uploaded.
        synchronized(this) { onFullyUploaded = null }
        running = false
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        workDir?.deleteRecursively()
        workDir = null
    }

    /** What a stream's upload pass ended with. */
    private enum class Pass { IDLE, UPLOADED, REFUSED }

    /** The upload loop for one session: one request at a time, audio first. */
    private inner class Uploader(
        private val session: ServerSession,
        private val aacFile: File,
        private val chunker: Mp4Chunker,
    ) {
        private var audioRefused = false
        private var videoRefused = false

        suspend fun run() {
            var failures = 0
            var needStatus = false
            while (true) {
                coroutineContext.ensureActive()
                // Read before uploading: once true, a pass that finds nothing
                // left means everything is uploaded.
                val inputComplete = audioEncoded && videoChunked
                val network = (wifiState.first { it is WifiConnectionState.Connected } as WifiConnectionState.Connected).network
                try {
                    if (needStatus) {
                        fetchStatus(network)
                        needStatus = false
                    }
                    val audio = syncAudio(network)
                    val video = syncVideo(network)
                    failures = 0
                    if (inputComplete && audio != Pass.UPLOADED && video != Pass.UPLOADED) {
                        Log.i(TAG, "All uploaded: $audioReceived bytes of audio, $videoReceived video chunks")
                        return
                    }
                    if (audio != Pass.UPLOADED && video != Pass.UPLOADED) delay(UPLOAD_INTERVAL_MS)
                } catch (e: IOException) {
                    failures++
                    val backoff = minOf(1_000L shl minOf(failures - 1, 3), MAX_BACKOFF_MS)
                    Log.w(TAG, "Upload failed (${e.message}), retrying in ${backoff}ms")
                    delay(backoff)
                    // The server may have stored what we sent, and only the reply was lost.
                    needStatus = true
                }
            }
        }

        /** `GET` each stream's count: where to upload from. */
        private fun fetchStatus(network: Network) {
            if (!audioRefused) {
                val reply = ServerHttp.request(network, "GET", session.audioUploadUrl)
                handleReply("audio status", reply, onReceived = { audioReceived = it.toLong() }, onRefused = { audioRefused = true })
            }
            if (!videoRefused) {
                val reply = ServerHttp.request(network, "GET", session.videoUploadUrl)
                handleReply("video status", reply, onReceived = { videoReceived = it.toInt() }, onRefused = { videoRefused = true })
            }
        }

        /** Uploads everything in the AAC file past the server's count, at most max_audio_bytes per request. */
        private suspend fun syncAudio(network: Network): Pass {
            if (audioRefused) return Pass.REFUSED
            var uploaded = false
            val end = if (aacFile.exists()) aacFile.length() else 0L
            while (audioReceived < end) {
                coroutineContext.ensureActive()
                val offset = audioReceived
                val size = minOf(end - offset, session.maxAudioBytes.toLong()).toInt()
                val bytes = ByteArray(size)
                RandomAccessFile(aacFile, "r").use { file ->
                    file.seek(offset)
                    file.readFully(bytes)
                }
                val reply = ServerHttp.request(
                    network,
                    "PUT",
                    "${session.audioUploadUrl}?offset=$offset",
                    RequestBody(size.toLong()) { it.write(bytes) },
                )
                val ok = handleReply("audio upload at $offset", reply,
                    onReceived = { audioReceived = it.toLong() },
                    onRefused = { audioRefused = true })
                if (!ok) return if (audioRefused) Pass.REFUSED else Pass.IDLE
                uploaded = true
            }
            return if (uploaded) Pass.UPLOADED else Pass.IDLE
        }

        /**
         * Uploads every finished chunk past the server's count, one per
         * request, catching the audio up between chunks so a video backlog
         * never holds up the transcript.
         */
        private suspend fun syncVideo(network: Network): Pass {
            if (videoRefused) return Pass.REFUSED
            var uploaded = false
            while (videoReceived < chunker.finishedChunks) {
                coroutineContext.ensureActive()
                val number = videoReceived
                val chunk = chunker.chunkFile(number)
                if (chunk.length() > session.maxVideoBytes) {
                    // The server would refuse it (413), and every chunk after it must wait for it.
                    Log.e(TAG, "Video chunk $number is ${chunk.length()} bytes, over the server's ${session.maxVideoBytes}: no more video uploads")
                    videoRefused = true
                    return Pass.REFUSED
                }
                val reply = ServerHttp.request(
                    network,
                    "PUT",
                    "${session.videoUploadUrl}/$number",
                    RequestBody(chunk.length()) { out -> chunk.inputStream().use { it.copyTo(out) } },
                    readTimeoutMs = VIDEO_UPLOAD_READ_TIMEOUT_MS,
                )
                val ok = handleReply("video chunk $number", reply,
                    onReceived = { videoReceived = it.toInt() },
                    onRefused = { videoRefused = true })
                if (!ok) return if (videoRefused) Pass.REFUSED else Pass.IDLE
                uploaded = true
                // The chunk is the server's now; drop our copy.
                if (videoReceived > number) chunk.delete()
                syncAudio(network)
            }
            return if (uploaded) Pass.UPLOADED else Pass.IDLE
        }

        /**
         * Takes the server's count from a reply that has one (200, and 409:
         * the server holds a different count than we thought). 404/410 mean
         * the server takes no more of this stream: [onRefused]. Anything else
         * is treated like a network error, to back off and retry.
         * Returns true if the count was taken.
         */
        private fun handleReply(what: String, reply: HttpReply, onReceived: (Long) -> Unit, onRefused: () -> Unit): Boolean {
            when (reply.status) {
                200, 409 -> {
                    val received = try {
                        reply.body.getLong("received")
                    } catch (e: JSONException) {
                        throw IOException("$what: ${reply.status} without a count", e)
                    }
                    onReceived(received)
                    return true
                }
                404, 410 -> {
                    Log.e(TAG, "$what: the server takes no more (${reply.status} ${reply.body.optString("error")})")
                    onRefused()
                    return false
                }
                else -> throw IOException("$what: ${reply.status} ${reply.body.optString("error")}")
            }
        }
    }
}
