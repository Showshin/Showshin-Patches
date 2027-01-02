package app.showshin.patches.chesscom.board

import app.morphe.patcher.patch.bytecodePatch
import app.showshin.patches.chesscom.arrows.arrowsCorePatch
import app.showshin.patches.chesscom.misc.settings.settingsPatch
import app.showshin.patches.chesscom.shared.Constants
import app.showshin.patches.chesscom.shared.markFeaturePatched

@Suppress("unused")
val moveSpeechPatch = bytecodePatch(
    name = "Speak moves",
    description = "Adds a Speak moves option in Showshin's Patches (off by default) that uses " +
        "Android's built-in text-to-speech to announce each move played and/or speak a square's " +
        "coordinate (a1–h8) when you tap it.",
) {
    compatibleWith(Constants.COMPATIBILITY)

    dependsOn(settingsPatch, arrowsCorePatch, boardPositionCorePatch)

    execute {
        markFeaturePatched("moveSpeechPatched")
    }
}
