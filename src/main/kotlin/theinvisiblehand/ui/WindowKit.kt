package theinvisiblehand.ui

import com.fs.starfarer.api.ui.ButtonAPI
import com.fs.starfarer.api.ui.PositionAPI
import org.lwjgl.opengl.GL11

/**
 * A button of a custom window, polled every frame as Nexerelin's custom panels do: nested panels without a
 * plugin of their own do not report presses. A [switch] keeps the checked look a click gives it; on a plain
 * button the click's toggle is undone.
 */
class PolledButton(val button: ButtonAPI, val switch: Boolean = false, val action: () -> Unit) {
    internal var state = button.isChecked
}

object WindowKit {
    /** Runs the action of the first button in [groups] clicked since the last frame; false when none was. */
    fun pollPressed(groups: List<List<PolledButton>>): Boolean {
        for (group in groups) {
            val pressed = group.firstOrNull { it.button.isChecked != it.state } ?: continue
            pressed.state = pressed.button.isChecked
            if (!pressed.switch) {
                pressed.button.isChecked = false
                pressed.state = false
            }
            pressed.action()
            return true // the action may have rebuilt the buttons
        }
        return false
    }

    /** The dialog frame is see-through; without a backdrop the text panel behind shows through the rows. */
    fun drawBackdrop(p: PositionAPI, alphaMult: Float) {
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS)
        GL11.glDisable(GL11.GL_TEXTURE_2D)
        GL11.glEnable(GL11.GL_BLEND)
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA)
        GL11.glColor4f(0f, 0f, 0f, BACKDROP_ALPHA * alphaMult)
        GL11.glRectf(p.x - BACKDROP_MARGIN, p.y - BACKDROP_MARGIN, p.x + p.width + BACKDROP_MARGIN, p.y + p.height + BACKDROP_MARGIN)
        GL11.glPopAttrib()
    }

    private const val BACKDROP_ALPHA = 0.94f
    private const val BACKDROP_MARGIN = 6f
}
