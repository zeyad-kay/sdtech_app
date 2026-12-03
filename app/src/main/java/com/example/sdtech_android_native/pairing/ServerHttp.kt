package com.example.sdtech_android_native.pairing

import android.net.Network
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/** The paired device's HTTP API port (sessions and uploads alike). */
internal const val SERVER_PORT = 8000

/** A reply from the server: its HTTP status and JSON body (empty if it had none, or none that parsed). */
internal data class HttpReply(val status: Int, val body: JSONObject)

/** A request body of exactly [length] bytes, written by [writeTo]. */
internal class RequestBody(val length: Long, val writeTo: (OutputStream) -> Unit)

/** `http://host:port` for [hostIp], bracketing an IPv6 address. */
internal fun serverBaseUrl(hostIp: String): String {
    val host = if (':' in hostIp) "[$hostIp]" else hostIp
    return "http://$host:$SERVER_PORT"
}

/**
 * One blocking HTTP request to the paired device's server, over [network]
 * specifically (the paired WiFi, which has no internet access, so it is
 * never the default network). Every reply from the server is JSON, error
 * replies included.
 *
 * Throws [IOException] if the server can't be reached or the connection
 * drops — callers treat that as "retry later", unlike a reply with an error
 * status, which the server sent deliberately.
 */
internal object ServerHttp {

    fun request(
        network: Network,
        method: String,
        url: String,
        body: RequestBody? = null,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 30_000,
    ): HttpReply {
        val conn = network.openConnection(URL(url)) as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.useCaches = false
            conn.setRequestProperty("Accept", "application/json")
            if (body != null || method == "POST" || method == "PUT") {
                // The server requires a Content-Length on every PUT, so stream
                // with a fixed length (never chunked), even for an empty POST.
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                conn.setFixedLengthStreamingMode(body?.length ?: 0L)
                try {
                    conn.outputStream.use { out -> body?.writeTo?.invoke(out) }
                } catch (e: IOException) {
                    // The server refuses an out-of-place upload (409, 413, ...)
                    // before reading its body, then closes the connection. If
                    // that cut our write short, its reply may still be readable.
                    return try {
                        readReply(conn)
                    } catch (_: IOException) {
                        throw e
                    }
                }
            }
            return readReply(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun readReply(conn: HttpURLConnection): HttpReply {
        val status = conn.responseCode
        val stream = if (status >= 400) conn.errorStream else conn.inputStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        val json = try {
            if (text.isBlank()) JSONObject() else JSONObject(text)
        } catch (_: JSONException) {
            JSONObject()
        }
        return HttpReply(status, json)
    }
}
