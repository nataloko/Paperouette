package dev.paperouette.wallpaper.data

import android.content.Context
import android.graphics.ImageDecoder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** Needs the generated centrepiece images in the tree, like the other bundled-artwork tests. */
@RunWith(AndroidJUnit4::class)
class CentrepieceRepositoryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun theBundledListHasTheObjectsThenTheMascotsInOrder() {
        val bundled = CentrepieceRepository(context).bundled
        assertEquals(
            listOf(
                "brass_hub", "pearl", "moon", "gas_giant", "sun", "glass_marble",
                "unicorn", "fox", "owl", "robot", "cat", "panda", "penguin", "dragon",
                "cow", "bicycle", "butterfly", "wolf", "chicken",
            ),
            bundled.map { it.id },
        )
        assertNull(CentrepieceRepository(context).own.value)
    }

    @Test
    fun everyBundledPictureDecodes() {
        CentrepieceRepository(context).bundled.forEach { piece ->
            val bitmap = ImageDecoder.decodeBitmap(piece.source.decoderSource(context))
            assertNotNull(piece.id, bitmap)
        }
    }
}
