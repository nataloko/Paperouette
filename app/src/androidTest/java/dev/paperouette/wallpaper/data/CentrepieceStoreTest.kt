package dev.paperouette.wallpaper.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** A picture goes in as anything and comes out as a square PNG, one at a time. */
@RunWith(AndroidJUnit4::class)
class CentrepieceStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var root: File
    private lateinit var scope: CoroutineScope
    private val stored = AtomicInteger()

    @Before
    fun setUp() {
        root = File(context.cacheDir, "centrepiece-test-${System.nanoTime()}").apply { mkdirs() }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        root.deleteRecursively()
    }

    private fun store() = CentrepieceStore(root, scope) { stored.incrementAndGet() }

    private fun pngs() = File(root, "centrepiece").listFiles().orEmpty().filter { it.name.endsWith(".png") }

    private fun encode(bitmap: Bitmap, format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG): ByteArray =
        ByteArrayOutputStream().also { bitmap.compress(format, 100, it) }.toByteArray()

    private fun solid(width: Int, height: Int, colour: Int) =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(colour) }

    private fun runStart(store: CentrepieceStore, bytes: ByteArray): CentrepieceStatus {
        assertTrue(store.start { ByteArrayInputStream(bytes) })
        return settle(store)
    }

    private fun settle(store: CentrepieceStore): CentrepieceStatus = runBlocking {
        withTimeout(20_000) {
            // Working is published before start returns, so the first non-working state is final.
            store.status.first { it != CentrepieceStatus.Working }
        }
    }

    private fun decode(store: CentrepieceStore): Bitmap =
        BitmapFactory.decodeFile(store.own.value!!.source.path)

    @Test
    fun anOpaquePhotographBecomesACircleInASquareNoLargerThan1024() {
        val store = store()
        assertEquals(
            CentrepieceStatus.Idle,
            runStart(store, encode(solid(3000, 2000, Color.rgb(200, 40, 40)), Bitmap.CompressFormat.JPEG)),
        )

        val result = decode(store)
        assertEquals(1024, result.width)
        assertEquals(1024, result.height)
        assertEquals(0, Color.alpha(result.getPixel(2, 2)))
        assertEquals(0, Color.alpha(result.getPixel(1021, 1021)))
        val centre = result.getPixel(512, 512)
        assertEquals(255, Color.alpha(centre))
        assertTrue(Color.red(centre) > 150 && Color.green(centre) < 100 && Color.blue(centre) < 100)
    }

    @Test
    fun aSmallOpaquePictureIsNotEnlarged() {
        val store = store()
        runStart(store, encode(solid(120, 80, Color.BLUE)))

        val result = decode(store)
        assertEquals(80, result.width)
        assertEquals(80, result.height)
        assertEquals(0, Color.alpha(result.getPixel(0, 0)))
        assertEquals(255, Color.alpha(result.getPixel(40, 40)))
    }

    @Test
    fun aTransparentPictureIsPaddedToASquareAndNotCropped() {
        val source = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply { color = Color.rgb(0, 200, 0) }
        Canvas(source).drawRect(0f, 0f, 800f, 20f, paint)
        Canvas(source).drawRect(380f, 180f, 420f, 220f, paint)
        val store = store()
        runStart(store, encode(source))

        val result = decode(store)
        assertEquals(800, result.width)
        assertEquals(800, result.height)
        assertEquals(0, Color.alpha(result.getPixel(400, 100)))
        assertEquals(0, Color.alpha(result.getPixel(400, 700)))
        // The shape sits at its original place, shifted down by the 200 pixel padding.
        assertEquals(Color.rgb(0, 200, 0), result.getPixel(400, 400))
        assertEquals(Color.rgb(0, 200, 0), result.getPixel(5, 205))
        assertEquals(Color.rgb(0, 200, 0), result.getPixel(795, 205))
        assertEquals(0, Color.alpha(result.getPixel(5, 195)))
    }

    @Test
    fun aPictureOverTheLimitFailsAndKeepsThePreviousOne() {
        val store = store()
        runStart(store, encode(solid(64, 64, Color.RED)))
        val before = store.own.value
        val files = pngs().map { it.name }

        val endless = object : InputStream() {
            var remaining = 65L * 1024 * 1024
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val n = minOf(len.toLong(), remaining).toInt()
                remaining -= n
                return n
            }
        }
        assertTrue(store.start { endless })
        val status = settle(store)

        assertTrue(status is CentrepieceStatus.Failed)
        assertTrue((status as CentrepieceStatus.Failed).reason.isNotBlank())
        assertEquals(before, store.own.value)
        assertEquals(files, pngs().map { it.name })
        assertEquals(1, stored.get())
        // The partial copy of the original is not left behind either.
        assertTrue(File(root, "centrepiece").listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    /** A copy cut short is named as if it were whole, so choosing it again must not trust the name. */
    @Test
    fun choosingTheSamePictureAgainRepairsADamagedCopy() {
        val store = store()
        val bytes = encode(solid(200, 200, Color.BLUE))
        runStart(store, bytes)
        val file = pngs().single()
        file.writeBytes(file.readBytes().copyOf(16))
        assertNull(BitmapFactory.decodeFile(file.path))

        assertEquals(CentrepieceStatus.Idle, runStart(store, bytes))

        assertEquals(file.name, pngs().single().name)
        assertNotNull(decode(store))
    }

    @Test
    fun bytesThatAreNotAPictureFailWithAReason() {
        val store = store()
        val status = runStart(store, "definitely not a picture".toByteArray())

        assertTrue(status is CentrepieceStatus.Failed)
        assertTrue((status as CentrepieceStatus.Failed).reason.isNotBlank())
        assertNull(store.own.value)
        assertTrue(pngs().isEmpty())
        assertEquals(0, stored.get())
        store.acknowledge()
        assertEquals(CentrepieceStatus.Idle, store.status.value)
    }

    @Test
    fun aSecondStartWhileOneIsRunningIsRefusedWithoutOpeningAnything() {
        val store = store()
        val release = CountDownLatch(1)
        val bytes = encode(solid(40, 40, Color.GREEN))
        val blocked = object : InputStream() {
            private val inner = ByteArrayInputStream(bytes)
            override fun read(): Int {
                release.await(10, TimeUnit.SECONDS)
                return inner.read()
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                release.await(10, TimeUnit.SECONDS)
                return inner.read(b, off, len)
            }
        }
        assertTrue(store.start { blocked })
        var opened = false
        assertFalse(store.start { opened = true; ByteArrayInputStream(bytes) })
        assertFalse(opened)

        release.countDown()
        assertEquals(CentrepieceStatus.Idle, settle(store))
        assertNotNull(store.own.value)
    }

    @Test
    fun replacingThePictureLeavesExactlyOneAndChangesItsCacheKey() {
        val store = store()
        runStart(store, encode(solid(64, 64, Color.RED)))
        val first = store.own.value!!
        runStart(store, encode(solid(64, 64, Color.BLUE)))
        val second = store.own.value!!

        assertEquals(1, pngs().size)
        assertEquals(OWN_CENTREPIECE_ID, second.id)
        assertNotEquals(first.source.cacheKey, second.source.cacheKey)
        assertEquals(2, stored.get())
    }

    @Test
    fun startingUpClearsTempFilesAndKeepsOnlyTheNewestPicture() {
        val directory = File(root, "centrepiece").apply { mkdirs() }
        val old = File(directory, "old.png").apply { writeBytes(encode(solid(8, 8, Color.RED))) }
        val newest = File(directory, "new.png").apply { writeBytes(encode(solid(8, 8, Color.BLUE))) }
        old.setLastModified(1_000)
        newest.setLastModified(2_000)
        val temp = File(directory, ".abc.tmp").apply { writeText("half") }

        val store = store()

        assertFalse(temp.exists())
        assertFalse(old.exists())
        assertTrue(newest.exists())
        assertEquals(newest.path, store.own.value!!.source.path)
    }

    @Test
    fun theStoredCallbackRunsOnceOnSuccessAndNeverOnFailure() {
        val store = store()
        runStart(store, "nope".toByteArray())
        assertEquals(0, stored.get())

        runStart(store, encode(solid(32, 32, Color.MAGENTA)))
        assertEquals(1, stored.get())
    }
}
