package dev.paperouette.wallpaper.data

import java.io.File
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
                onStored()
                _status.value = CentrepieceStatus.Idle
            } catch (error: CancellationException) {
                _status.value = CentrepieceStatus.Idle
                throw error
            } catch (error: PictureException) {
                _status.value = CentrepieceStatus.Failed(error.message.orEmpty())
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

    private fun store(open: () -> InputStream): File {
        val raw = open().use { stream ->
            try {
                stream.readBoundedBytes(MAX_BYTES, "That picture is too large")
            } catch (error: ImportException) {
                throw PictureException(error.message.orEmpty())
            }
        }
        val png = CentrepieceNormaliser.normalise(raw)
            ?: throw PictureException("That file is not a picture Paperouette can read")
        directory.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256").digest(png)
            .joinToString("") { "%02x".format(it) }
        val target = File(directory, "$digest.png")
        val temp = File(directory, ".${UUID.randomUUID()}$TEMP_SUFFIX")
        try {
            temp.writeBytes(png)
            if (target.exists()) {
                temp.delete()
                target.setLastModified(System.currentTimeMillis())
            } else if (!temp.renameTo(target)) {
                throw PictureException("That picture could not be saved")
            }
        } finally {
            temp.delete()
        }
        pictures().filter { it != target }.forEach(File::delete)
        return target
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
        const val MAX_BYTES = 64 * 1024 * 1024
    }
}
