package com.example.sdtech_android_native.pairing

import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Stopping waits for the server to finish converting what it holds, so it
// can take a while longer than an ordinary request.
private const val STOP_READ_TIMEOUT_MS = 60_000

/** A session the server started (`POST /sessions`): where to upload its audio and video, and how much one upload may hold. */
data class ServerSession(
    val sessionId: String,
    /** `http://<host>:8000`, the address the server was reached at. */
    val baseUrl: String,
    /** `PUT <audioUploadUrl>?offset=<n>` uploads the ADTS stream's bytes from byte n. */
    val audioUploadUrl: String,
    /** `PUT <videoUploadUrl>/<n>` uploads MP4 chunk n. */
    val videoUploadUrl: String,
    val maxAudioBytes: Int,
    val maxVideoBytes: Long,
)

/** What the server holds once a session is stopped: bytes of audio, and chunks of video. */
data class StopSessionResult(val audioReceived: Long, val videoReceived: Int)

/** The server replied with an error status that a retry won't change (e.g. 404, 409). */
class ServerRefusedException(val status: Int, message: String) : Exception(message)

/**
 * Starts and stops sessions over the paired device's HTTP API (see the
 * server's README, "Client API"). Every request goes out over the given
 * [Network] (the paired WiFi connection) specifically, not whatever the
 * device's current default network happens to be.
 */
object SessionClient {

    /** `POST /sessions`: starts a session (the server ends any session still active first). */
    suspend fun startSession(network: Network, hostIp: String): Result<ServerSession> =
        withContext(Dispatchers.IO) {
            runCatching {
                val baseUrl = serverBaseUrl(hostIp)
                val reply = ServerHttp.request(network, "POST", "$baseUrl/sessions")
                if (reply.status != 201) {
                    throw ServerRefusedException(reply.status, "start session: ${reply.status} ${reply.body.optString("error")}")
                }
                val json = reply.body
                ServerSession(
                    sessionId = json.getString("session_id"),
                    baseUrl = baseUrl,
                    audioUploadUrl = json.getString("audio_upload_url"),
                    videoUploadUrl = json.getString("video_upload_url"),
                    maxAudioBytes = json.getInt("max_audio_bytes"),
                    maxVideoBytes = json.getLong("max_video_bytes"),
                )
            }
        }

    /**
     * `POST /sessions/<id>/stop`, once everything recorded is uploaded. Fails
     * with [ServerRefusedException] if the server won't stop it (404: it
     * doesn't know the session; 409: it isn't the active one any more), or
     * with an IOException if it couldn't be reached (worth retrying).
     */
    suspend fun stopSession(network: Network, session: ServerSession): Result<StopSessionResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                val reply = ServerHttp.request(
                    network,
                    "POST",
                    "${session.baseUrl}/sessions/${session.sessionId}/stop",
                    readTimeoutMs = STOP_READ_TIMEOUT_MS,
                )
                when {
                    reply.status == 200 -> StopSessionResult(
                        audioReceived = reply.body.getLong("audio_received"),
                        videoReceived = reply.body.getInt("video_received"),
                    )
                    reply.status in 400..499 ->
                        throw ServerRefusedException(reply.status, "stop session: ${reply.status} ${reply.body.optString("error")}")
                    else -> throw java.io.IOException("stop session: ${reply.status} ${reply.body.optString("error")}")
                }
            }
        }
}
