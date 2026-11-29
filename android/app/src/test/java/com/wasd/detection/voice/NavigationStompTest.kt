package com.wasd.detection.voice

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class NavigationStompTest {
    @Test fun sendsGpsAndReadsMatchingGuidanceOnOneSubscription() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val worker = Executors.newSingleThreadExecutor()
            try {
                val broker = worker.submit {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                        val output = socket.getOutputStream()
                        val connect = read(input)
                        assertEquals("CONNECT", connect.command)
                        assertEquals("/walking", connect.headers["host"])
                        assertEquals("test-app", connect.headers["login"])
                        output.writeFrame("CONNECTED", mapOf("version" to "1.2"))
                        val subscribe = read(input)
                        assertEquals("SUBSCRIBE", subscribe.command)
                        assertEquals("/topic/location", subscribe.headers["destination"])
                        assertEquals("auto", subscribe.headers["ack"])
                        val id = checkNotNull(subscribe.headers["id"])
                        output.writeFrame("RECEIPT", mapOf("receipt-id" to checkNotNull(subscribe.headers["receipt"])))

                        val first = location(read(input))
                        assertEquals(37.49, first.getDouble("latitude"), 0.0)
                        assertEquals(126.95, first.getDouble("longitude"), 0.0)
                        assertFalse(first.has("heading"))
                        assertTrue(first.getString("timestamp").endsWith("+09:00"))
                        val headers = mapOf("subscription" to id, "destination" to "/topic/location", "message-id" to "test")
                        output.writeFrame("MESSAGE", headers,
                            """{"request_id":"another-phone","status":"ARRIVED"}""")
                        output.writeFrame("MESSAGE", headers,
                            """{"request_id":"${first.getString("request_id")}","status":"NAVIGATING",
                               "remaining_distance_m":90,"next_instruction":{"type":"TURN_LEFT","distance_m":15,"description":"좌회전"}}""")

                        val second = location(read(input))
                        assertEquals(82.5, second.getDouble("heading"), 0.0)
                        output.writeFrame("MESSAGE", headers,
                            """{"request_id":"${second.getString("request_id")}","status":"OFFROUTE"}""")
                        val third = location(read(input))
                        output.writeFrame("MESSAGE", headers,
                            """{"request_id":"${third.getString("request_id")}","status":"ARRIVED"}""")
                    }
                }
                val config = NavigationStompConfig("stomp://127.0.0.1:${server.localPort}", "/walking", "test-app", "test-only")
                NavigationStompClient(config).use { client ->
                    val fix = NavigationFix(Coordinates(37.49, 126.95), 1800000000000, 12, null)
                    val first = client.updateLocation(fix)
                    assertEquals("NAVIGATING", first.status)
                    assertEquals(90, first.remainingMetres)
                    assertEquals(15, first.instructionMetres)
                    assertEquals("좌회전", first.instruction)
                    assertEquals("OFFROUTE", client.updateLocation(fix.copy(heading = 82.5f)).status)
                    assertEquals("ARRIVED", client.updateLocation(fix).status)
                }
                broker.get(5, TimeUnit.SECONDS)
            } finally {
                worker.shutdownNow()
            }
        }
    }

    @Test fun interpretsBrokerTransportAndRejectsInvalidSettings() {
        assertEquals(61613, NavigationStompConfig("stomp://broker.example", "/", "app", "pw").port)
        val tls = NavigationStompConfig("stomps://broker.example", "/", "app", "pw")
        assertTrue(tls.tls)
        assertEquals(61614, tls.port)
        assertThrows(IllegalArgumentException::class.java) {
            NavigationStompConfig("wss://broker.example/ws", "/", "app", "pw")
        }
        assertThrows(IllegalArgumentException::class.java) {
            NavigationStompConfig("stomp://broker.example", "/", "app\nlogin:other", "pw")
        }
    }

    private data class Frame(val command: String, val headers: Map<String, String>, val body: String)

    private fun read(input: BufferedReader): Frame {
        val command = checkNotNull(input.readLine())
        val headers = buildMap {
            while (true) {
                val line = checkNotNull(input.readLine())
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                put(line.substring(0, colon), line.substring(colon + 1))
            }
        }
        val body = buildString {
            while (true) {
                val char = input.read()
                check(char >= 0)
                if (char == 0) break
                append(char.toChar())
            }
        }
        return Frame(command, headers, body)
    }

    private fun location(frame: Frame): JSONObject {
        assertEquals("SEND", frame.command)
        assertEquals("/queue/location", frame.headers["destination"])
        assertEquals(frame.body.toByteArray(Charsets.UTF_8).size.toString(), frame.headers["content-length"])
        return JSONObject(frame.body)
    }

    private fun OutputStream.writeFrame(command: String, headers: Map<String, String>, body: String? = null) {
        val bytes = body.orEmpty().toByteArray(Charsets.UTF_8)
        val fields = if (body == null) headers else headers + ("content-length" to bytes.size.toString())
        val frame = buildString {
            append("\r\n$command\r\n")
            for ((name, value) in fields) append("$name:$value\r\n")
            append("\r\n")
        }
        write(frame.toByteArray(Charsets.UTF_8))
        write(bytes)
        write(0)
        flush()
    }
}
