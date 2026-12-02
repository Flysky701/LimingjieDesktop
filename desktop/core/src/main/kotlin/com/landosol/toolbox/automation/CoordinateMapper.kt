package com.landosol.toolbox.automation

data class ScreenPoint(val x: Float, val y: Float)

data class PixelSize(val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0) { "尺寸必须大于 0" }
    }
}

data class PixelRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    init {
        require(right > left && bottom > top) { "矩形范围无效" }
    }

    val width: Float get() = right - left
    val height: Float get() = bottom - top
    fun contains(point: ScreenPoint): Boolean = point.x >= left && point.x < right && point.y >= top && point.y < bottom
}

data class CoordinateCalibration(
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
)

data class CoordinateMapping(
    val referenceSize: PixelSize,
    val screenBounds: PixelRect,
    val viewport: PixelRect,
    val scale: Float,
    val calibration: CoordinateCalibration,
) {
    fun toScreen(referencePoint: ScreenPoint): ScreenPoint? {
        val referenceBounds = PixelRect(0f, 0f, referenceSize.width.toFloat(), referenceSize.height.toFloat())
        if (!referenceBounds.contains(referencePoint)) return null
        val screenPoint = ScreenPoint(
            x = viewport.left + referencePoint.x * scale + calibration.offsetX,
            y = viewport.top + referencePoint.y * scale + calibration.offsetY,
        )
        if (!screenBounds.contains(screenPoint)) return null
        // Touch backends round to integer pixels, so cap the trailing pixel strip before dispatch.
        return ScreenPoint(
            x = screenPoint.x.coerceAtMost(maxOf(screenBounds.left, screenBounds.right - 1f)),
            y = screenPoint.y.coerceAtMost(maxOf(screenBounds.top, screenBounds.bottom - 1f)),
        )
    }

    fun toReference(screenPoint: ScreenPoint): ScreenPoint? {
        val calibratedViewport = PixelRect(
            viewport.left + calibration.offsetX,
            viewport.top + calibration.offsetY,
            viewport.right + calibration.offsetX,
            viewport.bottom + calibration.offsetY,
        )
        if (!screenBounds.contains(screenPoint) || !calibratedViewport.contains(screenPoint)) return null
        return ScreenPoint(
            x = ((screenPoint.x - calibratedViewport.left) / scale).coerceAtMost(referenceSize.width - 1f),
            y = ((screenPoint.y - calibratedViewport.top) / scale).coerceAtMost(referenceSize.height - 1f),
        )
    }
}

class CoordinateMapper(
    private val referenceSize: PixelSize = PixelSize(1920, 1080),
) {
    fun createMapping(
        screenBounds: PixelRect,
        calibration: CoordinateCalibration = CoordinateCalibration(),
    ): CoordinateMapping {
        val scale = minOf(
            screenBounds.width / referenceSize.width,
            screenBounds.height / referenceSize.height,
        )
        val viewportWidth = referenceSize.width * scale
        val viewportHeight = referenceSize.height * scale
        val viewport = PixelRect(
            left = screenBounds.left + (screenBounds.width - viewportWidth) / 2f,
            top = screenBounds.top + (screenBounds.height - viewportHeight) / 2f,
            right = screenBounds.left + (screenBounds.width + viewportWidth) / 2f,
            bottom = screenBounds.top + (screenBounds.height + viewportHeight) / 2f,
        )
        return CoordinateMapping(referenceSize, screenBounds, viewport, scale, calibration)
    }
}

