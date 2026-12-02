package com.wasd.detection.voice

import java.text.Normalizer

internal data class DestinationChoices(
    val query: String,
    val places: List<DestinationCandidate>,
    val selectedIndex: Int? = null,
) {
    fun menu(): String = places.mapIndexed { index, place -> "${index + 1}. ${place.label()}" }.joinToString("\n")

    fun searchAnnouncement(): String = "$query 검색 결과, 후보 ${places.size}개입니다. ${announcement()}"

    fun announcement(): String {
        val names = places.groupingBy { compact(it.name) }.eachCount()
        val list = places.mapIndexed { index, place ->
            val detail = if (names[compact(place.name)] == 1) place.name else place.label()
            "${index + 1}번, $detail."
        }.joinToString(" ")
        return "$list 버튼을 누르고 원하는 번호를 말씀해 주세요. 원하는 곳이 없으면 다시 또는 새 목적지를 말씀해 주세요."
    }
}

internal sealed interface DestinationReply {
    data class Search(val query: String) : DestinationReply
    data class Select(val index: Int) : DestinationReply
    data object StopNavigation : DestinationReply
    data object RetryInput : DestinationReply
    data object RepeatChoices : DestinationReply
    data object Clarify : DestinationReply
}

private fun compact(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC)
    .filter(Char::isLetterOrDigit)

private val retryWords = setOf("다시", "다시요", "아니", "아니요", "없어요", "없습니다", "다시입력", "다시검색",
    "다시검색해주세요", "다시말할게요", "다른곳", "다른곳으로", "원하는곳이없어요", "원하는목적지가없어요", "취소", "취소해주세요")
private val repeatWords = setOf("다시읽어줘", "다시읽어주세요", "다시들려줘", "다시들려주세요", "후보다시", "후보다시읽어주세요")
private val stopNavigation = Regex("^(?:경로)?안내(?:를)?종료(?:해주세요|해줘|해|요)?$")
private val affirmativeWords = setOf("네", "예", "맞아요", "그걸로해주세요", "거기로가주세요")
private val newQuery = Regex("^(?:(?:아니요?[,!]?\\s+)?(?:다시\\s*검색|새\\s*목적지|다시)|아니요?|없어요)(?:\\s*[:：,]\\s*|\\s+)(.+)$")
private val choiceEnding = "(?:(?:으로|로)?(?:선택(?:해주세요|해줘)?|해주세요|해줘|할게요|가주세요|갈게요|가자)|으로요|로요|으로|로|이요|요|입니다)?"
private val numberChoice = Regex("^(?:후보)?([0-9]{1,3}번?|[일이삼사오]번|첫번째|두번째|세번째)(?:후보)?$choiceEnding$")
private val ambiguousNumbers = Regex("(?:[0-9]{1,3}|[일이삼사오])번(?:이나|이랑|하고|또는|아니고|아니라)")
private val numbers = mapOf("일번" to 1, "이번" to 2, "삼번" to 3, "사번" to 4, "오번" to 5,
    "첫번째" to 1, "두번째" to 2, "세번째" to 3)

internal fun interpretDestinationReply(transcript: String, choices: DestinationChoices?): DestinationReply {
    val text = compact(transcript)
    if (stopNavigation.matches(text)) return DestinationReply.StopNavigation
    val places = choices?.takeIf { it.selectedIndex == null }?.places.orEmpty()
    if (text in retryWords) return DestinationReply.RetryInput
    if (text in repeatWords) return if (places.isEmpty()) DestinationReply.Clarify else DestinationReply.RepeatChoices
    if (text.isEmpty() || text in affirmativeWords) return DestinationReply.Clarify

    newQuery.matchEntire(transcript.trim())?.groupValues?.get(1)?.let { query ->
        if (compact(query).isNotEmpty()) return DestinationReply.Search(query.trim())
    }
    val number = numberChoice.matchEntire(text)?.groupValues?.get(1)
    if (number != null) {
        val index = (number.removeSuffix("번").toIntOrNull() ?: numbers.getValue(number)) - 1
        return if (index in places.indices) DestinationReply.Select(index) else DestinationReply.Clarify
    }
    if (ambiguousNumbers.containsMatchIn(text)) return DestinationReply.Clarify

    val matches = places.indices.filter { index ->
        val place = places[index]
        val name = compact(place.name)
        val full = name + compact(place.address)
        val end = Regex("^${Regex.escape(name)}$choiceEnding$")
        text == full || end.matches(text)
    }
    return when (matches.size) {
        0 -> DestinationReply.Search(transcript.trim())
        1 -> DestinationReply.Select(matches.single())
        else -> DestinationReply.Clarify
    }
}
