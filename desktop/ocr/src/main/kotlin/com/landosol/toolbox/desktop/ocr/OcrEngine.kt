package com.landosol.toolbox.desktop.ocr
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.coroutines.flow.StateFlow

@Serializable
sealed interface OcrEngineStatus {
    @Serializable
    @SerialName("NotLoaded")
    data object NotLoaded : OcrEngineStatus
    @Serializable
    @SerialName("Loading")
    data object Loading : OcrEngineStatus
    @Serializable
    @SerialName("Ready")
    data object Ready : OcrEngineStatus
    @Serializable
    @SerialName("Failed")
    data class Failed(val reason: String) : OcrEngineStatus
}
@Serializable
data class OcrEngineTelemetry(
    val submitted: Long = 0L,
    val queueDrops: Long = 0L,
    val nullFailures: Long = 0L,
    val consecutiveFailures: Int = 0,
)

@Serializable
data class OcrTextBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val text: String,
    val confidence: Float,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

enum class OcrMode {
    AUTO_DETECT,
    SINGLE_LINE_DIRECT,
}

interface OcrEngine : AutoCloseable {
    /** ARGB, non-premultiplied, owned by the request; every submission completes once. */
    fun submit(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit)
    fun submit(width: Int, height: Int, pixels: IntArray, mode: OcrMode, onResult: (String?) -> Unit) =
        submit(width, height, pixels, onResult)
    fun submitBoxes(width: Int, height: Int, pixels: IntArray, onResult: (List<OcrTextBox>?) -> Unit) {
        submit(width, height, pixels, OcrMode.AUTO_DETECT) { text ->
            onResult(text?.let { emptyList() })
        }
    }
    val status: StateFlow<OcrEngineStatus>
    fun telemetry(): OcrEngineTelemetry = OcrEngineTelemetry()
    fun warmUp()
}
