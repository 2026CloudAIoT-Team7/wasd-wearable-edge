package com.wasd.detection.voice

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal class TranscriptionFailure(message: String) : IOException(message)

internal class OpenAiTranscriber(
    private val apiKey: String,
    private val open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) {
    fun transcribe(wav: ByteArray): String {
        val boundary = UUID.randomUUID().toString()
        val prefix = (
            "--$boundary\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\ngpt-transcribe\r\n" +
                "--$boundary\r\nContent-Disposition: form-data; name=\"languages[]\"\r\n\r\nko\r\n" +
                "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"recording.wav\"\r\n" +
                "Content-Type: audio/wav\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        val suffix = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val connection = open(URL("https://api.openai.com/v1/audio/transcriptions"))
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 8000
            connection.readTimeout = 30000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.setRequestProperty("Authorization", "Bearer $apiKey")
            connection.setFixedLengthStreamingMode(prefix.size + wav.size + suffix.size)
            connection.outputStream.use {
                it.write(prefix)
                it.write(wav)
                it.write(suffix)
            }
            val status = connection.responseCode
            if (status != 200) throw TranscriptionFailure(
                when (status) {
                    401, 403 -> "OpenAI API 키와 프로젝트 권한을 확인해 주세요."
                    429 -> "OpenAI API 사용 한도와 결제 상태를 확인해 주세요."
                    else -> "OpenAI 전사 요청이 실패했습니다 (HTTP $status)."
                }
            )
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val text = StringBuilder()
                val buffer = CharArray(4096)
                var count = reader.read(buffer)
                while (count >= 0) {
                    if (text.length + count > 65536) throw TranscriptionFailure("OpenAI 전사 응답이 너무 큽니다.")
                    text.append(buffer, 0, count)
                    count = reader.read(buffer)
                }
                text.toString()
            }
            return (JSONObject(body).opt("text") as? String)?.trim()
                ?: throw TranscriptionFailure("OpenAI 전사 응답에 텍스트가 없습니다.")
        } catch (e: TranscriptionFailure) {
            throw e
        } catch (_: JSONException) {
            throw TranscriptionFailure("OpenAI 전사 응답을 읽을 수 없습니다.")
        } catch (_: IOException) {
            throw TranscriptionFailure("OpenAI 전사에 연결할 수 없거나 응답 시간이 초과됐습니다.")
        } finally {
            connection.disconnect()
        }
    }
}
