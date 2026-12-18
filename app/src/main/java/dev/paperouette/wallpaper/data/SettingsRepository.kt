package dev.paperouette.wallpaper.data

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.paperouette.wallpaper.model.Remix
import dev.paperouette.wallpaper.render.CentrepieceTurn
import dev.paperouette.wallpaper.render.DEFAULT_ANIMATION_SPEED
import dev.paperouette.wallpaper.render.MAX_ANIMATION_SPEED
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

@Serializable
data class PaperouetteSettings(
    val automaticDarkVariants: Boolean = true,
    val tiltEnabled: Boolean = true,
    val flickEnabled: Boolean = true,
    /** Whether the artwork closes in and darkens as the launcher zooms away to its app drawer. */
    val launcherZoomEnabled: Boolean = true,
    /**
     * Holds the artwork completely still: no catalogued animation, no tilt, flick, nudge or drag,
     * and no pan or zoom from the launcher.
     *
     * It overrides the individual motion settings rather than clearing them, so turning it off
     * gives back whatever was set before. Filters are left alone — dim, greyscale and blur are
     * appearance the user dialled in deliberately, not motion.
     *
     * The point is not only stillness. With nothing moving and the animation stopped, the render
     * host asks for no frames at all, so a still wallpaper costs nothing at rest.
     */
    val stillArtwork: Boolean = false,
    val pauseOnBatterySaver: Boolean = true,
    val spinSensitivity: Float = 1f,
    val tiltSensitivity: Float = 1f,
    val flickSensitivity: Float = 1f,
    val touchInertiaSeconds: Float = 2f,
    val tapToSpin: Boolean = false,
    val dim: Float = 0f,
    val grayscale: Float = 0f,
    val blur: Float = 0f,
    /** Where the scene turns, in scene units; (0.5, 0.5) is the middle of the artwork. */
    val rotationCenterX: Float = 0.5f,
    val rotationCenterY: Float = 0.5f,
    /** Reflects the artwork left to right, which turns a spiral's arms the other way. */
    val mirrored: Boolean = false,
    /** Runs the scene's own animation backwards, leaving the artwork and your own spin alone. */
    val rotationReversed: Boolean = false,
    /** Whether a round picture is held at the centre of rotation, on top of the artwork. */
    val centrepieceEnabled: Boolean = false,
    /** Which picture: a bundled id, or [OWN_CENTREPIECE_ID]; anything unknown resolves to the first. */
    val centrepieceId: String = "",
    /** The picture's diameter as a fraction of the screen's shorter side. */
    val centrepieceSize: Float = DEFAULT_CENTREPIECE_SIZE,
    /** Whether the picture holds still or turns with the artwork, or against it. */
    val centrepieceTurn: CentrepieceTurn = CentrepieceTurn.STILL,
    /** How fast the scene runs its own animation; 0 holds it still but still answers the hand. */
    val animationSpeed: Float = DEFAULT_ANIMATION_SPEED,
    /**
     * How many hours the wallpaper keeps one variant before picking another at random; 0 never.
     *
     * Measured from the last change by any means, the user's own included, so choosing a variant
     * by hand gives it the full interval rather than whatever was left of someone else's. The
     * change is applied the next time the wallpaper is looked at, so it can be late but never
     * early — see the deliberate choice in AGENTS.md for why there is no alarm.
     */
    val randomChangeHours: Int = 0,
    /** Which part of the collection both manual and timed shuffle draw from. */
    val shuffleScope: ShuffleScope = ShuffleScope.EVERYTHING,
    /** Not encoded: the one setting a [Preset] does not carry. */
    @Transient
    val favorites: Set<String> = emptySet(),
)

const val MIN_CENTREPIECE_SIZE = 0.08f
const val MAX_CENTREPIECE_SIZE = 0.5f
const val DEFAULT_CENTREPIECE_SIZE = 0.24f

enum class ShuffleScope { EVERYTHING, FAVORITES, CURRENT_PIECE }

enum class ShuffleResult { SHUFFLED, NO_ALTERNATIVE }

/** A day, past which "on its own" stops meaning anything a wallpaper can be watched for. */
const val MAX_RANDOM_CHANGE_HOURS = 24

