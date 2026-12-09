package app.qitou.bridge

import kotlin.math.roundToInt

internal fun isPortraitPreviewSource(width: Int, height: Int): Boolean =
    width > 0 && height > width

/** Insets are supplied by the preview card, outside the TextureView. */
internal fun projectionPreviewHeight(
    contentWidth: Int,
    windowHeight: Int,
    paddingHeight: Int,
    compactHeight: Int,
    sourceWidth: Int,
    sourceHeight: Int,
): Int {
    if (contentWidth <= 0 || windowHeight <= 0 ||
        !isPortraitPreviewSource(sourceWidth, sourceHeight)
    ) return compactHeight
    val fittedHeight = (contentWidth.toDouble() * sourceHeight / sourceWidth).roundToInt()
    val maxHeight = windowHeight * 3 / 4
    return minOf(fittedHeight.toLong() + paddingHeight, maxHeight.toLong())
        .coerceAtLeast(compactHeight.toLong()).toInt()
}

/** Aspect-fit viewport in GL coordinates, centred with the same integer rounding as touch. */
internal fun phonePreviewViewport(width: Int, height: Int, sourceAspect: Float): ViewportRect {
    val drawWidth: Int
    val drawHeight: Int
    if (sourceAspect < width.toFloat() / height) {
        drawWidth = (height * sourceAspect).roundToInt().coerceIn(1, width)
        drawHeight = height
    } else {
        drawWidth = width
        drawHeight = (width / sourceAspect).roundToInt().coerceIn(1, height)
    }
    return ViewportRect((width - drawWidth) / 2, (height - drawHeight) / 2, drawWidth, drawHeight)
}

internal fun mapPhonePreviewPoint(
    x: Float,
    y: Float,
    viewWidth: Int,
    viewHeight: Int,
    sourceWidth: Int,
    sourceHeight: Int,
): Pair<Int, Int>? {
    if (viewWidth <= 0 || viewHeight <= 0 || sourceWidth <= 0 || sourceHeight <= 0) return null
    val rect = phonePreviewViewport(viewWidth, viewHeight, sourceWidth.toFloat() / sourceHeight)
    val localX = x - rect.x
    // MotionEvent has its origin at the top, EGL at the bottom.
    val localY = y - (viewHeight - rect.y - rect.height)
    if (localX !in 0f..<rect.width.toFloat() || localY !in 0f..<rect.height.toFloat()) return null
    return (localX * sourceWidth / rect.width).toInt().coerceIn(0, sourceWidth - 1) to
        (localY * sourceHeight / rect.height).toInt().coerceIn(0, sourceHeight - 1)
}
