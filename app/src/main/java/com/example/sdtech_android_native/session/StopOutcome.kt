package com.example.sdtech_android_native.session

/** How stopping a session on the server went, for the UI to show (see [AppSessionService.stopRecordingAndStream]). */
sealed interface StopOutcome {
    val sessionId: String?

    /**
     * The server stopped the session and replied with what it holds
     * ([audioReceived] bytes of audio, [videoReceived] video chunks), next to
     * what this app last saw acknowledged ([audioUploaded], [videoUploaded]).
     */
    data class Confirmed(
        override val sessionId: String,
        val audioReceived: Long,
        val videoReceived: Int,
        val audioUploaded: Long,
        val videoUploaded: Int,
    ) : StopOutcome {
        val countsMatch: Boolean get() = audioReceived == audioUploaded && videoReceived == videoUploaded
    }

    /** The server refused to stop it: it doesn't know the session (404), or another one is active now (409). */
    data class Refused(override val sessionId: String, val status: Int, val message: String) : StopOutcome

    /** The server couldn't be reached to stop it, after every retry. */
    data class Unreachable(override val sessionId: String, val attempts: Int) : StopOutcome

    /** There was no server session to stop (uploading never started). */
    data object NoSession : StopOutcome {
        override val sessionId: String? = null
    }
}
