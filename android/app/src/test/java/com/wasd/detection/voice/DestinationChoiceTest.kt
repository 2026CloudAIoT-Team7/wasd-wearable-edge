package com.wasd.detection.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class DestinationChoiceTest {
    private val gate = DestinationCandidate("gate", "숭실대학교 정문", "상도로 369", Coordinates(37.49, 126.95))
    private val station = DestinationCandidate("station", "숭실대입구역", "상도로 378", Coordinates(37.49, 126.96))
    private val choices = DestinationChoices("숭실대", listOf(gate, station))

    @Test fun spokenNumberOnlySelectsAnAvailableCandidate() {
        assertEquals(DestinationReply.Select(1), interpretDestinationReply("2번으로 해 주세요.", choices))
        assertEquals(DestinationReply.Select(1), interpretDestinationReply("두 번째요!", choices))
        assertEquals(DestinationReply.Select(1), interpretDestinationReply("이 번", choices))
        assertEquals(DestinationReply.Clarify, interpretDestinationReply("3번", choices))
        assertEquals(DestinationReply.Clarify, interpretDestinationReply("1번이나 2번", choices))
        assertEquals(DestinationReply.Clarify, interpretDestinationReply("2번", choices.copy(selectedIndex = 0)))
    }

    @Test fun spokenCorrectionsAreNotSentAsPlaceNames() {
        assertEquals(DestinationReply.RetryInput, interpretDestinationReply("아니요.", choices))
        assertEquals(DestinationReply.RepeatChoices, interpretDestinationReply("다시 읽어 주세요", choices))
        assertEquals(DestinationReply.Search("숭실대학교 정보관"),
            interpretDestinationReply("다시 검색, 숭실대학교 정보관", choices))
        assertEquals(DestinationReply.Search("숭실대입구역 2번 출구"),
            interpretDestinationReply("숭실대입구역 2번 출구", choices))
    }

    @Test fun stopNavigationIsRecognizedFromTheCompleteUtterance() {
        assertEquals(DestinationReply.StopNavigation, interpretDestinationReply("안내 종료.", null))
        assertEquals(DestinationReply.StopNavigation,
            interpretDestinationReply("경로 안내를 종료해 주세요.", choices.copy(selectedIndex = 0)))
        assertEquals(DestinationReply.Search("안내 종료 카페"),
            interpretDestinationReply("안내 종료 카페", choices))
    }

    @Test fun exactNamesRequireAUniqueMatch() {
        assertEquals(DestinationReply.Select(1), interpretDestinationReply("숭실대입구역으로 가 주세요", choices))
        val duplicate = choices.copy(places = listOf(gate, gate.copy(placeId = "other", address = "다른 주소")))
        assertEquals(DestinationReply.Clarify, interpretDestinationReply("숭실대학교 정문", duplicate))
        assertEquals(DestinationReply.Select(1), interpretDestinationReply("숭실대학교 정문 다른 주소", duplicate))
    }
}
