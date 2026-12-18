package dev.paperouette.wallpaper.data

import kotlinx.serialization.Serializable

/** How many presets there is room for: one row of tiles on a phone. */
const val PRESET_SLOTS = 5

/**
 * A variant together with every setting in force when it was saved. On screen this is a **Scene**;
 * here the word is taken, meaning the layers the renderer draws.
 *
 * Favourites are not part of one. They belong to the collection rather than to how any one piece
 * is shown, and [PaperouetteSettings.favorites] is left out of the encoding for that reason — so a
 * preset read back always carries an empty set, and applying one must not write it.
 */
@Serializable
data class Preset(val remixId: String, val settings: PaperouetteSettings) {
    /** Whether [remixId] and [settings] are exactly what this preset would put back. */
    fun isShowing(remixId: String, settings: PaperouetteSettings): Boolean =
        this.remixId == remixId &&
            this.settings.copy(favorites = emptySet()) == settings.copy(favorites = emptySet())
}
