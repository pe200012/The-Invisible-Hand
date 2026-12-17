package theinvisiblehand.ui

import com.fs.starfarer.api.Global

/**
 * Sounds the game leaves out. The confirm buttons of the custom windows and of the cargo, ship and map pickers
 * it opens for mods make no sound, while its dialog options and other buttons click.
 */
object UiSounds {
    /** The click of the game's own buttons, played when such a window or picker is confirmed. */
    fun confirm() {
        Global.getSoundPlayer().playUISound(BUTTON_PRESSED, 1f, 1f)
    }

    private const val BUTTON_PRESSED = "ui_button_pressed"
}
