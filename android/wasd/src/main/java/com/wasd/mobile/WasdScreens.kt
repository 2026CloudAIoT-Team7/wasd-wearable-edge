package com.wasd.mobile

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import com.wasd.detection.R
import kotlin.math.roundToInt

enum class WasdPage { HOME, DEVICE, WIFI, CHECK, SETTINGS, GLASSES, SPEECH, WARNING, DESTINATION }

enum class WasdAction {
    BACK, HOME, SETTINGS, DEVICE, WIFI, CHECK, REFRESH, GLASSES, SPEECH, WARNING, DESTINATION,
    START_ANALYSIS, STOP_ANALYSIS, DISCONNECT, EDIT_DEVICE, CONNECTION_OPTIONS, WIFI_SETTINGS,
    HOTSPOT_SETTINGS, DEFAULT_TTS, SAMSUNG_TTS, CHOOSE_VOICE, SAMPLE_SPEECH, SAMPLE_WARNING,
    END_GUIDANCE, RETRY_GUIDANCE
}

data class WasdUiState(
    val deviceId: String = "glasses-01",
    val connected: Boolean = false,
    val cameraConnected: Boolean = false,
    val audioConnected: Boolean = false,
    val connectionRequested: Boolean = false,
    val cameraStatus: String = "수신 대기",
    val voiceStatus: String = "확인 전",
    val voiceMessage: String = "",
    val analysisStatus: String = "시작 전",
    val analyzing: Boolean = false,
    val samsungTts: Boolean = false,
    val voiceLabel: String = "한국어",
    val guidanceActive: Boolean = false,
    val routeMessage: String = "",
    val routeRetry: Boolean = false
)

private const val INK = 0xff132138.toInt()
private const val MUTED = 0xff43546e.toInt()
private const val BLUE = 0xff1649cf.toInt()
private const val PALE = 0xffe7efff.toInt()
private const val PAPER = 0xfff5f8fd.toInt()
private const val OUTLINE = 0xffc3d1e4.toInt()
private const val NAVY = 0xff102443.toInt()
private const val ON_NAVY = 0xffd4e2ff.toInt()
private const val WHITE = 0xffffffff.toInt()

class WasdScreens(private val context: Context, private val onAction: (WasdAction) -> Unit) {
    private var currentPage: WasdPage? = null
    private var previousState: WasdUiState? = null
    private var latestFrame: WalkingPreviewFrame? = null
    private var preview: GlassesPreview? = null
    private var narrowSpacing = false
    private var sideBySide = false
    private var lastWidth = 0
    private var lastHeight = 0

    private val root = object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val height = MeasureSpec.getSize(heightMeasureSpec)
            if (width > 0 && height > 0 && (width != lastWidth || height != lastHeight)) {
                lastWidth = width
                lastHeight = height
                sideBySide = width >= dp(570) && width > height
                narrowSpacing = height < dp(730) || sideBySide || resources.configuration.fontScale > 1.25f
                currentPage?.let { page -> previousState?.let { build(page, it, reset = false) } }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }.apply { setBackgroundColor(PAPER) }
    val view: View get() = root

    private lateinit var header: LinearLayout
    private lateinit var deck: CardPages
    private lateinit var foot: LinearLayout
    private val body: LinearLayout get() = deck.cards

    internal fun showPreview(frame: WalkingPreviewFrame?) {
        latestFrame = frame
        preview?.frame = frame
    }

    fun show(page: WasdPage, state: WasdUiState) {
        val changed = currentPage != page
        if (!changed && previousState?.sameScreen(page, state) == true) return
        currentPage = page
        previousState = state
        if (lastWidth > 0) build(page, state, reset = changed) else root.requestLayout()
    }

