package com.wasd.detection

import android.content.Context
import com.chaquo.python.Kwarg
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONArray
import org.json.JSONObject

/** One instance per input stream. Called only on the analysis thread. */
internal class AnalysisPipeline(context: Context) {
    private val python = interpreter(context)
    private val module = python.getModule("object_detected_info")
    private val json = python.getModule("json")
    private val pipeline = module.callAttr("HazardPipeline",
        Kwarg("output", module.callAttr("OutputConfig", Kwarg("keep_images", "none"))))

    fun sample(): JSONObject {
        val fixture = python.getModule("examples.example_window").callAttr("example_window")
        return result(pipeline.callAttr("process_window", fixture))
    }

    fun analyze(rows: Array<FloatArray>, captureUs: Long, width: Int, height: Int, frameId: Long): JSONObject {
        // Only boxes cross the interpreter boundary. Pixels stay with the native detector.
        val packed = JSONArray()
        for (row in rows) packed.put(JSONArray(row))
        val boxes = json.callAttr("loads", packed.toString())
        return result(pipeline.callAttr("process_detections", boxes, captureUs / 1_000_000.0,
            width, height, Kwarg("frame_index", frameId)))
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
