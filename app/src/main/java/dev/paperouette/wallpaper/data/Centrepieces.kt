package dev.paperouette.wallpaper.data

import android.content.Context
import dev.paperouette.wallpaper.model.CentrepieceManifest
import dev.paperouette.wallpaper.render.CentrepieceFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json

/** A round picture that can be held at the centre of rotation. */
data class Centrepiece(val id: String, val label: String, val source: ImageSource)

/** The id under which the user's own picture is stored in the setting. Never a bundled id. */
const val OWN_CENTREPIECE_ID = "own"

/**
 * The centrepiece the settings call for, or null when it is off or there is nothing to draw.
 *
 * Anything that names no picture — an empty id, an unknown one, or [OWN_CENTREPIECE_ID] when the
 * user has no picture of their own — falls back to the first bundled one, so a fresh install and
 * a removed picture both still show something sensible once the setting is on.
 */
fun resolveCentrepiece(
    settings: PaperouetteSettings,
    bundled: List<Centrepiece>,
    own: Centrepiece?,
): Centrepiece? {
    if (!settings.centrepieceEnabled) return null
    if (settings.centrepieceId == OWN_CENTREPIECE_ID && own != null) return own
    return bundled.firstOrNull { it.id == settings.centrepieceId } ?: bundled.firstOrNull()
}

/** What both render hosts hand the renderer, so the two cannot disagree about the same settings. */
fun centrepieceFrame(
    settings: PaperouetteSettings,
    bundled: List<Centrepiece>,
    own: Centrepiece?,
): CentrepieceFrame? = resolveCentrepiece(settings, bundled, own)?.let {
    CentrepieceFrame(it.source, settings.centrepieceSize, settings.centrepieceTurn)
}

/**
 * The bundled centrepieces, and the user's own picture.
 *
 * [own] is a flow so the picture can come and go while the app is running; it is empty until the
 * user has chosen one.
 */
class CentrepieceRepository(
    context: Context,
    val own: StateFlow<Centrepiece?> = MutableStateFlow<Centrepiece?>(null).asStateFlow(),
) {
    private val assets = context.applicationContext.assets

    val bundled: List<Centrepiece> by lazy {
        val manifest = assets.open(MANIFEST_PATH).bufferedReader().use { reader ->
            JSON.decodeFromString<CentrepieceManifest>(reader.readText())
        }
        parseBundled(manifest)
    }

    companion object {
        private const val MANIFEST_PATH = "catalog/centrepieces.json"
        private const val ASSET_PREFIX = "assets/centrepieces/"
        private val JSON = Json { ignoreUnknownKeys = true }

        /** Fails loudly, like the bundled catalogue: a malformed manifest is a broken build. */
        fun parseBundled(manifest: CentrepieceManifest): List<Centrepiece> {
            val entries = manifest.centrepieces
            check(entries.isNotEmpty()) { "The centrepiece manifest is empty" }
            check(entries.map { it.id }.toSet().size == entries.size) {
                "The centrepiece manifest repeats an id"
            }
            return entries.map { entry ->
                check(entry.id.isNotEmpty() && ':' !in entry.id && entry.id != OWN_CENTREPIECE_ID) {
                    "Unusable centrepiece id: ${entry.id}"
                }
                check(entry.imageUrl.startsWith(ASSET_PREFIX) && ".." !in entry.imageUrl) {
                    "Centrepiece ${entry.id} is outside $ASSET_PREFIX: ${entry.imageUrl}"
                }
                Centrepiece(
                    id = entry.id,
                    label = entry.label,
                    source = ImageSource(
                        ImageSource.Kind.BUNDLED,
                        entry.imageUrl.removePrefix(ArtworkPaths.BUNDLED_PREFIX),
                    ),
                )
            }
        }
    }
}
