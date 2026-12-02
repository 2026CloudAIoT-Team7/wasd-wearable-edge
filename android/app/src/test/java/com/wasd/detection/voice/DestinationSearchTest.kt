package com.wasd.detection.voice

import java.net.URLDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class DestinationSearchTest {
    private fun config(api: String = "https://nav.example/v1/", key: String = "ab".repeat(32)) =
        VoiceConfig(key, "sk-test", api)

    @Test fun searchEncodesSpokenQueryAndPreservesBasePath() {
        val cfg = config()
        val words = "숭실대 & 중앙도서관?"
        val url = DestinationSearch(cfg.apiBaseUrl).requestUrl(words, Coordinates(37.4963, 126.9574))
        assertEquals("/v1/destination/search", url.path)
        val query = url.query.split("&").associate {
            val (key, value) = it.split("=", limit = 2)
            key to URLDecoder.decode(value, "UTF-8")
        }
        assertEquals(mapOf("search_query" to words, "top_k" to "3",
            "current_latitude" to "37.4963", "current_longitude" to "126.9574"), query)
    }

    @Test fun phoneSettingsRequireAPairingKeyAndHttpsSearch() {
        assertEquals(32, config().audioKey.size)
        assertThrows(IllegalArgumentException::class.java) { config(key = "1234") }
        assertThrows(IllegalArgumentException::class.java) { config(api = "http://nav.example") }
        assertThrows(IllegalArgumentException::class.java) { config(api = "https://user:pass@nav.example") }
    }

    @Test fun missingOrInvalidCoordinatesCannotStandInForGps() {
        assertFalse(Coordinates(Double.NaN, 2.0).valid())
        assertFalse(Coordinates(37.0, 181.0).valid())
    }

    @Test fun candidateParsingUsesTheSearchApiResponse() {
        val search = DestinationSearch(config().apiBaseUrl)
        val body = """{"search_results":[{"place_id":"s1","name":"숭실대학교","address":"상도로 369",
            "latitude":37.496,"longitude":126.9537}]}"""
        assertEquals(listOf(DestinationCandidate("s1", "숭실대학교", "상도로 369", Coordinates(37.496, 126.9537))),
            search.candidates(body))
        assertEquals(emptyList<DestinationCandidate>(), search.candidates("""{"search_results":[]}"""))
        assertThrows(SearchFailure::class.java) { search.candidates(body.replace("37.496", "100")) }
        assertThrows(SearchFailure::class.java) { search.candidates("""{"error":"not available"}""") }
        assertThrows(SearchFailure::class.java) { search.candidates("<html>error</html>") }
    }
}
