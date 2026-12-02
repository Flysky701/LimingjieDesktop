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

enum class OcrMode {
    AUTO_DETECT,
    SINGLE_LINE_DIRECT,
}

interface OcrEngine : AutoCloseable {
    /** ARGB, non-premultiplied, owned by the request; every submission completes once. */
    fun submit(width: Int, height: Int, pixels: IntArray, onResult: (String?) -> Unit)
    fun submit(width: Int, height: Int, pixels: IntArray, mode: OcrMode, onResult: (String?) -> Unit) =
        submit(width, height, pixels, onResult)
    val status: StateFlow<OcrEngineStatus>
    fun telemetry(): OcrEngineTelemetry = OcrEngineTelemetry()
    fun warmUp()
}
