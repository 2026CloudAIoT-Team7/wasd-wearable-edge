package com.wasd.detection

import android.content.Context
import android.util.Log
import com.chaquo.python.Kwarg
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject

internal data class RiskFeedback(
    val level: Int,
    val name: String,
    val sentence: String?,
    val trackId: String?,
    val hazardType: String,
    val activeTrackIds: Set<String>,
    val criticalCooldownMs: Long,
)

internal data class FrameAnalysis(val tracking: JSONObject, val feedback: RiskFeedback?, val riskError: String?)

/** One instance per input stream. Called only on the analysis thread. */
internal class AnalysisPipeline(context: Context) {
    private val python = interpreter(context)
    private val module = python.getModule("object_detected_info")
    private val json = python.getModule("json")
    private val pipeline = module.callAttr("HazardPipeline",
        Kwarg("output", module.callAttr("OutputConfig", Kwarg("keep_images", "none"))))
    private val riskEvaluator by lazy { python.getModule("android_risk").callAttr("AndroidRiskEvaluator") }
    private var previousRiskError: String? = null

    fun sample(): JSONObject = result(processSample())

    fun sampleWithRisk(): FrameAnalysis = withRisk(processSample())

    fun analyze(rows: Array<FloatArray>, captureUs: Long, width: Int, height: Int, frameId: Long): JSONObject =
        result(processDetections(rows, captureUs, width, height, frameId))

    fun analyzeWithRisk(rows: Array<FloatArray>, captureUs: Long, width: Int, height: Int, frameId: Long): FrameAnalysis =
        withRisk(processDetections(rows, captureUs, width, height, frameId))

    private fun processSample(): PyObject {
        val fixture = python.getModule("examples.example_window").callAttr("example_window")
        return pipeline.callAttr("process_window", fixture)
    }

    private fun processDetections(rows: Array<FloatArray>, captureUs: Long, width: Int, height: Int, frameId: Long): PyObject {
        // Only boxes cross the interpreter boundary. Pixels stay with the native detector.
        val packed = JSONArray()
        for (row in rows) packed.put(JSONArray(row))
        val boxes = json.callAttr("loads", packed.toString())
        return pipeline.callAttr("process_detections", boxes, captureUs / 1_000_000.0,
            width, height, Kwarg("frame_index", frameId))
    }

    private fun withRisk(output: PyObject): FrameAnalysis {
        val tracking = result(output)
        return try {
            val risk = JSONObject(riskEvaluator.callAttr("evaluate_json", output).toString())
            val activeTracks = risk.getJSONArray("active_track_ids")
            val feedback = RiskFeedback(
                risk.getInt("level"),
                risk.getString("name"),
                if (risk.isNull("sentence")) null else risk.getString("sentence"),
                if (risk.isNull("track_id")) null else risk.getString("track_id"),
                risk.getString("hazard_type"),
                (0 until activeTracks.length()).mapTo(mutableSetOf(), activeTracks::getString),
                risk.getLong("critical_cooldown_ms"),
            )
            previousRiskError = null
            FrameAnalysis(tracking, feedback, null)
        } catch (failure: Exception) {
            val message = failure.localizedMessage?.lineSequence()?.firstOrNull()?.take(200)
                ?: failure.javaClass.simpleName
            if (message != previousRiskError) {
                Log.w("AnalysisPipeline", "위험도 평가 실패 · $message", failure)
                previousRiskError = message
            }
            FrameAnalysis(tracking, null, message)
        }
    }

    private fun result(output: PyObject): JSONObject {
        val data = module.callAttr("to_jsonable", output)
        val document = JSONObject(json.callAttr("dumps", data, Kwarg("allow_nan", false)).toString())
        check(document.getBoolean("success")) { "Python 분석이 실패했습니다." }
        return document
    }

    companion object {
        @Synchronized
        private fun interpreter(context: Context): Python {
            if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
            return Python.getInstance()
        }
    }
}
