package com.wasd.detection.voice

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class NavigationApiTest {
    private val start = Coordinates(37.49, 126.95)
    private val target = DestinationCandidate("p2", "숭실대학교 정보관", "상도로 369", Coordinates(37.496, 126.9537))

    @Test fun sendsCurrentAndSelectedCoordinatesInRouteRequest() {
        val request = NavigationApi.routeBody("route-1", start, target)
        assertEquals("route-1", request.getString("request_id"))
        assertEquals(start.latitude, request.getJSONObject("current").getDouble("latitude"), 0.0)
        assertEquals(target.coordinates.longitude, request.getJSONObject("destination").getDouble("longitude"), 0.0)
        assertEquals(target.name, request.getJSONObject("destination").getString("name"))
    }

    @Test fun sendsGpsTimeAndOmitsUnavailableHeading() {
        val fix = NavigationFix(start, 1800000000000, 3, null)
        val request = NavigationApi.locationBody(fix)
        assertEquals("2027-01-15T08:00:00Z", request.getString("timestamp"))
        assertFalse(request.has("heading"))
        assertEquals(82.5, NavigationApi.locationBody(fix.copy(heading = 82.5f)).getDouble("heading"), 0.0)
    }

    @Test fun requiresRouteGeometryAndUsesServerGuidance() {
        val valid = JSONObject("""{"total_distance_m":146.3,"estimated_time_sec":120,
            "route_points":[{"sequence":0,"latitude":37.49,"longitude":126.95}]}""")
        assertEquals(RouteSummary(146, 120), NavigationApi.routeSummary(valid))
        assertThrows(NavigationFailure::class.java) {
            NavigationApi.routeSummary(JSONObject(valid.toString().replace("37.49", "100")))
        }
        assertThrows(NavigationFailure::class.java) { NavigationApi.routeSummary(JSONObject("{}")) }
        val guidance = NavigationApi.guidance(JSONObject("""{"status":"NAVIGATING","remaining_distance_m":120,
            "next_instruction":{"type":12,"distance_m":32,"point_index":3}}"""))
        assertEquals("목적지까지 약 120미터 남았습니다. 약 32미터 앞, 좌회전하세요.", guidance.sentence())
        val unknown = NavigationApi.guidance(JSONObject("""{"status":"NAVIGATING","next_instruction":{"type":300}}"""))
        assertNull(unknown.instruction)
        assertEquals("ARRIVED", NavigationApi.guidance(JSONObject("""{"status":"ARRIVED"}""")).status)
    }
}