data class ActiveSelection(
    val designId: String = DEFAULT_DESIGN,
    val remixId: String = DEFAULT_REMIX,
) {
    companion object {
        /**
         * What a fresh install opens on: the first piece in its original House Colours variant.
         * Only ever a fallback — it is read when the store has no selection saved, so changing it
         * moves the first launch and leaves everybody else where they chose to be.
         */
        const val DEFAULT_DESIGN = "ribbonstack"
        const val DEFAULT_REMIX = "ribbonstack_hue_house"
    }
}

internal object SettingsValidation {
    fun bounded(value: Float?, default: Float, range: ClosedFloatingPointRange<Float>): Float =
        value?.takeIf(Float::isFinite)?.coerceIn(range) ?: default

    fun bounded(value: Int?, default: Int, range: IntRange): Int =
        value?.coerceIn(range) ?: default

    fun validIds(stored: Set<String>, valid: Set<String>): Set<String> = stored intersect valid
}

@Serializable
private data class RememberedSelections(
    val light: Map<String, String> = emptyMap(),
    val dark: Map<String, String> = emptyMap(),
)

interface SettingsRepository {
    val settings: StateFlow<PaperouetteSettings>
    val selection: StateFlow<ActiveSelection>

    /** Always [PRESET_SLOTS] long, with null for a slot nothing has been saved in. */
    val presets: StateFlow<List<Preset?>>

    suspend fun selectRemix(remixId: String, darkMode: Boolean)
    suspend fun selectDesign(designId: String, darkMode: Boolean)
    suspend fun selectForDarkMode(darkMode: Boolean)
    suspend fun applyDarkMode(darkMode: Boolean)
    suspend fun nextRemix(darkMode: Boolean)
    suspend fun nextDesign(darkMode: Boolean)
    suspend fun shuffle(darkMode: Boolean): ShuffleResult

    /**
     * Changes to a random variant when [PaperouetteSettings.randomChangeHours] has elapsed since the last
     * change, and does nothing at all otherwise. Returns whether it changed anything.
     */
    suspend fun shuffleIfDue(darkMode: Boolean): Boolean
    suspend fun toggleFavorite(remixId: String)
    suspend fun update(transform: (PaperouetteSettings) -> PaperouetteSettings)

    /** Saves what is showing, and every setting, in [slot], replacing whatever was there. */
    suspend fun savePreset(slot: Int)

    /**
     * Puts back what [slot] holds. Returns false, having changed nothing at all, when the slot is
     * empty or its artwork is no longer in the collection.
     */
    suspend fun applyPreset(slot: Int, darkMode: Boolean): Boolean
    suspend fun deletePreset(slot: Int)
}

