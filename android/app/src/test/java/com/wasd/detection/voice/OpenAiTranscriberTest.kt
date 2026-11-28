package com.wasd.detection.voice

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiTranscriberTest {
    @Test fun sendsWavWithTheExistingModelAndReturnsText() {
        var request: Fixture? = null
        val client = OpenAiTranscriber("test-key") { Fixture(it, 200).also { request = it } }
        assertEquals("숭실대", client.transcribe(wavFromPcm(byteArrayOf(0, 1))))
        val sent = requireNotNull(request)
        assertEquals("api.openai.com", sent.url.host)
        assertEquals("/v1/audio/transcriptions", sent.url.path)
        assertEquals("POST", sent.requestMethod)
        assertEquals("Bearer test-key", sent.getRequestProperty("Authorization"))
        assertFalse(sent.instanceFollowRedirects)
        val body = sent.output.toString("ISO-8859-1")
        assertTrue(body.contains("name=\"model\"\r\n\r\ngpt-transcribe"))
        assertTrue(body.contains("name=\"languages[]\"\r\n\r\nko"))
        assertTrue(body.contains("Content-Type: audio/wav\r\n\r\nRIFF"))
    }

    @Test fun invalidCredentialsDoNotProduceTranscriptText() {
        val client = OpenAiTranscriber("test-key") { Fixture(it, 401) }
        assertThrows(TranscriptionFailure::class.java) { client.transcribe(byteArrayOf(0, 1)) }
    }

    private class Fixture(url: URL, private val status: Int) : HttpsURLConnection(url) {
        val output = ByteArrayOutputStream()
        override fun getOutputStream() = output
        override fun getResponseCode() = status
        override fun getInputStream() = ByteArrayInputStream("""{"text":" 숭실대 "}""".toByteArray())
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = ""
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate>? = null
    }
}
