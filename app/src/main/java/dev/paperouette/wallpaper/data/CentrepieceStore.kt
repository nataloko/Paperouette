package dev.paperouette.wallpaper.data

import android.graphics.ImageDecoder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

sealed interface CentrepieceStatus {
    data object Idle : CentrepieceStatus
    data object Working : CentrepieceStatus

    /** [reason] is a short sentence for the person who chose the picture. */
    data class Failed(val reason: String) : CentrepieceStatus
}

/**
 * The user's own centrepiece: one normalised PNG in `<root>/centrepiece/`, named by its digest.
 *
 * The directory is the truth, as with [ImportStore] — there is no index. It sits beside `imports/`
 * rather than under it because [ImportStore.sweep] deletes anything there without a manifest. The
 * copy runs on the application scope so choosing a picture and leaving the screen does not lose
 * it, and a failure leaves the previous picture where it was.
 *
 * The first scan runs in the constructor, so the wallpaper never starts on a bundled picture while
 * a stored one is a moment away.
 */
class CentrepieceStore(
    root: File,
    private val scope: CoroutineScope,
    private val onStored: suspend () -> Unit,
) {
    private val directory = File(root, DIRECTORY)
    private val running = Mutex()
    private val _own = MutableStateFlow<Centrepiece?>(null)
    private val _status = MutableStateFlow<CentrepieceStatus>(CentrepieceStatus.Idle)

    val own: StateFlow<Centrepiece?> = _own.asStateFlow()
    val status: StateFlow<CentrepieceStatus> = _status.asStateFlow()

    init {
        directory.mkdirs()
        // Temp files are an interrupted copy; more than one picture is a crash between the rename
        // and the delete. Either way the newest picture is the one that was meant to stay.
        directory.listFiles().orEmpty().filter { it.name.endsWith(TEMP_SUFFIX) }.forEach(File::delete)
        val newest = pictures().maxByOrNull { it.lastModified() }
        pictures().filter { it != newest }.forEach(File::delete)
        _own.value = newest?.let(::centrepieceOf)
    }

    /**
     * Starts reading [open] if nothing else is being read; false, without calling [open], if so.
     * The stream is opened and closed on the IO dispatcher.
     */
    fun start(open: () -> InputStream): Boolean {
        if (!running.tryLock()) return false
        _status.value = CentrepieceStatus.Working
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) { store(open) }
                _own.value = centrepieceOf(file)
                // Only once the new picture is published, so nothing is sent looking for a file
                // that has already gone; a crash before this is what the constructor's sweep is for.
                withContext(Dispatchers.IO) { pictures().filter { it != file }.forEach(File::delete) }
                onStored()
                _status.value = CentrepieceStatus.Idle
            } catch (error: CancellationException) {
                _status.value = CentrepieceStatus.Idle
                throw error
            } catch (error: PictureException) {
                _status.value = CentrepieceStatus.Failed(error.message.orEmpty())
            } catch (_: OutOfMemoryError) {
                // Caught here rather than left to the application scope, which would take the
                // wallpaper down with the app.
                _status.value = CentrepieceStatus.Failed("That picture is too large to use")
            } catch (_: Exception) {
                _status.value = CentrepieceStatus.Failed("That picture could not be read")
            } finally {
                running.unlock()
            }
        }
        return true
    }

    /** Clears a failure once it has been shown. */
    fun acknowledge() {
        if (_status.value is CentrepieceStatus.Failed) _status.value = CentrepieceStatus.Idle
    }

    /**
     * Copies, normalises and stores the picture, returning its file. The previous picture is left
     * in place; the caller removes it once this one is published.
     *
     * The original goes to disk before it is decoded rather than into memory, so a large one never
     * exists as a single array: the decoder reads from the file and is bounded to the size it is
     * decoding to.
     */
    private fun store(open: () -> InputStream): File {
        directory.mkdirs()
        val original = File(directory, ".${UUID.randomUUID()}$TEMP_SUFFIX")
        val temp = File(directory, ".${UUID.randomUUID()}$TEMP_SUFFIX")
        try {
            open().use { stream -> stream.copyBounded(original) }
            val png = CentrepieceNormaliser.normalise(ImageDecoder.createSource(original))
                ?: throw PictureException("That file is not a picture Paperouette can read")
            val digest = MessageDigest.getInstance("SHA-256").digest(png)
                .joinToString("") { "%02x".format(it) }
            val target = File(directory, "$digest.png")
            try {
                // Synced before the rename, so a power cut cannot leave a short file under a name
                // that claims to be complete. The rename replaces any file already there, which
                // also repairs a damaged copy of the same picture chosen again.
                FileOutputStream(temp).use { output ->
                    output.write(png)
                    output.fd.sync()
                }
            } catch (_: IOException) {
                throw PictureException("That picture could not be saved")
            }
            if (!temp.renameTo(target)) throw PictureException("That picture could not be saved")
            return target
        } finally {
            original.delete()
            temp.delete()
        }
    }

    /** Copies at most [MAX_BYTES] into [file], telling a failure to save apart from one to read. */
    private fun InputStream.copyBounded(file: File) {
        val output = try {
            FileOutputStream(file)
        } catch (_: IOException) {
            throw PictureException("That picture could not be saved")
        }
        output.use {
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            var total = 0L
            while (true) {
                val read = read(buffer)
                if (read <= 0) break
                total += read
                if (total > MAX_BYTES) throw PictureException("That picture is too large")
                try {
                    output.write(buffer, 0, read)
                } catch (_: IOException) {
                    throw PictureException("That picture could not be saved")
                }
            }
        }
    }

    private fun pictures(): List<File> =
        directory.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".png") }

    private fun centrepieceOf(file: File) = Centrepiece(
        id = OWN_CENTREPIECE_ID,
        label = "Your picture",
        source = ImageSource(ImageSource.Kind.IMPORTED, file.path),
    )

    private class PictureException(message: String) : Exception(message)

    private companion object {
        const val DIRECTORY = "centrepiece"
        const val TEMP_SUFFIX = ".tmp"
        const val MAX_BYTES = 64L * 1024 * 1024
        const val COPY_BUFFER_BYTES = 64 * 1024
    }
}
