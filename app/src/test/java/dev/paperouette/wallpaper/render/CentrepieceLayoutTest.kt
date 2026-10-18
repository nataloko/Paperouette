package dev.paperouette.wallpaper.render

import dev.paperouette.wallpaper.model.Layer
import dev.paperouette.wallpaper.model.PaletteColors
import dev.paperouette.wallpaper.model.PreviewAssets
import dev.paperouette.wallpaper.model.Remix
import dev.paperouette.wallpaper.model.RotationDirection
import dev.paperouette.wallpaper.model.RotationSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CentrepieceLayoutTest {
    /** Where the shader draws the picture, in pixels: the middle and the width and height. */
    private data class OnScreen(val x: Float, val y: Float, val width: Float, val height: Float)

    /**
     * Replays the layer shader's mapping for the centrepiece: it is drawn through the zoomed
     * window with no mirror, and covers the square of scene units the placement names.
     */
    private fun onScreen(
        viewport: Pair<Int, Int>,
        pivot: RotationCenter,
        motion: MotionState,
        mirrored: Boolean,
        size: Float,
    ): OnScreen {
        val (width, height) = viewport
        val aspect = width.toFloat() / height
        val placement = requireNotNull(
            CentrepieceLayout.place(scene(), 1f, aspect, pivot, motion, mirrored, size),
        )
        val window = SceneCoverage.zoomed(
            SceneCoverage.window(scene(), 1f, aspect, pivot),
            motion.launcherZoom,
        )
        // Picture middle is where (v - pivot) * window + parallax = 0; the shader's v measures up.
        val middleX = pivot.x - placement.parallaxX / window.x
        val middleY = (1f - pivot.y) - placement.parallaxY / window.y
        return OnScreen(
            x = middleX * width,
            y = middleY * height,
            width = placement.side / window.x * width,
            height = placement.side / window.y * height,
        )
    }

    /** Where the shader puts the middle of the topmost layer, which is mirrored when asked. */
    private fun topLayerMiddle(
        viewport: Pair<Int, Int>,
        pivot: RotationCenter,
        motion: MotionState,
        mirrored: Boolean,
    ): Pair<Float, Float> {
        val (width, height) = viewport
        val aspect = width.toFloat() / height
        val framed = SceneCoverage.window(scene(), 1f, aspect, pivot)
        val window = SceneCoverage.zoomed(framed, motion.launcherZoom)
        val (rawX, rawY) = LayerTransform.parallax(scene().layers.last(), motion)
        val panX = rawX.coerceIn(-framed.panAllowance, framed.panAllowance)
        val panY = rawY.coerceIn(-framed.panAllowance, framed.panAllowance)
        val mirror = if (mirrored) -1f else 1f
        // (v - pivot) * window * mirror + pan = 0
        return (pivot.x - panX / (window.x * mirror)) * width to
            ((1f - pivot.y) - panY / window.y) * height
    }

    @Test
    fun theSquareIsSquareOnScreenWhereverThePivotIs() {
        for (viewport in VIEWPORTS) for (pivot in PIVOTS) {
            val shown = onScreen(viewport, pivot, MotionState(), false, 0.4f)
            assertEquals("$viewport $pivot", shown.width, shown.height, shown.width * 1e-4f)
        }
    }

    @Test
    fun itSpansTheRequestedShareOfTheShorterSideAtRest() {
        for (viewport in VIEWPORTS) for (pivot in PIVOTS) for (size in SIZES) {
            val shown = onScreen(viewport, pivot, MotionState(), false, size)
            val short = minOf(viewport.first, viewport.second)
            assertEquals("$viewport $pivot $size", size, shown.width / short, 1e-4f)
        }
    }

    @Test
    fun theLauncherZoomGrowsItWithTheArtwork() {
        for (viewport in VIEWPORTS) for (pivot in PIVOTS) for (zoom in ZOOMS) {
            val rest = onScreen(viewport, pivot, MotionState(), false, 0.5f)
            val zoomed = onScreen(viewport, pivot, MotionState(launcherZoom = zoom), false, 0.5f)
            val expected = 1f / (1f - SceneCoverage.ZOOM_DEPTH * zoom)
            assertEquals("$viewport $pivot $zoom", expected, zoomed.width / rest.width, 1e-4f)
        }
    }

    @Test
    fun itsMiddleIsTheTopLayersMiddleMirroredOrNot() {
        for (viewport in VIEWPORTS) for (pivot in PIVOTS) for (motion in MOTIONS) {
            for (mirrored in listOf(false, true)) {
                val shown = onScreen(viewport, pivot, motion, mirrored, 0.5f)
                val (x, y) = topLayerMiddle(viewport, pivot, motion, mirrored)
                val label = "$viewport $pivot $motion mirrored=$mirrored"
                assertEquals(label, x, shown.x, 1e-2f)
                assertEquals(label, y, shown.y, 1e-2f)
            }
        }
    }

    @Test
    fun theSquareIsCentredOnTheArtworkAndNeverBiggerThanTheArtwork() {
        val placement = requireNotNull(
            CentrepieceLayout.place(scene(), 1f, 0.45f, RotationCenter.Center, MotionState(), false, 5f),
        )
        assertEquals(0.5f - placement.side / 2f, placement.subsetX, 0f)
        assertEquals(placement.subsetX, placement.subsetY, 0f)
        // Clamped to the whole short side of the window.
        val framed = SceneCoverage.window(scene(), 1f, 0.45f, RotationCenter.Center)
        assertEquals(minOf(framed.x, framed.y), placement.side, 1e-6f)
    }

    @Test
    fun noUsableSizeMeansNothingIsDrawn() {
        listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY).forEach { size ->
            assertNull(
                "size $size",
                CentrepieceLayout.place(scene(), 1f, 0.45f, RotationCenter.Center, MotionState(), false, size),
            )
        }
        assertNotNull(
            CentrepieceLayout.place(scene(), 1f, 0.45f, RotationCenter.Center, MotionState(), false, 0.1f),
        )
    }

    private fun scene() = Remix(
        id = "test_scene",
        designId = "test",
        label = "Test",
        isDark = false,
        isMultilayered = true,
        type = "parallax",
        previews = PreviewAssets(thumb = "assets/artwork/test.webp"),
        layers = listOf(
            Layer(
                imageUrl = "assets/artwork/base.webp",
                type = "animated",
                parallaxScale = 0.4f,
                rotation = RotationSpec(200f, RotationDirection.CLOCKWISE),
            ),
            Layer(
                imageUrl = "assets/artwork/top.webp",
                type = "animated",
                parallaxScale = 0.9f,
                rotation = RotationSpec(100f, RotationDirection.CLOCKWISE),
            ),
        ),
        colors = PaletteColors(loadingColor = 0),
    )

    private companion object {
        val VIEWPORTS = listOf(1280 to 2856, 2856 to 1280, 1080 to 1200, 720 to 720)
        val SIZES = listOf(0.1f, 0.35f, 0.7f, 1f)
        val ZOOMS = listOf(0f, 0.25f, 0.5f, 1f)
        val PIVOTS = listOf(
            RotationCenter.Center,
            RotationCenter(0.25f, 0.75f),
            RotationCenter(0.7f, 0.5f),
            RotationCenter(0f, 0f),
            RotationCenter(1f, 0f),
            RotationCenter(0f, 1f),
            RotationCenter(1f, 1f),
        )
        val MOTIONS = listOf(
            MotionState(),
            MotionState(dragX = 0.5f, dragY = -0.3f),
            MotionState(launcherX = 1f, tiltY = 0.4f, launcherZoom = 0.5f),
            MotionState(dragX = 3f, dragY = 3f, tiltX = -2f, launcherZoom = 1f),
        )
    }
}
