package com.dls.autopilot.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

data class YoloDetection(
    val classId: Int, // 0=ball, 1=ally, 2=opponent, 3=gk
    val confidence: Float,
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float
)

/**
 * Lightweight TensorFlow Lite YOLOv8-nano detector for DLS entities.
 * Loads assets/dls_yolov8n_int8.tflite when bundled; otherwise signals isReady = false
 * so VisionAnalyzer seamlessly falls back to Mini-Radar + HSV Grid + ML Kit OCR fusion.
 */
class YoloObjectDetector(context: Context) {

    companion object {
        private const val MODEL_FILE = "dls_yolov8n_int8.tflite"
        private const val INPUT_SIZE = 320
        private const val CONF_THRESHOLD = 0.42f
        private const val IOU_THRESHOLD = 0.45f
    }

    private var interpreter: Interpreter? = null
    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(4 * INPUT_SIZE * INPUT_SIZE * 3).order(ByteOrder.nativeOrder())

    val isReady: Boolean
        get() = interpreter != null

    init {
        try {
            val afd = context.assets.openFd(MODEL_FILE)
            val fis = FileInputStream(afd.fileDescriptor)
            val mapped = fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
            val opts = Interpreter.Options().apply { setNumThreads(2) }
            interpreter = Interpreter(mapped, opts)
            fis.close()
        } catch (_: Exception) {
            // Optional model asset not bundled yet; hybrid Mini-Radar + HSV + OCR runs safely
            interpreter = null
        }
    }

    fun detect(bitmap: Bitmap): List<YoloDetection> {
        val tflite = interpreter ?: return emptyList()
        val resized = Bitmap.createScaledBitmap(bitmap, INPUT_SIZE, INPUT_SIZE, true)
        inputBuffer.rewind()

        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        resized.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        if (resized != bitmap) resized.recycle()

        for (px in pixels) {
            inputBuffer.putFloat(Color.red(px) / 255.0f)
            inputBuffer.putFloat(Color.green(px) / 255.0f)
            inputBuffer.putFloat(Color.blue(px) / 255.0f)
        }

        // Standard YOLOv8 output tensor [1, 8, 2100] (4 box + 4 classes for 320x320 input)
        val outShape = tflite.getOutputTensor(0).shape()
        val channels = outShape[1]
        val anchors = outShape[2]
        val output = Array(1) { Array(channels) { FloatArray(anchors) } }

        tflite.run(inputBuffer, output)

        val raw = mutableListOf<YoloDetection>()
        val numClasses = (channels - 4).coerceAtLeast(1)
        for (a in 0 until anchors) {
            var bestClass = 0
            var bestScore = 0f
            for (c in 0 until numClasses) {
                val score = output[0][4 + c][a]
                if (score > bestScore) {
                    bestScore = score
                    bestClass = c
                }
            }
            if (bestScore >= CONF_THRESHOLD) {
                val cx = (output[0][0][a] / INPUT_SIZE).coerceIn(0f, 1f)
                val cy = (output[0][1][a] / INPUT_SIZE).coerceIn(0f, 1f)
                val bw = (output[0][2][a] / INPUT_SIZE).coerceIn(0f, 1f)
                val bh = (output[0][3][a] / INPUT_SIZE).coerceIn(0f, 1f)
                raw.add(YoloDetection(bestClass, bestScore, cx, cy, bw, bh))
            }
        }
        return applyNms(raw)
    }

    private fun applyNms(boxes: List<YoloDetection>): List<YoloDetection> {
        val sorted = boxes.sortedByDescending { it.confidence }.toMutableList()
        val kept = mutableListOf<YoloDetection>()
        while (sorted.isNotEmpty()) {
            val head = sorted.removeAt(0)
            kept.add(head)
            sorted.removeAll { iou(head, it) > IOU_THRESHOLD && it.classId == head.classId }
        }
        return kept
    }

    private fun iou(a: YoloDetection, b: YoloDetection): Float {
        val aL = a.centerX - a.width / 2f
        val aR = a.centerX + a.width / 2f
        val aT = a.centerY - a.height / 2f
        val aB = a.centerY + a.height / 2f

        val bL = b.centerX - b.width / 2f
        val bR = b.centerX + b.width / 2f
        val bT = b.centerY - b.height / 2f
        val bB = b.centerY + b.height / 2f

        val interW = max(0f, min(aR, bR) - max(aL, bL))
        val interH = max(0f, min(aB, bB) - max(aT, bT))
        val inter = interW * interH
        val union = a.width * a.height + b.width * b.height - inter
        return if (union > 0f) inter / union else 0f
    }

    fun close() {
        interpreter?.close()
        interpreter = null
    }
}
