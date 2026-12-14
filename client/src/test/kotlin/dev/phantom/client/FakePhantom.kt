package dev.phantom.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A control port that records each request and answers from a script, standing in for `phantom run`.
 * A `null` answer closes the connection unanswered, as a network that drops it would.
 */
class FakePhantom(port: Int = 0, private val respond: (JsonObject) -> String?) : AutoCloseable {
    private val server = ServerSocket(port)
    val port: Int get() = server.localPort
    val requests = CopyOnWriteArrayList<JsonObject>()
    val connections = CopyOnWriteArrayList<Socket>()

    init {
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val socket = server.accept()
                    connections += socket
                    thread(isDaemon = true) { serve(socket) }
                }
            }
        }
    }

    private fun serve(socket: Socket) = runCatching {
        socket.use {
            val reader = it.getInputStream().bufferedReader()
            val writer = it.getOutputStream().bufferedWriter()
            while (true) {
                val line = reader.readLine() ?: break
                val request = Json.parseToJsonElement(line).jsonObject
                requests += request
                val answer = respond(request) ?: break
                writer.write(answer)
                writer.write("\n")
                writer.flush()
            }
        }
    }

    override fun close() = server.close()
}
