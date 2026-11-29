package com.wasd.detection.voice

import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal data class NavigationStompConfig(
    val address: String,
    val virtualHost: String,
    val username: String,
    val password: String,
) {
    private val uri = try { URI(address) } catch (_: URISyntaxException) { null }
    init {
        require(uri != null && uri.scheme in setOf("stomp", "stomps") && !uri.host.isNullOrBlank() &&
            uri.port in -1..65535 && uri.port != 0 && uri.userInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null && uri.path in setOf("", "/")) {
            "RabbitMQ 주소를 stomp://호스트:포트 또는 stomps://호스트:포트 형식으로 입력해 주세요."
        }
        require(listOf(virtualHost, username, password).all { value ->
            value.isNotBlank() && value.length <= 512 && value.none { it == '\r' || it == '\n' || it == '\u0000' }
        }) { "RabbitMQ 가상 호스트, 사용자 이름, 비밀번호를 확인해 주세요." }
    }
    val host: String = checkNotNull(uri).host.removeSurrounding("[", "]")
    val tls = uri?.scheme == "stomps"
    val port = checkNotNull(uri).port.takeIf { it > 0 } ?: if (tls) 61614 else 61613

    override fun toString() = "NavigationStompConfig(address=$address, virtualHost=$virtualHost)"
}

/** The navigation I/O worker owns frame I/O. Closing the socket cancels a pending read or handshake. */
internal class NavigationStompClient(private val config: NavigationStompConfig) : AutoCloseable {
    private val socketLock = Any()
    private var closed = false
    private var socket: Socket? = null
    private var connection: Connection? = null

    fun updateLocation(fix: NavigationFix): Guidance {
        try {
            val link = connection ?: connect().also { connection = it }
            val timestamp = Instant.ofEpochMilli(fix.measuredAtMs).atOffset(ZoneOffset.ofHours(9))
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            val body = NavigationApi.locationBody(fix).put("timestamp", timestamp)
            val requestId = body.getString("request_id")
            val bytes = body.toString().toByteArray(Charsets.UTF_8)
            link.send("SEND", mapOf("destination" to "/queue/location", "content-type" to "application/json",
                "content-length" to bytes.size.toString()), bytes)
            return link.await { frame ->
                if (frame.command != "MESSAGE" || frame.headers["subscription"] != SUBSCRIPTION) {
                    return@await null
                }
                val payload = try { JSONObject(frame.body.toString(Charsets.UTF_8)) } catch (_: JSONException) {
                    return@await null
                }
                // This RabbitMQ topic can broadcast responses from other phones.
                if (payload.optString("request_id") == requestId) NavigationApi.guidance(payload) else null
            }
        } catch (failure: SocketTimeoutException) {
            resetConnection()
            throw NavigationFailure("RabbitMQ에서 위치 안내 응답을 기다리다 시간이 초과됐습니다.")
        } catch (failure: IOException) {
            resetConnection()
            throw NavigationFailure("RabbitMQ에 연결할 수 없습니다. 주소, TLS 설정과 계정을 확인해 주세요.")
        } catch (failure: NavigationFailure) {
            resetConnection()
            throw failure
        }
    }

    private fun connect(): Connection {
        val tcp = Socket()
        install(tcp)
        tcp.connect(InetSocketAddress(config.host, config.port), TIMEOUT_MS)
        tcp.keepAlive = true
        tcp.soTimeout = TIMEOUT_MS
        val transport = if (config.tls) {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(tcp, config.host, config.port, true) as SSLSocket).apply {
                install(this)
                sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                soTimeout = TIMEOUT_MS
                startHandshake()
            }
        } else tcp
        return Connection(transport).apply {
            send("CONNECT", mapOf("accept-version" to "1.1,1.2", "host" to config.virtualHost,
                "login" to config.username, "passcode" to config.password, "heart-beat" to "0,0"))
            await { frame ->
                if (frame.command != "CONNECTED") null
                else if (frame.headers["version"] in setOf("1.1", "1.2")) Unit
                else throw NavigationFailure("RabbitMQ의 STOMP 버전을 확인해 주세요.")
            }
            send("SUBSCRIBE", mapOf("id" to SUBSCRIPTION, "destination" to "/topic/location", "ack" to "auto",
                "receipt" to "location-subscription"))
            await { frame ->
                if (frame.command == "RECEIPT" && frame.headers["receipt-id"] == "location-subscription") Unit
                else null
            }
        }
    }

    private fun install(next: Socket) = synchronized(socketLock) {
        if (closed) {
            next.close()
            throw IOException("STOMP client closed")
        }
        socket = next
    }

    private fun resetConnection() {
        connection = null
        synchronized(socketLock) { closeSocket() }
    }

    private fun closeSocket() {
        try { socket?.close() } catch (_: IOException) { }
        socket = null
    }

    override fun close() = synchronized(socketLock) {
        closed = true
        closeSocket()
    }

    private data class Frame(val command: String, val headers: Map<String, String>, val body: ByteArray)

    private class Connection(private val socket: Socket) {
        private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        private val output: OutputStream = BufferedOutputStream(socket.getOutputStream())

        fun send(command: String, headers: Map<String, String>, body: ByteArray = byteArrayOf()) {
            val header = buildString {
                appendLine(command)
                for ((name, value) in headers) appendLine("$name:$value")
                appendLine()
            }
            output.write(header.toByteArray(Charsets.UTF_8))
            output.write(body)
            output.write(0)
            output.flush()
        }

        fun <T : Any> await(result: (Frame) -> T?): T {
            val start = System.nanoTime()
            while (true) {
                val left = TIMEOUT_MS - (System.nanoTime() - start) / 1_000_000
                if (left <= 0) throw SocketTimeoutException()
                socket.soTimeout = left.toInt()
                val command = readUntil('\n'.code, MAX_HEADER).toString(Charsets.UTF_8).trimEnd('\r')
                if (command.isEmpty()) continue // STOMP heartbeat or padding
                val frame = readFrame(command)
                if (command == "ERROR") {
                    throw NavigationFailure("RabbitMQ가 요청을 거절했습니다. 계정, 가상 호스트와 토픽 권한을 확인해 주세요.")
                }
                result(frame)?.let { return it }
            }
        }

        private fun readFrame(command: String): Frame {
            val headers = mutableMapOf<String, String>()
            var headerCount = 0
            while (true) {
                val line = readUntil('\n'.code, MAX_HEADER).toString(Charsets.UTF_8).trimEnd('\r')
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon < 1 || ++headerCount > 32) throw IOException("Invalid STOMP headers")
                headers.putIfAbsent(line.substring(0, colon), line.substring(colon + 1))
            }
            val length = headers["content-length"]
            val body = if (length == null) {
                readUntil(0, MAX_BODY)
            } else {
                val size = length.toIntOrNull()?.takeIf { it in 0..MAX_BODY }
                    ?: throw IOException("Invalid STOMP content length")
                ByteArray(size).also {
                    input.readFully(it)
                    if (input.readUnsignedByte() != 0) throw IOException("Missing STOMP frame terminator")
                }
            }
            return Frame(command, headers, body)
        }

        private fun readUntil(end: Int, limit: Int): ByteArray {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val next = input.read()
                if (next == end) return bytes.toByteArray()
                if (next == -1) throw EOFException("STOMP connection closed")
                if (bytes.size() == limit) throw IOException("STOMP field too long")
                bytes.write(next)
            }
        }
    }

    private companion object {
        const val SUBSCRIPTION = "nav-decision-sub"
        const val TIMEOUT_MS = 8000
        const val MAX_HEADER = 4096
        const val MAX_BODY = 65_536
    }
}
