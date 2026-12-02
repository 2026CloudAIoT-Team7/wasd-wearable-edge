package com.wasd.detection.voice

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavigationSpeechTest {
    private val aheadLeft = NavigationCue("앞에서 좌회전합니다.", afterCurrent = true)
    private val turnLeft = NavigationCue("지금 좌회전하세요.")
    private val route = RouteSummary(750, 600)
    private val totals = "숭실대학교까지 전체 거리는 750미터, 예상 시간은 약 10분입니다."

    private fun ManeuverAnnouncements.cue(guidance: Guidance) = cue(guidance, route, "숭실대학교")

    private fun afterStart() = ManeuverAnnouncements().apply { cue(step(700, point = 0)) }

    private fun step(distance: Int, point: Int = 3, type: String = "TURN_LEFT",
                     description: String = "${distance}미터 앞에서 회전하세요") = NavigationApi.guidance(
        JSONObject().put("status", "NAVIGATING").put("remaining_distance_m", 700)
            .put("next_instruction", JSONObject()
                .put("point_index", point).put("type", type).put("distance_m", distance)
                .put("description", description))
    )

    @Test fun firstAnnouncementReadsFullServerGuidanceAndStartsTrackingCheckpoints() {
        val announcements = ManeuverAnnouncements()
        assertEquals(
            NavigationCue("$totals 목적지까지 약 700미터 남았습니다. 약 320미터 앞, 정문에서 좌회전하세요."),
            announcements.cue(step(320, description = "정문에서 좌회전하세요.")),
        )
        assertNull(announcements.cue(step(320)))
        assertEquals(aheadLeft, announcements.cue(step(299)))
        assertNull(announcements.cue(step(301)))
        assertNull(announcements.cue(step(285)))
        assertEquals(aheadLeft, announcements.cue(step(100)))
        assertNull(announcements.cue(step(98)))
        assertEquals(aheadLeft, announcements.cue(step(19)))
        assertNull(announcements.cue(step(6)))
        assertEquals(turnLeft, announcements.cue(step(5)))
        assertNull(announcements.cue(step(7)))
        assertNull(announcements.cue(step(4)))
    }

    @Test fun initialManeuverAtCheckpointIsReadOnlyOnce() {
        val announcements = ManeuverAnnouncements()
        val guidance = step(20, description = "정문에서 좌회전하세요.")
        assertEquals(
            NavigationCue("$totals 목적지까지 약 700미터 남았습니다. 약 20미터 앞, 정문에서 좌회전하세요."),
            announcements.cue(guidance),
        )
        assertNull(announcements.cue(guidance))
        assertNull(announcements.cue(step(19)))
        assertEquals(turnLeft, announcements.cue(step(5)))
    }

    @Test fun initialAnnouncementReadsAvailableFieldsWhenThereIsNoManeuver() {
        val announcements = ManeuverAnnouncements()
        val guidance = NavigationApi.guidance(JSONObject("""{"status":"NAVIGATING","remaining_distance_m":700}"""))
        assertEquals(NavigationCue("$totals 목적지까지 약 700미터 남았습니다."), announcements.cue(guidance))
        assertNull(announcements.cue(guidance))
    }

    @Test fun skippedCheckpointsProduceOnlyTheMostImmediateInstruction() {
        val announcements = afterStart()
        assertNull(announcements.cue(step(310, type = "13")))
        assertEquals(NavigationCue("지금 우회전하세요."), announcements.cue(step(3, type = "13")))
        assertNull(announcements.cue(step(2, type = "13")))
        assertEquals(turnLeft, announcements.cue(step(4, point = 4)))
    }

    @Test fun revisitingAnOldPointDoesNotReplayItsCueAndReroutingResetsIt() {
        val announcements = afterStart()
        assertEquals(turnLeft, announcements.cue(step(5)))
        assertEquals(aheadLeft, announcements.cue(step(20, point = 4)))
        assertNull(announcements.cue(step(4)))
        announcements.reset()
        assertEquals(turnLeft, announcements.cue(step(5)))
    }

    @Test fun straightOrFacilityInstructionsDoNotTriggerAFiveMetreTurn() {
        val announcements = afterStart()
        assertNull(announcements.cue(step(25, type = "CROSSWALK")))
        assertEquals(NavigationCue("횡단보도가 있습니다.", afterCurrent = true),
            announcements.cue(step(18, type = "CROSSWALK")))
        assertNull(announcements.cue(step(5, type = "CROSSWALK")))
    }
}
