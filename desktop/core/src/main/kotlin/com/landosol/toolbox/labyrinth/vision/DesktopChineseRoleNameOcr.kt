package com.landosol.toolbox.labyrinth.vision
import com.landosol.toolbox.vision.NativeBitmap
import com.landosol.toolbox.desktop.shared.readSeriesColumn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import com.landosol.toolbox.desktop.shared.DesktopBindings
import com.landosol.toolbox.desktop.shared.OcrRecognizedBox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

internal object DesktopChineseRoleNameOcr {
    private val callbacks = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val wakeupGeneration = AtomicLong(0L)
    @Volatile
    private var wakeupListener: (() -> Unit)? = null

    /** Installs a session-scoped OCR wakeup; returns its token for [clearWakeup]. */
    @Synchronized
    internal fun installWakeup(listener: (() -> Unit)?): Long {
        val next = wakeupGeneration.incrementAndGet()
        wakeupListener = listener
        return next
    }

    /** Clears the wakeup only if [token] is still active, advancing the generation to block late callbacks. */
    @Synchronized
    internal fun clearWakeup(token: Long) {
        if (wakeupGeneration.get() == token) {
            wakeupGeneration.incrementAndGet()
            wakeupListener = null
        }
    }

    private fun captureWakeup(): Pair<Long, (() -> Unit)?> = wakeupGeneration.get() to wakeupListener

    private fun fireWakeup(captured: Pair<Long, (() -> Unit)?>) {
        val (token, listener) = captured
        if (listener != null && wakeupGeneration.get() == token) {
            listener.invoke()
        }
    }

    fun readSeriesAsync(bitmap: NativeBitmap, callback: (String?) -> Unit) {
        val image = bitmap.copyToPixelImage()
        val ocr = DesktopBindings.services.ocr
        val wakeup = captureWakeup()
        callbacks.launch {
            var result: String? = null
            try {
                result = withContext(Dispatchers.Default) { readSeriesColumn(image, ocr) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Complete the scheduler ticket with an unconfirmed read.
            } finally {
                callback(result)
                fireWakeup(wakeup)
            }
        }
    }

    fun readAsync(bitmap: NativeBitmap, callback: (String?) -> Unit) {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val wakeup = captureWakeup()
        DesktopBindings.services.ocr.submit(bitmap.width, bitmap.height, pixels) { result ->
            callbacks.launch {
                callback(result?.trim())
                fireWakeup(wakeup)
            }
        }
    }

    fun readSingleLineAsync(bitmap: NativeBitmap, callback: (String?) -> Unit) {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val wakeup = captureWakeup()
        DesktopBindings.services.ocr.submitDirectLine(bitmap.width, bitmap.height, pixels) { result ->
            callbacks.launch {
                callback(result?.trim())
                fireWakeup(wakeup)
            }
        }
    }

    fun readBoxesAsync(bitmap: NativeBitmap, callback: (List<OcrRecognizedBox>?) -> Unit) {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val wakeup = captureWakeup()
        DesktopBindings.services.ocr.submitBoxes(bitmap.width, bitmap.height, pixels) { result ->
            callbacks.launch {
                callback(result)
                fireWakeup(wakeup)
            }
        }
    }
}
