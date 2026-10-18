package dev.paperouette.wallpaper.data

import dev.paperouette.wallpaper.model.CentrepieceEntry
import dev.paperouette.wallpaper.model.CentrepieceManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import dev.paperouette.wallpaper.render.CentrepieceTurn
import org.junit.Test

class CentrepiecesTest {
    private fun piece(id: String) =
        Centrepiece(id, id, ImageSource(ImageSource.Kind.BUNDLED, "centrepieces/$id.webp"))

    private val bundled = listOf(piece("brass_hub"), piece("pearl"))
    private val own = piece(OWN_CENTREPIECE_ID)
    private val on = PaperouetteSettings(centrepieceEnabled = true)

    @Test
    fun aDisabledCentrepieceResolvesToNothing() {
        val settings = on.copy(centrepieceEnabled = false, centrepieceId = "pearl")
        assertNull(resolveCentrepiece(settings, bundled, own))
        assertNull(centrepieceFrame(settings, bundled, own))
    }

    @Test
    fun theOwnPictureIsUsedWhenThereIsOne() {
        assertSame(own, resolveCentrepiece(on.copy(centrepieceId = OWN_CENTREPIECE_ID), bundled, own))
    }

    @Test
    fun aBundledIdResolvesToThatPicture() {
        assertSame(bundled[1], resolveCentrepiece(on.copy(centrepieceId = "pearl"), bundled, own))
    }

    @Test
    fun anythingElseFallsBackToTheFirstBundledPicture() {
        listOf("", "gone", OWN_CENTREPIECE_ID).forEach { id ->
            val ownAbsent = resolveCentrepiece(on.copy(centrepieceId = id), bundled, null)
            assertSame(bundled[0], ownAbsent)
        }
        assertSame(bundled[0], resolveCentrepiece(on.copy(centrepieceId = "gone"), bundled, own))
    }

    @Test
    fun withNothingBundledThereIsNothingToDraw() {
        assertNull(resolveCentrepiece(on, emptyList(), null))
        assertNull(centrepieceFrame(on, emptyList(), null))
    }

    @Test
    fun theFrameCarriesTheResolvedSourceAndTheSettingsSize() {
        val frame = centrepieceFrame(on.copy(centrepieceId = "pearl", centrepieceSize = 0.4f), bundled, null)!!
        assertEquals(bundled[1].source, frame.source)
        assertEquals(0.4f, frame.size, 0f)
    }

    @Test
    fun theFrameCarriesTheTurn() {
        assertEquals(CentrepieceTurn.STILL, centrepieceFrame(on, bundled, null)!!.turn)
        CentrepieceTurn.entries.forEach { turn ->
            assertEquals(turn, centrepieceFrame(on.copy(centrepieceTurn = turn), bundled, null)!!.turn)
        }
    }

    private fun entry(id: String, url: String = "assets/centrepieces/$id.webp") =
        CentrepieceEntry(id, id, url, "0".repeat(64), 1)

    @Test
    fun theBundledManifestMapsToAssetSourcesInOrder() {
        val parsed = CentrepieceRepository.parseBundled(
            CentrepieceManifest(listOf(entry("a"), entry("b"))),
        )
        assertEquals(listOf("a", "b"), parsed.map { it.id })
        assertEquals(ImageSource(ImageSource.Kind.BUNDLED, "centrepieces/a.webp"), parsed[0].source)
    }

    @Test
    fun aMalformedBundledManifestFailsLoudly() {
        listOf(
            CentrepieceManifest(emptyList()),
            CentrepieceManifest(listOf(entry("a"), entry("a"))),
            CentrepieceManifest(listOf(entry("a", "assets/artwork/a.webp"))),
            CentrepieceManifest(listOf(entry("a", "assets/centrepieces/../a.webp"))),
            CentrepieceManifest(listOf(entry(OWN_CENTREPIECE_ID))),
            CentrepieceManifest(listOf(entry("x:y"))),
        ).forEach { manifest ->
            assertThrows(IllegalStateException::class.java) {
                CentrepieceRepository.parseBundled(manifest)
            }
        }
    }
}