class DataStoreSettingsRepository(
    context: Context,
    private val catalogues: CatalogRepository,
    scope: CoroutineScope,
    dataStoreOverride: DataStore<Preferences>? = null,
    // Seams for the timed change, in the spirit of dataStoreOverride above: an interval measured in
    // hours cannot be tested by waiting, and a shuffle cannot be asserted on without a fixed draw.
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
) : SettingsRepository {
    private val dataStore = dataStoreOverride ?: PreferenceDataStoreFactory.create(
        scope = scope,
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        produceFile = { context.preferencesDataStoreFile("paperouette.preferences_pb") },
    )
    private val safeData = dataStore.data.catch { error ->
        if (error is IOException || error is CorruptionException) {
            emit(emptyPreferences())
        } else {
            throw error
        }
    }

    // Both flows re-derive when the catalogue is replaced, not only when the preferences change.
    // `selection` is the load-bearing one: removing the import the wallpaper was showing changes
    // no preference at all, so without this it would go on reporting an id nothing can resolve.
    override val settings: StateFlow<PaperouetteSettings> =
        combine(safeData, catalogues.current) { preferences, catalogue ->
            settingsFrom(preferences, catalogue)
        }.stateIn(scope, SharingStarted.Eagerly, PaperouetteSettings())

    override val selection: StateFlow<ActiveSelection> =
        combine(safeData, catalogues.current) { preferences, catalogue ->
            val remix = activeRemix(preferences, catalogue)
            ActiveSelection(remix.designId, remix.id)
        }.stateIn(scope, SharingStarted.Eagerly, ActiveSelection())

    override val presets: StateFlow<List<Preset?>> =
        safeData.map { preferences ->
            val stored = storedPresets(preferences)
            List(PRESET_SLOTS, stored::get)
        }.stateIn(scope, SharingStarted.Eagerly, List(PRESET_SLOTS) { null })

    /**
     * [darkMode] is the theme the choice was made under, which is what the choice is filed against
     * — not the tone of the artwork chosen. Filing by tone meant a light-themed phone browsing
     * Pocket Planetarium put every pick in the dark drawer, all twelve of its remixes measuring
     * dark, and left the light drawer it would later read from empty.
     */
    override suspend fun selectRemix(remixId: String, darkMode: Boolean) {
        activate(catalogues.current.value.remix(remixId), darkMode, remember = true)
    }

    override suspend fun selectDesign(designId: String, darkMode: Boolean) {
        val catalogue = catalogues.current.value
        val remembered = rememberedRemix(safeData.first(), catalogue, designId, darkMode)
        // Only a remix the user picked is worth remembering. Recording the app's own fallback as
        // though it were a choice meant a build that resolved a design wrongly kept serving that
        // remix afterwards, even once the resolution itself was fixed.
        activate(
            remembered ?: previewVariant(catalogue, designId, darkMode),
            darkMode,
            remember = false,
        )
    }

    /**
     * Every activation stamps [Keys.LAST_CHANGED], whoever asked for it.
     *
     * The timed change measures from the artwork last changing rather than from the last *timed*
     * change, so picking a variant by hand at ten gives it the whole interval instead of whatever
     * was left of the one before it. Anything else means a wallpaper that can be chosen and then
     * replaced a minute later.
     */
    private suspend fun activate(remix: Remix, darkMode: Boolean, remember: Boolean) {
        editSafely { it.show(remix, darkMode, remember) }
    }

    private fun MutablePreferences.show(remix: Remix, darkMode: Boolean, remember: Boolean) {
        this[Keys.ACTIVE_DESIGN] = remix.designId
        this[Keys.ACTIVE_REMIX] = remix.id
        this[Keys.RESOLVED_DARK] = darkMode
        this[Keys.LAST_CHANGED] = clock()
        if (remember) remember(remix, darkMode)
    }

    /**
     * The remix paired with [remix] for [darkMode], or null when [remix] is already that side of a
     * pair, or has no pair at all.
     *
     * Pairing is by label — "Moss" and "Moss (Dark)" — and never by [Remix.isDark], which measures
     * how dark a render came out rather than which half of a pair it is. All twelve of Pocket
     * Planetarium's remixes measure dark, "Golden Hour" and "Golden Hour (Dark)" among them, so a
     * pair looked up by tone cannot be found there at all. Nor by id: the generator writes `_dark`
     * on both halves it makes itself, but the vendored designs carry the pair in the label only —
     * Spinner 32's "Blue" and "Blue (Dark)" are `_color_1` and `_color_2` — and an id rule misses
     * every one of them.
     *
     * 194 of the 352 remixes have no twin, and seven whole designs have none, so null is the
     * ordinary answer rather than the exceptional one.
     */
    private fun twinFor(catalogue: CatalogSnapshot, remix: Remix, darkMode: Boolean): Remix? {
        if (remix.label.endsWith(DARK_LABEL_SUFFIX) == darkMode) return null
        val twin = if (darkMode) {
            remix.label + DARK_LABEL_SUFFIX
        } else {
            remix.label.removeSuffix(DARK_LABEL_SUFFIX)
        }
        // Excluding the remix itself: Spinner 18 carries two remixes both labelled "Blue".
        return catalogue.remixesFor(remix.designId)
            .firstOrNull { it.id != remix.id && it.label == twin }
    }

    /**
     * The remix shown on a design's own tile, swapped for its dark or light twin when the
     * catalogue actually pairs the two.
     *
     * Anchored on the artwork of the tile the user tapped. Treating "first dark remix" as the
     * design's dark form handed back artwork the user never picked — tapping Rainbow Whirlpool
     * produced Dot Bomb — so only a label-paired twin is taken, and a design without one keeps
     * its own preview.
     */
    private fun previewVariant(
        catalogue: CatalogSnapshot,
        designId: String,
        darkMode: Boolean,
    ): Remix {
        val preview = catalogue.designOrNull(designId)
            ?.let { catalogue.remixOrNull(it.previewRemixId) }
            ?.takeIf { it.designId == designId }
            ?: catalogue.remixesFor(designId).first()
        return twinFor(catalogue, preview, darkMode) ?: preview
    }

    // Selection mutations read the store directly instead of the StateFlow caches: on a cold
    // start the caches still hold defaults until the first disk read lands, and acting on those
    // defaults could overwrite the user's saved selection.
    /**
     * Follows the system theme, and only a change of it.
     *
     * This used to re-resolve on every call, and its callers are every launch and every time the
     * wallpaper comes back into view — so a variant picked by hand lasted until the next visit to
     * the home screen. The theme the selection was resolved against is now recorded beside it, and
     * nothing happens until the system disagrees with that record.
     *
     * The stamp is kept up to date even while the setting is off, so that switching it on later
     * measures from the theme in force rather than from whatever it was last resolved for.
     */
    override suspend fun selectForDarkMode(darkMode: Boolean) {
        val preferences = safeData.first()
        val resolvedFor = preferences[Keys.RESOLVED_DARK]
            // No record and no selection is a first run, which has nothing to lose by being
            // resolved now. No record but a selection is an upgrade, and it keeps what it has.
            ?: if (preferences[Keys.ACTIVE_REMIX] == null) !darkMode else darkMode
        if (resolvedFor == darkMode) return
        val catalogue = catalogues.current.value
        if (!settingsFrom(preferences, catalogue).automaticDarkVariants) {
            editSafely { it[Keys.RESOLVED_DARK] = darkMode }
            return
        }
        resolve(preferences, catalogue, darkMode)
    }

    /** Applies the theme to what is showing now, for when "Match the system theme" is switched on. */
    override suspend fun applyDarkMode(darkMode: Boolean) {
        resolve(safeData.first(), catalogues.current.value, darkMode)
    }

    /**
     * The user's own pick for the theme being moved to, else the twin of what is *showing*, else
     * what is showing.
     *
     * Never the design's preview. 194 of the 352 variants have no twin to move to and seven whole
     * designs have none at all, so handing those the artwork on the design's tile would throw the
     * user's choice away and give nothing back for it. Anchoring on what is showing rather than on
     * the preview also keeps a second pair straight: from "Slate" the dark form is "Slate (Dark)",
     * not the preview's "Moss (Dark)".
     */
    private suspend fun resolve(
        preferences: Preferences,
        catalogue: CatalogSnapshot,
        darkMode: Boolean,
    ) {
        val current = activeRemix(preferences, catalogue)
        val replacement = rememberedRemix(preferences, catalogue, current.designId, darkMode)
            ?: twinFor(catalogue, current, darkMode)
        if (replacement == null) {
            editSafely { it[Keys.RESOLVED_DARK] = darkMode }
        } else {
            // remember = false: only remixes the user actually picked belong in that map.
            activate(replacement, darkMode, remember = false)
        }
    }

    // Browsing covers every remix of the design. Restricting it to remixes matching the system
    // theme both hid most of a design's artwork and, from a light remix, jumped straight to an
    // unrelated dark effect.
    override suspend fun nextRemix(darkMode: Boolean) {
        val catalogue = catalogues.current.value
        val current = activeRemix(safeData.first(), catalogue)
        val candidates = catalogue.remixesFor(current.designId)
        val index = candidates.indexOfFirst { it.id == current.id }
        selectRemix(candidates[(index + 1).mod(candidates.size)].id, darkMode)
    }

    override suspend fun nextDesign(darkMode: Boolean) {
        val catalogue = catalogues.current.value
        val designId = activeRemix(safeData.first(), catalogue).designId
        val currentIndex = catalogue.designs.indexOfFirst { it.id == designId }
        val next = catalogue.designs[(currentIndex + 1).mod(catalogue.designs.size)]
        selectDesign(next.id, darkMode)
    }

    override suspend fun shuffle(darkMode: Boolean): ShuffleResult {
        val preferences = safeData.first()
        val catalogue = catalogues.current.value
        val current = activeRemix(preferences, catalogue)
        val candidate = ShufflePicker.pick(
            settingsFrom(preferences, catalogue),
            current,
            catalogue,
            darkMode,
            random,
        ) ?: return ShuffleResult.NO_ALTERNATIVE
        activate(candidate, darkMode, remember = true)
        return ShuffleResult.SHUFFLED
    }

    /**
     * The timed change, checked on the hook that already runs [selectForDarkMode] — every time the
     * wallpaper comes into view — rather than driven by an alarm.
     *
     * An exact alarm would need a manifest receiver, and `tools/package_release.py` asserts the
     * release APK declares none; see the deliberate choice in AGENTS.md. The cost is that the
     * change arrives the next time the home screen comes forward, so it is late rather than exact.
     *
     * `remember = false`, because only variants the user actually picked belong in the
     * remembered-variants map. Filing the app's own choice there is what let a wrong resolution
     * outlive the fix that corrected it, and this one is not even a resolution — it is a draw.
     */
    override suspend fun shuffleIfDue(darkMode: Boolean): Boolean {
        val preferences = safeData.first()
        val catalogue = catalogues.current.value
        val settings = settingsFrom(preferences, catalogue)
        val hours = settings.randomChangeHours
        if (hours <= 0) return false
        val now = clock()
        val last = preferences[Keys.LAST_CHANGED]
        // No stamp is an upgrade or a first run, and a stamp in the future is a clock that has
        // been put back. Both start the interval from now rather than spending it all at once.
        if (last == null || now < last) {
            editSafely { it[Keys.LAST_CHANGED] = now }
            return false
        }
        if (now - last < hours * MILLIS_PER_HOUR) return false
        val candidate = ShufflePicker.pick(
            settings,
            activeRemix(preferences, catalogue),
            catalogue,
            darkMode,
            random,
        ) ?: return false
        activate(candidate, darkMode, remember = false)
        return true
    }

    override suspend fun toggleFavorite(remixId: String) {
        catalogues.current.value.remix(remixId)
        editSafely { preferences ->
            val favorites = preferences[Keys.FAVORITES].orEmpty()
            preferences[Keys.FAVORITES] = if (remixId in favorites) {
                favorites - remixId
            } else {
                favorites + remixId
            }
        }
    }

    override suspend fun update(transform: (PaperouetteSettings) -> PaperouetteSettings) {
        val catalogue = catalogues.current.value
        editSafely { preferences ->
            val current = settingsFrom(preferences, catalogue)
            val updated = transform(current)
            preferences.write(updated)
            // `current` leaves out favourites whose artwork is not in the collection just now, so they
            // are put back here: an import that returns must find its own still kept.
            val hidden = preferences[Keys.FAVORITES].orEmpty() - current.favorites
            preferences[Keys.FAVORITES] = updated.favorites + hidden
            // A new interval runs from now. Without this it would be measured against whenever the
            // artwork last changed, so turning on "every 24 hours" beside a week-old selection
            // would spend the whole interval the moment the panel was closed.
            if (preferences[Keys.RANDOM_CHANGE_HOURS] != current.randomChangeHours) {
                preferences[Keys.LAST_CHANGED] = clock()
            }
        }
    }

    /** Every setting but the favourites, which only [update] has any business replacing. */
    private fun MutablePreferences.write(updated: PaperouetteSettings) {
        this[Keys.AUTOMATIC_DARK] = updated.automaticDarkVariants
        this[Keys.TILT] = updated.tiltEnabled
        this[Keys.FLICK] = updated.flickEnabled
        this[Keys.LAUNCHER_ZOOM] = updated.launcherZoomEnabled
        this[Keys.STILL_ARTWORK] = updated.stillArtwork
        this[Keys.PAUSE_BATTERY] = updated.pauseOnBatterySaver
        this[Keys.SPIN_SENSITIVITY] = updated.spinSensitivity.coerceIn(0.25f, 2f)
        this[Keys.TILT_SENSITIVITY] = updated.tiltSensitivity.coerceIn(0.25f, 2f)
        this[Keys.FLICK_SENSITIVITY] = updated.flickSensitivity.coerceIn(0.25f, 2f)
        this[Keys.INERTIA] = updated.touchInertiaSeconds.coerceIn(0f, 4f)
        this[Keys.TAP_SPIN] = updated.tapToSpin
        this[Keys.DIM] = updated.dim.coerceIn(0f, 1f)
        this[Keys.GRAYSCALE] = updated.grayscale.coerceIn(0f, 1f)
        this[Keys.BLUR] = updated.blur.coerceIn(0f, 1f)
        this[Keys.ROTATION_CENTER_X] = updated.rotationCenterX.coerceIn(0f, 1f)
        this[Keys.ROTATION_CENTER_Y] = updated.rotationCenterY.coerceIn(0f, 1f)
        this[Keys.MIRRORED] = updated.mirrored
        this[Keys.ROTATION_REVERSED] = updated.rotationReversed
        this[Keys.CENTREPIECE_ENABLED] = updated.centrepieceEnabled
        this[Keys.CENTREPIECE_ID] = updated.centrepieceId
        this[Keys.CENTREPIECE_SIZE] =
            updated.centrepieceSize.coerceIn(MIN_CENTREPIECE_SIZE, MAX_CENTREPIECE_SIZE)
        this[Keys.CENTREPIECE_TURN] = updated.centrepieceTurn.name
        this[Keys.ANIMATION_SPEED] =
            updated.animationSpeed.coerceIn(0f, MAX_ANIMATION_SPEED)
        this[Keys.RANDOM_CHANGE_HOURS] =
            updated.randomChangeHours.coerceIn(0, MAX_RANDOM_CHANGE_HOURS)
        this[Keys.SHUFFLE_SCOPE] = updated.shuffleScope.name
    }

    // Read inside the edit, so what is saved is what the store holds and never a cached default.
    override suspend fun savePreset(slot: Int) {
        require(slot in 0 until PRESET_SLOTS) { "No preset slot $slot" }
        val catalogue = catalogues.current.value
        editSafely { preferences ->
            val preset = Preset(
                remixId = activeRemix(preferences, catalogue).id,
                settings = settingsFrom(preferences, catalogue),
            )
            preferences.writePresets(storedPresets(preferences) + (slot to preset))
        }
    }

    /**
     * One edit for the artwork and the settings together, so nothing is ever stored that shows one
     * preset's artwork under another's settings.
     *
     * `remember = true`, because choosing a preset is choosing the variant in it. Like any other
     * pick it is stamped with the theme in force, so a dark system does not at once swap it out.
     */
    override suspend fun applyPreset(slot: Int, darkMode: Boolean): Boolean {
        val preset = storedPresets(safeData.first())[slot] ?: return false
        val remix = catalogues.current.value.remixOrNull(preset.remixId) ?: return false
        editSafely {
            it.write(preset.settings)
            it.show(remix, darkMode, remember = true)
        }
        return true
    }

    override suspend fun deletePreset(slot: Int) {
        editSafely { it.writePresets(storedPresets(it) - slot) }
    }

    private fun storedPresets(preferences: Preferences): Map<Int, Preset> =
        preferences[Keys.PRESETS]?.let { encoded ->
            runCatching { PRESET_JSON.decodeFromString<Map<Int, Preset>>(encoded) }.getOrNull()
        }.orEmpty()

    private fun MutablePreferences.writePresets(presets: Map<Int, Preset>) {
        this[Keys.PRESETS] = PRESET_JSON.encodeToString(presets)
    }

    private fun activeRemix(preferences: Preferences, catalogue: CatalogSnapshot): Remix {
        val remixId = preferences[Keys.ACTIVE_REMIX] ?: ActiveSelection.DEFAULT_REMIX
        return catalogue.remixOrNull(remixId) ?: defaultRemix(catalogue)
    }

    private fun remembered(preferences: Preferences, designId: String, darkMode: Boolean): String? {
        val selections = rememberedSelections(preferences) ?: return null
        return (if (darkMode) selections.dark else selections.light)[designId]
    }

    /** The remix the user last picked for [designId] under [darkMode], if it still resolves. */
    private fun rememberedRemix(
        preferences: Preferences,
        catalogue: CatalogSnapshot,
        designId: String,
        darkMode: Boolean,
    ): Remix? = remembered(preferences, designId, darkMode)
        ?.let(catalogue::remixOrNull)
        ?.takeIf { it.designId == designId }

    /**
     * Variants the user chose, or null when the stored map predates [REMEMBERED_VERSION].
     *
     * Earlier builds wrote automatic selections into this map, so their entries cannot be told
     * apart from real choices and are discarded on upgrade rather than trusted.
     */
    private fun rememberedSelections(preferences: Preferences): RememberedSelections? {
        if (preferences[Keys.REMEMBERED_VERSION] != REMEMBERED_VERSION) return null
        return preferences[Keys.REMEMBERED]?.let { encoded ->
            runCatching { JSON.decodeFromString<RememberedSelections>(encoded) }.getOrNull()
        }
    }

    private fun MutablePreferences.remember(
        remix: Remix,
        darkMode: Boolean,
    ) {
        val selections = rememberedSelections(this) ?: RememberedSelections()
        val updated = if (darkMode) {
            selections.copy(dark = selections.dark + (remix.designId to remix.id))
        } else {
            selections.copy(light = selections.light + (remix.designId to remix.id))
        }
        this[Keys.REMEMBERED_VERSION] = REMEMBERED_VERSION
        this[Keys.REMEMBERED] = JSON.encodeToString(RememberedSelections.serializer(), updated)
    }

    private fun settingsFrom(preferences: Preferences, catalogue: CatalogSnapshot) = PaperouetteSettings(
        automaticDarkVariants = preferences[Keys.AUTOMATIC_DARK] ?: true,
        tiltEnabled = preferences[Keys.TILT] ?: true,
        flickEnabled = preferences[Keys.FLICK] ?: true,
        launcherZoomEnabled = preferences[Keys.LAUNCHER_ZOOM] ?: true,
        stillArtwork = preferences[Keys.STILL_ARTWORK] ?: false,
        pauseOnBatterySaver = preferences[Keys.PAUSE_BATTERY] ?: true,
        spinSensitivity = SettingsValidation.bounded(
            preferences[Keys.SPIN_SENSITIVITY],
            1f,
            0.25f..2f,
        ),
        tiltSensitivity = SettingsValidation.bounded(
            preferences[Keys.TILT_SENSITIVITY],
            1f,
            0.25f..2f,
        ),
        flickSensitivity = SettingsValidation.bounded(
            preferences[Keys.FLICK_SENSITIVITY],
            1f,
            0.25f..2f,
        ),
        touchInertiaSeconds = SettingsValidation.bounded(
            preferences[Keys.INERTIA],
            2f,
            0f..4f,
        ),
        tapToSpin = preferences[Keys.TAP_SPIN] ?: false,
        dim = SettingsValidation.bounded(preferences[Keys.DIM], 0f, 0f..1f),
        grayscale = SettingsValidation.bounded(preferences[Keys.GRAYSCALE], 0f, 0f..1f),
        blur = SettingsValidation.bounded(preferences[Keys.BLUR], 0f, 0f..1f),
        rotationCenterX = SettingsValidation.bounded(
            preferences[Keys.ROTATION_CENTER_X],
            0.5f,
            0f..1f,
        ),
        rotationCenterY = SettingsValidation.bounded(
            preferences[Keys.ROTATION_CENTER_Y],
            0.5f,
            0f..1f,
        ),
        mirrored = preferences[Keys.MIRRORED] ?: false,
        rotationReversed = preferences[Keys.ROTATION_REVERSED] ?: false,
        centrepieceEnabled = preferences[Keys.CENTREPIECE_ENABLED] ?: false,
        centrepieceId = preferences[Keys.CENTREPIECE_ID] ?: "",
        centrepieceSize = SettingsValidation.bounded(
            preferences[Keys.CENTREPIECE_SIZE],
            DEFAULT_CENTREPIECE_SIZE,
            MIN_CENTREPIECE_SIZE..MAX_CENTREPIECE_SIZE,
        ),
        animationSpeed = SettingsValidation.bounded(
            preferences[Keys.ANIMATION_SPEED],
            DEFAULT_ANIMATION_SPEED,
            0f..MAX_ANIMATION_SPEED,
        ),
        randomChangeHours = SettingsValidation.bounded(
            preferences[Keys.RANDOM_CHANGE_HOURS],
            0,
            0..MAX_RANDOM_CHANGE_HOURS,
        ),
        centrepieceTurn = preferences[Keys.CENTREPIECE_TURN]
            ?.let { stored -> runCatching { CentrepieceTurn.valueOf(stored) }.getOrNull() }
            ?: CentrepieceTurn.STILL,
        shuffleScope = preferences[Keys.SHUFFLE_SCOPE]
            ?.let { stored -> runCatching { ShuffleScope.valueOf(stored) }.getOrNull() }
            ?: ShuffleScope.EVERYTHING,
        // Recomputed from the catalogue in force rather than snapshotted once at construction:
        // an import adds ids afterwards, and a favourite kept on an imported variant would
        // otherwise be filtered straight back out on every read.
        favorites = SettingsValidation.validIds(
            preferences[Keys.FAVORITES].orEmpty(),
            catalogue.remixes.mapTo(mutableSetOf(), Remix::id),
        ),
    )

    private suspend fun editSafely(
        transform: suspend (MutablePreferences) -> Unit,
    ) {
        try {
            dataStore.edit { preferences -> transform(preferences) }
        } catch (_: IOException) {
            // Keep the last validated in-memory state when storage is temporarily unavailable.
        } catch (_: CorruptionException) {
            // The configured corruption handler restores defaults on the next read.
        }
    }

    private fun defaultRemix(catalogue: CatalogSnapshot): Remix =
        catalogue.remixOrNull(ActiveSelection.DEFAULT_REMIX) ?: catalogue.remixes.first()

    private object Keys {
        val ACTIVE_DESIGN = stringPreferencesKey("active_design")
        val ACTIVE_REMIX = stringPreferencesKey("active_remix")
        val REMEMBERED = stringPreferencesKey("remembered_variants")

        /**
         * The system theme the active selection was last resolved against.
         *
         * Absent means the selection predates the record, which counts as already resolved: an
         * upgrade must not treat the pick it inherits as stale and swap it out.
         */
        val RESOLVED_DARK = booleanPreferencesKey("selection_resolved_dark")
        val REMEMBERED_VERSION = intPreferencesKey("remembered_variants_version")
        val AUTOMATIC_DARK = booleanPreferencesKey("automatic_dark")
        val TILT = booleanPreferencesKey("tilt")
        val FLICK = booleanPreferencesKey("flick")
        val LAUNCHER_ZOOM = booleanPreferencesKey("launcher_zoom")
        val STILL_ARTWORK = booleanPreferencesKey("still_artwork")
        val PAUSE_BATTERY = booleanPreferencesKey("pause_battery")
        val SPIN_SENSITIVITY = floatPreferencesKey("spin_sensitivity")
        val TILT_SENSITIVITY = floatPreferencesKey("tilt_sensitivity")
        val FLICK_SENSITIVITY = floatPreferencesKey("flick_sensitivity")
        val INERTIA = floatPreferencesKey("touch_inertia")
        val TAP_SPIN = booleanPreferencesKey("tap_spin")
        val DIM = floatPreferencesKey("dim")
        val GRAYSCALE = floatPreferencesKey("grayscale")
        val BLUR = floatPreferencesKey("blur")
        val ROTATION_CENTER_X = floatPreferencesKey("rotation_center_x")
        val ROTATION_CENTER_Y = floatPreferencesKey("rotation_center_y")
        val MIRRORED = booleanPreferencesKey("mirrored")
        val ROTATION_REVERSED = booleanPreferencesKey("rotation_reversed")
        val CENTREPIECE_ENABLED = booleanPreferencesKey("centrepiece_enabled")
        val CENTREPIECE_ID = stringPreferencesKey("centrepiece_id")
        val CENTREPIECE_SIZE = floatPreferencesKey("centrepiece_size")
        val CENTREPIECE_TURN = stringPreferencesKey("centrepiece_turn")
        val ANIMATION_SPEED = floatPreferencesKey("animation_speed")
        val RANDOM_CHANGE_HOURS = intPreferencesKey("random_change_hours")
        val SHUFFLE_SCOPE = stringPreferencesKey("shuffle_scope")

        /**
         * When the artwork last changed, by any means.
         *
         * The only wall-clock time this app keeps outside an import's manifest. Absent means an
         * upgrade or a fresh install, which starts the interval rather than firing it.
         */
        val LAST_CHANGED = longPreferencesKey("selection_changed_at")
        val FAVORITES = stringSetPreferencesKey("favorites")
        val PRESETS = stringPreferencesKey("presets")
    }

    private companion object {
        const val DARK_LABEL_SUFFIX = " (Dark)"
        const val MILLIS_PER_HOUR = 3_600_000L

        /**
         * Bumped when stored variant memories can no longer be trusted.
         *
         * Four was a catalogue rebuild that changed every identifier, leaving the map holding
         * names for pieces that no longer existed.
         *
         * Five, because the drawers changed meaning: they hold what was picked under a theme
         * rather than what measured dark. The two disagree systematically, not occasionally — a
         * light-themed phone browsing Pocket Planetarium filed all twelve of its picks as dark —
         * so reading v4 entries as v5 would claim picks the user never made under that theme, and
         * hand them back on the first flip. Only the per-design memory resets; the wallpaper on
         * screen is held separately and is untouched.
         */
        const val REMEMBERED_VERSION = 5
        val JSON = Json { ignoreUnknownKeys = true }

        /**
         * Defaults are written out, so a preset keeps the look it was saved with even if a later
         * build changes what a setting defaults to. A choice this build does not know falls back
         * to the default on its own rather than taking every other preset down with it.
         */
        val PRESET_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
        }
    }
}
