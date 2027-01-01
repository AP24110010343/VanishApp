package com.example.vanish.call

import kotlin.math.hypot

/** The part of the call screen, in pixels, in which your own video may be. */
data class PreviewArea(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * The outline of your own video, in pixels: four corners, each rounded off over the length of its [Corner.cut].
 *
 * Small it is a card. Large it is still held by the same edge of the screen, but one corner has moved in, so it
 * runs down to a soft tip. Both are the same four corners in other places, so every step in between is a smooth
 * shape as well, also a bit past the end, where the spring that moves it swings.
 */
class PreviewShape(val left: Float, val top: Float, val width: Float, val height: Float, val corners: List<Corner>) {
    class Corner(val x: Float, val y: Float, val cut: Float)

    val right get() = left + width
    val bottom get() = top + height

    /**
     * One rounded corner after the other, each as x and y of: where it starts, two handles, and where it ends.
     * Straight lines join them. The curve leaves and meets those lines in their own direction, so nothing is sharp.
     */
    fun curves(): List<FloatArray> = corners.indices.map { i ->
        val corner = corners[i]
        fun along(other: Corner): Pair<Float, Float> {
            val dx = other.x - corner.x
            val dy = other.y - corner.y
            val length = hypot(dx, dy).coerceAtLeast(0.01f)
            // Two corners on a short side share it, so they never overlap.
            val part = minOf(corner.cut, length * corner.cut / (corner.cut + other.cut)) / length
            return corner.x + dx * part to corner.y + dy * part
        }
        val (startX, startY) = along(corners[(i + corners.size - 1) % corners.size])
        val (endX, endY) = along(corners[(i + 1) % corners.size])
        floatArrayOf(
            startX, startY,
            startX + (corner.x - startX) * ROUND, startY + (corner.y - startY) * ROUND,
            endX + (corner.x - endX) * ROUND, endY + (corner.y - endY) * ROUND,
            endX, endY
        )
    }

    companion object {
        const val SMALL_WIDTH_DP = 112f
        const val SMALL_HEIGHT_DP = 159f
        private const val LARGEST_WIDTH_DP = 220f // for tablets
        private const val LARGE_TALL = 1.72f // height for each part of width
        private const val ROUND = 0.62f // a little fuller than a circle
        private const val MOVED_IN = 0.38f // how far down the inner side goes when large

        fun largeWidth(area: PreviewArea, density: Float): Float =
            minOf((area.right - area.left) * 0.58f, (area.bottom - area.top) / LARGE_TALL, LARGEST_WIDTH_DP * density)
                .coerceAtLeast(SMALL_WIDTH_DP * density)

        fun largeHeight(area: PreviewArea, density: Float): Float =
            minOf(largeWidth(area, density) * LARGE_TALL, area.bottom - area.top)

        /** [x] and [y] are the top left of the small card. It grows away from the edges of the screen it is closest to. */
        fun at(progress: Float, x: Float, y: Float, area: PreviewArea, density: Float): PreviewShape {
            fun mix(small: Float, large: Float) = small + (large - small) * progress
            val smallWidth = SMALL_WIDTH_DP * density
            val smallHeight = SMALL_HEIGHT_DP * density
            val isRight = isRight(x, area, density)
            val isLow = isLow(y, area, density)
            val width = mix(smallWidth, largeWidth(area, density))
            val largeHeight = largeHeight(area, density)
            val height = mix(smallHeight, largeHeight)
            val left = if (isRight) x + smallWidth - width else x
            // Halfway down the screen there is not enough room on one side only, so there it moves along a little.
            val largeTop = (if (isLow) y + smallHeight - largeHeight else y).coerceIn(area.top, area.bottom - largeHeight)
            val top = mix(y, largeTop)

            fun corner(alongX: Float, alongY: Float, smallCut: Float, largeCut: Float) = Corner(
                if (isRight) left + alongX * width else left + (1 - alongX) * width,
                if (isLow) top + (1 - alongY) * height else top + alongY * height,
                mix(smallCut, largeCut) * density
            )
            return PreviewShape(
                left, top, width, height,
                listOf(
                    corner(0f, 0f, 34f, 52f),
                    corner(1f, 0f, 34f, 46f),
                    corner(1f, 1f, 34f, 58f),
                    corner(0f, mix(1f, MOVED_IN), 34f, 66f)
                )
            )
        }

        fun isRight(x: Float, area: PreviewArea, density: Float) = x + SMALL_WIDTH_DP * density / 2 >= (area.left + area.right) / 2
        fun isLow(y: Float, area: PreviewArea, density: Float) = y + SMALL_HEIGHT_DP * density / 2 > (area.top + area.bottom) / 2
    }
}
