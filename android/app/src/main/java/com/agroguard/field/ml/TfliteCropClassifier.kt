package com.agroguard.field.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.agroguard.field.data.LocalKnowledgeRepository
import com.agroguard.field.model.TfliteLabelEntry
import com.agroguard.field.model.TfliteModelConfig
import com.agroguard.field.model.TflitePrediction
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * On-device TensorFlow Lite (LiteRT) classifier across the Top 30 Southeast Asian crops (120 classes).
 * Loads `crop_30_asia_v1.tflite` and `tflite_labels.json` from assets when present,
 * automatically adapting to FLOAT32 or UINT8 model input/output tensors.
 */
class TfliteCropClassifier(
    private val context: Context,
    private val repository: LocalKnowledgeRepository
) {
    private val labels: List<TfliteLabelEntry> by lazy { repository.getTfliteLabels() }
    val config: TfliteModelConfig by lazy { repository.getTfliteConfig() }

    @Volatile
    private var initialized = false

    @Volatile
    private var interpreter: Interpreter? = null

    private var inputWidth = 224
    private var inputHeight = 224
    private var inputDataType: DataType = DataType.FLOAT32
    private var outputDataType: DataType = DataType.FLOAT32
    private var numOutputClasses = 0
    private var outputScale = 1f
    private var outputZeroPoint = 0

    @Synchronized
    private fun ensureInitialized(): Interpreter? {
        if (initialized) return interpreter
        initialized = true

        val modelBuffer = loadModelByteBuffer(config.modelFileName) ?: return null
        return runCatching {
            val opts = Interpreter.Options().apply {
                setNumThreads(4)
            }
            val interp = Interpreter(modelBuffer, opts)
            val inTensor = interp.getInputTensor(0)
            val inShape = inTensor.shape() // Expected [1, H, W, 3]
            if (inShape.size >= 3) {
                inputHeight = inShape[1].coerceAtLeast(32)
                inputWidth = inShape[2].coerceAtLeast(32)
            } else {
                inputHeight = config.inputHeight
                inputWidth = config.inputWidth
            }
            inputDataType = inTensor.dataType()

            val outTensor = interp.getOutputTensor(0)
            val outShape = outTensor.shape() // Expected [1, numClasses]
            numOutputClasses = outShape.lastOrNull() ?: labels.size
            outputDataType = outTensor.dataType()
            if (outputDataType == DataType.UINT8 || outputDataType == DataType.INT8) {
                val q = outTensor.quantizationParams()
                outputScale = if (q.scale > 0f) q.scale else 1f / 255f
                outputZeroPoint = q.zeroPoint
            }
            interpreter = interp
            interp
        }.onFailure {
            interpreter = null
        }.getOrNull()
    }

    fun isModelLoaded(): Boolean = ensureInitialized() != null && labels.isNotEmpty()

    @Synchronized
    fun classify(roiBitmap: Bitmap, topK: Int = 6): List<TflitePrediction> {
        val interp = ensureInitialized() ?: return emptyList()
        if (labels.isEmpty() || numOutputClasses <= 0) return emptyList()

        val scaled = Bitmap.createScaledBitmap(roiBitmap, inputWidth, inputHeight, true)
        val inputBuffer = buildInputBuffer(scaled)
        if (scaled != roiBitmap) {
            scaled.recycle()
        }

        val probabilities = when (outputDataType) {
            DataType.UINT8 -> {
                val rawOut = Array(1) { ByteArray(numOutputClasses) }
                interp.run(inputBuffer, rawOut)
                val floats = FloatArray(numOutputClasses) { i ->
                    ((rawOut[0][i].toInt() and 0xFF) - outputZeroPoint) * outputScale
                }
                ensureProbabilities(floats)
            }
            DataType.INT8 -> {
                val rawOut = Array(1) { ByteArray(numOutputClasses) }
                interp.run(inputBuffer, rawOut)
                val floats = FloatArray(numOutputClasses) { i ->
                    (rawOut[0][i].toInt() - outputZeroPoint) * outputScale
                }
                ensureProbabilities(floats)
            }
            else -> {
                val rawOut = Array(1) { FloatArray(numOutputClasses) }
                interp.run(inputBuffer, rawOut)
                ensureProbabilities(rawOut[0])
            }
        }

        val limit = min(probabilities.size, labels.size)
        val predictions = ArrayList<TflitePrediction>(limit)
        for (i in 0 until limit) {
            val entry = labels[i]
            predictions.add(
                TflitePrediction(
                    index = i,
                    cropId = entry.cropId,
                    conditionId = entry.conditionId,
                    conditionName = entry.conditionName,
                    confidence = probabilities[i].coerceIn(0f, 1f)
                )
            )
        }
        return predictions
            .sortedByDescending { it.confidence }
            .take(topK)
    }

    private fun buildInputBuffer(bitmap: Bitmap): ByteBuffer {
        val pixelCount = inputWidth * inputHeight
        val pixels = IntArray(pixelCount)
        bitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)

        if (inputDataType == DataType.UINT8) {
            val buf = ByteBuffer.allocateDirect(pixelCount * 3).order(ByteOrder.nativeOrder())
            for (p in pixels) {
                buf.put(Color.red(p).toByte())
                buf.put(Color.green(p).toByte())
                buf.put(Color.blue(p).toByte())
            }
            buf.rewind()
            return buf
        }

        val buf = ByteBuffer.allocateDirect(4 * pixelCount * 3).order(ByteOrder.nativeOrder())
        when (config.normalization) {
            "minus_one_to_one" -> {
                for (p in pixels) {
                    buf.putFloat((Color.red(p) - 127.5f) / 127.5f)
                    buf.putFloat((Color.green(p) - 127.5f) / 127.5f)
                    buf.putFloat((Color.blue(p) - 127.5f) / 127.5f)
                }
            }
            "raw_255" -> {
                for (p in pixels) {
                    buf.putFloat(Color.red(p).toFloat())
                    buf.putFloat(Color.green(p).toFloat())
                    buf.putFloat(Color.blue(p).toFloat())
                }
            }
            else -> {
                // Default "zero_to_one" [0f, 1f]
                for (p in pixels) {
                    buf.putFloat(Color.red(p) / 255.0f)
                    buf.putFloat(Color.green(p) / 255.0f)
                    buf.putFloat(Color.blue(p) / 255.0f)
                }
            }
        }
        buf.rewind()
        return buf
    }

    private fun ensureProbabilities(scores: FloatArray): FloatArray {
        if (scores.isEmpty()) return scores
        var sum = 0f
        var anyNegative = false
        for (v in scores) {
            if (v < 0f) anyNegative = true
            sum += v
        }
        if (!anyNegative && sum in 0.95f..1.05f) {
            return scores
        }
        // Apply numerically stable softmax if output tensor emits raw logits
        var maxLogit = Float.NEGATIVE_INFINITY
        for (v in scores) {
            maxLogit = max(maxLogit, v)
        }
        val exps = FloatArray(scores.size)
        var expSum = 0.0
        for (i in scores.indices) {
            val e = exp((scores[i] - maxLogit).toDouble())
            exps[i] = e.toFloat()
            expSum += e
        }
        val norm = if (expSum > 0.0) expSum.toFloat() else 1f
        for (i in exps.indices) {
            exps[i] = exps[i] / norm
        }
        return exps
    }

    private fun loadModelByteBuffer(fileName: String): ByteBuffer? {
        // Prefer zero-copy memory mapping when stored uncompressed in APK assets
        runCatching {
            val afd = context.assets.openFd(fileName)
            FileInputStream(afd.fileDescriptor).use { fis ->
                val mapped: MappedByteBuffer = fis.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    afd.startOffset,
                    afd.declaredLength
                )
                return mapped
            }
        }
        // Fallback byte-stream read if APK asset was compressed or split
        return runCatching {
            context.assets.open(fileName).use { input ->
                val bytes = input.readBytes()
                ByteBuffer.allocateDirect(bytes.size)
                    .order(ByteOrder.nativeOrder())
                    .apply {
                        put(bytes)
                        rewind()
                    }
            }
        }.getOrNull()
    }

    @Synchronized
    fun close() {
        runCatching { interpreter?.close() }
        interpreter = null
        initialized = false
    }
}