    private fun build(page: WasdPage, state: WasdUiState, reset: Boolean) {
        val contentPage = if (!reset && ::deck.isInitialized) deck.page else 0
        preview = null
        root.removeAllViews()
        val shell = LinearLayout(context).apply {
            orientation = if (sideBySide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            pad(0, if (narrowSpacing) 2 else 8, 0, if (narrowSpacing) 4 else 8)
        }
        val width = minOf(lastWidth, dp(if (sideBySide) 1024 else 560))
        root.addView(shell, FrameLayout.LayoutParams(width, MATCH_PARENT, Gravity.CENTER_HORIZONTAL))
        val rail = if (sideBySide) stack().also {
            shell.addView(it, LinearLayout.LayoutParams((width * .4f).roundToInt(), MATCH_PARENT))
        } else shell
        header = stack()
        rail.put(header)
        deck = CardPages(context).apply {
            this.page = contentPage
            pad(if (sideBySide) 8 else gutter, if (sideBySide) 6 else 0, gutter, 0)
        }
        if (sideBySide) shell.addView(deck, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        else shell.addView(deck, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        foot = stack().apply { gravity = Gravity.BOTTOM; pad(gutter, 0, gutter, 0) }
        if (sideBySide) rail.addView(foot, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        else rail.put(foot)
        val (title, subtitle) = when (page) {
            WasdPage.HOME -> "보행 분석" to "카메라 영상으로 보행 중 위험을 확인해요."
            WasdPage.DEVICE -> "안경 확인" to "전원을 켜고 사용할 안경을 확인해 주세요."
            WasdPage.WIFI -> "Wi-Fi 연결 준비" to "두 기기를 같은 네트워크에 연결해요."
            WasdPage.CHECK -> "연결 확인" to "카메라와 음성·진동 연결을 확인해요."
            WasdPage.SETTINGS -> "설정" to "안경 연결과 보행 안내를 설정해요."
            WasdPage.GLASSES -> "안경 연결" to "안경과 휴대폰을 같은 Wi-Fi에 연결해요."
            WasdPage.SPEECH -> "음성 안내" to "휴대폰에서 사용할 안내 음성을 선택해요."
            WasdPage.WARNING -> "위험 경고" to "위험을 감지하면 음성과 진동으로 알려줘요."
            WasdPage.DESTINATION -> "음성 목적지" to "안경 버튼을 눌러 목적지를 말해요."
        }
        toolbar(page, state)
        val heading = stack().apply { pad(gutter, 0, gutter, if (narrowSpacing) 9 else 22) }
        header.put(heading)
        heading.put(label(title, if (narrowSpacing) 29 else 36, weight = 900).apply {
            isAccessibilityHeading = true
        }, top = if (narrowSpacing) 1 else 8)
        heading.put(label(subtitle, 17, MUTED), top = if (narrowSpacing) 2 else 6)
        when (page) {
            WasdPage.HOME -> home(state)
            WasdPage.DEVICE -> device(state)
            WasdPage.WIFI -> wifi()
            WasdPage.CHECK -> check(state)
            WasdPage.SETTINGS -> settings(state)
            WasdPage.GLASSES -> glasses(state)
            WasdPage.SPEECH -> speech(state)
            WasdPage.WARNING -> warning()
            WasdPage.DESTINATION -> destination(state)
        }
        if (root.accessibilityPaneTitle != title) root.accessibilityPaneTitle = title
    }

    private fun WasdUiState.sameScreen(page: WasdPage, other: WasdUiState): Boolean = when (page) {
        WasdPage.WIFI, WasdPage.WARNING -> true
        WasdPage.DEVICE -> deviceId == other.deviceId && sameAnalysisControl(other)
        WasdPage.GLASSES -> connected == other.connected && connectionRequested == other.connectionRequested &&
            sameAnalysisControl(other)
        WasdPage.SPEECH -> samsungTts == other.samsungTts && voiceLabel == other.voiceLabel
        WasdPage.SETTINGS -> connected == other.connected && samsungTts == other.samsungTts && voiceLabel == other.voiceLabel
        WasdPage.CHECK -> cameraConnected == other.cameraConnected && audioConnected == other.audioConnected &&
            cameraStatus == other.cameraStatus && voiceStatus == other.voiceStatus
        WasdPage.DESTINATION -> voiceMessage == other.voiceMessage && sameRoute(other)
        WasdPage.HOME -> connected == other.connected && connectionRequested == other.connectionRequested &&
            cameraConnected == other.cameraConnected && cameraStatus == other.cameraStatus &&
            analysisStatus == other.analysisStatus && analyzing == other.analyzing && sameRoute(other)
    }

    private fun WasdUiState.sameRoute(other: WasdUiState) =
        routeMessage == other.routeMessage && routeRetry == other.routeRetry && guidanceActive == other.guidanceActive

    private fun WasdUiState.sameAnalysisControl(other: WasdUiState) =
        cameraConnected == other.cameraConnected && analyzing == other.analyzing

    private fun toolbar(page: WasdPage, state: WasdUiState) {
        val main = page == WasdPage.HOME || page == WasdPage.SETTINGS
        val bar = row().apply { pad(if (page == WasdPage.HOME) 16 else gutter, 0, gutter, 0) }
        header.put(bar)
        if (main) {
            bar.weighted(label("WASD", if (page == WasdPage.HOME) 22 else 24, BLUE, 900))
            val settings = page == WasdPage.HOME
            bar.addView(textButton(if (settings) "설정" else "분석 화면", if (settings) WasdAction.SETTINGS else WasdAction.HOME))
        } else {
            val offerAnalysis = (page == WasdPage.DEVICE || page == WasdPage.GLASSES) &&
                (state.cameraConnected || state.analyzing)
            val iconOnly = offerAnalysis && (sideBySide || context.resources.configuration.fontScale >= 1.4f)
            val back = row().apply {
                minimumHeight = dp(48)
                minimumWidth = dp(48)
                put(icon(R.drawable.wasd_back, BLUE), 20, 20)
                if (iconOnly) {
                    gravity = Gravity.CENTER
                    contentDescription = "뒤로 가기"
                } else {
                    put(label("뒤로 가기", 17, BLUE, 700), width = WRAP_CONTENT, start = 4)
                }
                action(WasdAction.BACK, 10)
            }
            bar.addView(back)
            if (offerAnalysis) {
                val toggle = if (state.analyzing) textButton("보행 분석 중지", WasdAction.STOP_ANALYSIS)
                    else textButton("보행 분석 시작", WasdAction.START_ANALYSIS)
                toggle.background = shape(PALE, 12)
                val end = FrameLayout(context).apply {
                    addView(toggle, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.END))
                }
                bar.weighted(end, 6)
            }
        }
    }

    private fun home(s: WasdUiState) {
        body.put(deviceSummary(s, management = false).apply {
            if (s.connectionRequested || s.connected) action(WasdAction.GLASSES, 20)
        })
        section("보행 분석 상태", 22)
        statusRow("카메라 영상", s.cameraStatus)
        statusRow("보행 분석", s.analysisStatus, 9)
        routeStatus(s)
        val (action, caption) = when {
            s.analyzing -> WasdAction.STOP_ANALYSIS to "보행 분석 중지"
            s.cameraConnected -> WasdAction.START_ANALYSIS to "보행 분석 시작"
            s.connectionRequested || s.connected -> WasdAction.CHECK to "연결 상태 확인"
            else -> WasdAction.DEVICE to "안경 연결 시작"
        }
        val note = when {
            s.analyzing -> "영상이 끊긴 동안 보행 경고가 멈춰요."
            s.cameraConnected -> "안경 카메라로 보행 중 위험을 확인해요."
            s.connectionRequested || s.connected -> "카메라와 음성·진동 연결을 확인해요."
            else -> "안경을 연결하면 보행 분석을 시작할 수 있어요."
        }
        footer(caption, action, note)
    }

    private fun device(s: WasdUiState) {
        product(s, compact = true)
        info("장치 ID와 연결 키", "앱과 안경에 같은 값을 설정해 주세요.", top = 20,
            action = WasdAction.EDIT_DEVICE)
        footer("이 안경 사용", WasdAction.WIFI)
    }

    private fun wifi() {
        info("같은 Wi-Fi 사용", "안경에 설정된 2.4 GHz Wi-Fi에\n휴대폰을 연결하세요.", action = WasdAction.WIFI_SETTINGS)
        info("휴대폰 핫스팟 사용", "안경에 설정된 핫스팟을\n휴대폰 설정에서 켠 뒤 돌아오세요.", top = 10,
            action = WasdAction.HOTSPOT_SETTINGS)
        info("연결 확인 전", "안경 전원을 켜고 WASD 앱을 열어 두세요.", tinted = true, top = 20)
        footer("연결 상태 확인", WasdAction.CHECK)
    }

    private fun check(s: WasdUiState) {
        statusRow("카메라 영상", s.cameraStatus)
        val setupAction = if (s.voiceStatus in setOf("연결 키 필요", "설정 확인")) WasdAction.EDIT_DEVICE else null
        statusRow("음성 입력·안경 진동", s.voiceStatus, 10, setupAction)
        if (!s.cameraConnected) {
            info("카메라 영상이 들어오지 않을 때", "안경 전원과 Wi-Fi를 확인하세요.\n영상이 끊긴 동안 보행 경고가 멈춰요.",
                tinted = true, top = 20)
        }
        if (s.cameraConnected && !s.audioConnected) {
            body.put(textButton("분석 화면으로", WasdAction.HOME), top = 10)
        }
        val ready = s.cameraConnected && s.audioConnected
        footer(if (ready) "분석 화면으로" else "다시 확인", if (ready) WasdAction.HOME else WasdAction.REFRESH,
            "영상과 음성·진동을 각각 확인해요.")
    }

    private fun settings(s: WasdUiState) {
        body.put(deviceSummary(s, management = true), top = 2)
        section("안내 설정", 22)
        menu("음성 안내", "${if (s.samsungTts) "삼성 TTS" else "휴대폰 기본 TTS"}  ·  ${s.voiceLabel}",
            R.drawable.wasd_speaker, WasdAction.SPEECH)
        menu("위험 경고", "음성  ·  진동", R.drawable.wasd_warning, WasdAction.WARNING, 10)
        menu("음성 목적지", "안경 버튼  ·  후보 선택", R.drawable.wasd_mic, WasdAction.DESTINATION, 10)
    }

    private fun glasses(s: WasdUiState) {
        product(s, compact = false)
        info("연결 정보", "장치 ID와 연결 키를 안경 설정과 맞춰 주세요.\n연결을 확인할 때는 앱을 열어 두세요.",
            top = 20, action = WasdAction.CONNECTION_OPTIONS)
        val disconnect = s.connected || s.connectionRequested
        footer(if (disconnect) "안경 연결 해제" else "안경 연결 시작",
            if (disconnect) WasdAction.DISCONNECT else WasdAction.DEVICE, "안경 전원을 켜고 앱을 열어 두세요.")
    }

    private fun speech(s: WasdUiState) {
        section("음성 엔진")
        radio("휴대폰 기본 TTS", !s.samsungTts, WasdAction.DEFAULT_TTS)
        radio("삼성 TTS", s.samsungTts, WasdAction.SAMSUNG_TTS, 10)
        body.put(label("지원하는 갤럭시에서는 삼성 TTS를 선택한 뒤 설치된 한국어 음성을 고를 수 있어요.", 16, MUTED), top = 10)
        if (s.samsungTts) info("한국어 음성", s.voiceLabel, top = 12, action = WasdAction.CHOOSE_VOICE)
        footer("샘플 경고 듣기", WasdAction.SAMPLE_SPEECH, "한국어 경고 예시를 들어보세요.")
    }

    private fun warning() {
        section("위험도별 휴대폰 진동")
        info("주의", "새로운 주의 경고에 짧게 한 번 진동해요.", verticalPad = 16)
        info("긴급", "긴급 단계로 올라가면 두 번 진동해요.", top = 10, verticalPad = 16)
        body.put(label("연결된 안경에도 위험도에 따른 진동을 보냅니다.", 16, MUTED), top = 10)
        footer("샘플 경고 테스트", WasdAction.SAMPLE_WARNING, "샘플에서 휴대폰의 음성과 진동을 확인해요.")
    }

    private fun destination(s: WasdUiState) {
        step("1", "목적지 말하기", "안경의 BOOT 버튼을 누른 채 말한 뒤 버튼을 놓으세요.")
        step("2", "후보 듣기", "휴대폰이 목적지 후보를 최대 3개까지 읽어요.")
        step("3", "번호로 선택하기", "버튼을 다시 누른 채\n“2번”처럼 후보 번호를 말하세요.")
        info("음성으로 다시 시도", "“다시”는 새 검색, “다시 읽어 주세요”는 후보를 다시 듣는 명령이에요.",
            tinted = true, top = 20, bordered = false)
        if (s.voiceMessage.isNotBlank()) info("목적지 안내", s.voiceMessage, top = 16, message = true)
        routeStatus(s)
        footer(note = "경로 안내를 끝내려면 ‘안내 종료’를 누르세요.")
    }

    private fun routeStatus(s: WasdUiState) {
        if (s.routeMessage.isNotBlank()) info("경로 안내", s.routeMessage, top = 16, message = true)
        if (s.routeRetry) body.put(textButton("경로 안내 다시 시도", WasdAction.RETRY_GUIDANCE))
        if (s.guidanceActive) body.put(textButton("안내 종료", WasdAction.END_GUIDANCE))
    }

    private val WasdUiState.connectionLabel get() = if (connected) "연결됨" else "연결 안 됨"

    private fun deviceSummary(s: WasdUiState, management: Boolean): View {
        val panel = stack().apply {
            pad(if (management) 18 else 16, 16, if (management) 18 else 16, 16)
            background = shape(NAVY, 20)
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (narrowSpacing) 54 else if (management) 112 else 86)
        }
        val line = row()
        panel.put(line)
        line.put(iconTile(R.drawable.wasd_wifi, 40), 40, 40)
        val name = label("WASD 선글라스", 20, WHITE, 700)
        if (management) {
            line.weighted(name, 10)
            line.put(label(s.connectionLabel, 15, ON_NAVY, 700), WRAP_CONTENT, start = 6)
            val link = row()
            link.weighted(label("안경 연결 관리", 17, ON_NAVY, 700))
            link.put(icon(R.drawable.wasd_next, ON_NAVY), 18, 18)
            panel.put(link, top = 10)
            panel.action(WasdAction.GLASSES, 20)
        } else {
            val words = stack()
            words.put(name)
            words.put(label(s.connectionLabel, 16, ON_NAVY, 500), top = 2)
            line.weighted(words, 10)
        }
        return panel
    }

    private fun product(s: WasdUiState, compact: Boolean) {
        val panel = stack().apply {
            background = shape(WHITE, 18, OUTLINE)
            clipToOutline = true
        }
        body.put(panel)
        val hero = GlassesPreview(context).apply { frame = latestFrame }
        preview = hero
        deck.flexibleImage = hero
        panel.put(hero, height = 0)
        if (compact) {
            val name = stack().apply { pad(15, 12, 15, 12) }
            name.put(label("WASD 선글라스", 20, weight = 700))
            name.put(label("장치 ID  ${s.deviceId}", 16, MUTED, 500), top = 2)
            panel.put(name)
        } else {
            val line = row().apply {
                minimumHeight = dp(if (narrowSpacing) 44 else 62)
                pad(15, 10, 15, 10)
            }
            line.weighted(label("WASD 선글라스", 20, weight = 700))
            line.put(badge(s.connectionLabel), WRAP_CONTENT, start = 6)
            panel.put(line)
        }
    }

    private fun menu(title: String, subtitle: String, resource: Int, command: WasdAction, top: Int = 0) {
        val line = row().apply {
            minimumHeight = dp(if (narrowSpacing) 58 else 86)
            pad(16, 12, 16, 12)
            background = shape(WHITE, 20, OUTLINE)
        }
        val tileSize = if (narrowSpacing) 36 else 46
        val tile = iconTile(resource, tileSize, warning = command == WasdAction.WARNING)
        line.put(tile, tileSize, tileSize)
        val words = stack()
        words.put(label(title, 20, weight = 700))
        words.put(label(subtitle, 16, MUTED, 500), top = 3)
        line.weighted(words, 14)
        line.put(icon(R.drawable.wasd_next, BLUE), 20, 20, start = 6)
        line.action(command, 20)
        body.put(line, top = top)
    }

    private fun statusRow(title: String, value: String, top: Int = 0, action: WasdAction? = null) {
        val line = row().apply {
            minimumHeight = dp(if (narrowSpacing) 50 else 71)
            background = shape(WHITE, 15, OUTLINE)
            pad(15, 12, 15, 12)
        }
        // Long diagnostic text and large system fonts can take a second line.
        if (value.length > 10 || context.resources.configuration.fontScale >= 1.4f) {
            line.orientation = LinearLayout.VERTICAL
            line.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            line.put(label(title, 18, weight = 700))
            line.put(badge(value), WRAP_CONTENT, top = 5)
        } else {
            line.weighted(label(title, 18, weight = 700))
            line.put(badge(value), WRAP_CONTENT, start = 8)
        }
        if (action != null) line.action(action, 15)
        body.put(line, top = top)
    }

    private fun badge(value: String) = label(value, 15, BLUE, 700).apply {
        background = shape(PALE, 10)
        gravity = Gravity.CENTER
        pad(10, 5, 10, 5)
    }

    private fun section(value: String, top: Int = 0) {
        body.put(label(value, 22, weight = 700).apply {
            isAccessibilityHeading = true
            pad(0, 0, 0, if (narrowSpacing) 4 else 10)
        }, top = top)
    }

    private fun info(
        title: String, description: String, tinted: Boolean = false, top: Int = 0,
        action: WasdAction? = null, verticalPad: Int = 12, bordered: Boolean = true, message: Boolean = false
    ) {
        val card = stack().apply {
            pad(15, verticalPad, 15, verticalPad)
            background = shape(if (tinted) PALE else WHITE, 15, if (bordered) OUTLINE else null)
        }
        card.put(label(title, 18, if (tinted) BLUE else INK, 700))
        val details = label(description, 16, MUTED)
        if (message) {
            details.maxLines = 2
            details.ellipsize = TextUtils.TruncateAt.END
            card.isFocusable = true
            card.setOnClickListener {
                AlertDialog.Builder(context).setTitle(title).setMessage(description)
                    .setPositiveButton("확인", null).show()
            }
        }
        card.put(details, top = 5)
        if (action != null) card.action(action, 15)
        body.put(card, top = top)
    }

    private fun radio(value: String, selected: Boolean, command: WasdAction, top: Int = 0) {
        val line = row().apply {
            minimumHeight = dp(if (narrowSpacing) 50 else 64)
            pad(17, 8, 18, 8)
            background = shape(WHITE, 15, 0xff657993.toInt())
        }
        val indicator = FrameLayout(context).apply {
            background = shape(WHITE, 20, 0xff657993.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        if (selected) {
            val dot = View(context).apply { background = shape(BLUE, 4) }
            indicator.addView(dot, FrameLayout.LayoutParams(dp(8), dp(8), Gravity.CENTER))
        }
        line.put(indicator, 20, 20)
        line.weighted(label(value, 18, weight = 700), 12)
        if (selected) line.put(label("선택됨", 15, BLUE, 700), WRAP_CONTENT, start = 6)
        line.action(command, 15, selected = selected)
        body.put(line, top = top)
    }

    private fun step(index: String, title: String, text: String) {
        val line = row().apply {
            gravity = Gravity.TOP
            minimumHeight = dp(if (narrowSpacing) 58 else 96)
            background = shape(WHITE, 16, OUTLINE)
            pad(14, 12, 14, 12)
        }
        val number = label(index, 17, BLUE, 700).apply {
            gravity = Gravity.CENTER
            background = shape(PALE, 11)
        }
        line.put(number, 34, 34)
        val words = stack()
        words.put(label(title, 18, weight = 700))
        words.put(label(text, 16, MUTED), top = 4)
        line.weighted(words, 12)
        body.put(line, top = if (index == "1") 0 else 9)
    }

    private fun footer(caption: String? = null, action: WasdAction? = null, note: String? = null) {
        foot.pad(gutter, if (narrowSpacing) 5 else 12, gutter, 0)
        if (caption != null && action != null) {
            val button = label(caption, 18, WHITE, 700).apply {
                gravity = Gravity.CENTER
                minimumHeight = dp(if (narrowSpacing) 48 else 58)
                pad(12, 10, 12, 10)
                background = shape(BLUE, 15)
                action(action, 15)
            }
            foot.put(button)
        }
        if (note != null) {
            foot.put(label(note, 16, MUTED, if (caption == null) 400 else 500), top = if (caption == null) 0 else 9)
        }
    }

    private fun textButton(value: String, command: WasdAction) = label(value, 17, BLUE, 700).apply {
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        minimumWidth = dp(48)
        pad(8, 5, 8, 5)
        action(command, 10)
    }

    private fun label(value: String, size: Int, color: Int = INK, weight: Int = 400) = TextView(context).apply {
        text = if (narrowSpacing) value.replace('\n', ' ') else value
        textSize = (if (narrowSpacing && size in 16..24) size - 1 else size).toFloat()
        setTextColor(color)
        typeface = Typeface.create(Typeface.DEFAULT, weight, false)
        includeFontPadding = false
        breakStrategy = LineBreaker.BREAK_STRATEGY_SIMPLE
        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        setLineSpacing(0f, 1.08f)
    }

    private fun stack() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }

    private fun icon(resource: Int, color: Int) = ImageView(context).apply {
        setImageResource(resource)
        setColorFilter(color)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun iconTile(resource: Int, size: Int, warning: Boolean = false) =
        icon(resource, if (warning) 0xff664700.toInt() else BLUE).apply {
            val inset = if (size <= 40) 8 else 11
            pad(inset, inset, inset, inset)
            background = shape(if (warning) 0xfffff4d3.toInt() else PALE, if (size == 40) 12 else 15)
        }

    private fun View.action(command: WasdAction, radius: Int, selected: Boolean? = null) {
        setOnClickListener { onAction(command) }
        isFocusable = true
        isScreenReaderFocusable = true
        foreground = RippleDrawable(ColorStateList.valueOf(0x301649cf),
            null, shape(WHITE, radius))
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = if (selected == null) Button::class.java.name else RadioButton::class.java.name
                if (selected != null) {
                    info.isCheckable = true
                    info.isChecked = selected
                }
            }
        }
    }

    private fun shape(color: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (border != null) setStroke(dp(1), border)
    }

    private fun LinearLayout.put(child: View, width: Int = MATCH_PARENT, height: Int = WRAP_CONTENT,
                                 top: Int = 0, start: Int = 0) {
        addView(child, LinearLayout.LayoutParams(dimension(width), dimension(height)).apply {
            topMargin = dp(spacing(top))
            marginStart = dp(start)
        })
    }

    private fun LinearLayout.weighted(child: View, start: Int = 0) {
        addView(child, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(start) })
    }

    private fun View.pad(left: Int, top: Int, right: Int, bottom: Int) =
        setPadding(dp(left), dp(spacing(top)), dp(right), dp(spacing(bottom)))
    private val gutter get() = if (narrowSpacing) 16 else 24
    private fun spacing(value: Int) = if (narrowSpacing && value > 2) (value + 1) / 2 else value
    private fun dimension(value: Int) = if (value < 0) value else dp(value)
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
}
