package app.showshin.patches.chesscom.misc.debug

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.patch
import app.showshin.patches.chesscom.shared.Constants
import org.w3c.dom.Element

private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"

@Suppress("unused")
val debuggablePatch = patch(
    name = "Enable debugging",
    description = "Marks the app debuggable in AndroidManifest.xml so local testing tools " +
        "(Tinydroid uiautomator, adb run-as, and input injection) work. Keep disabled for " +
        "public release builds.",
    default = false,
) {
    compatibleWith(Constants.COMPATIBILITY)

    execute {
        document("AndroidManifest.xml").use { document ->
            val application = document.getElementsByTagName("application").item(0) as? Element
                ?: throw PatchException("The manifest has no application element")
            application.setAttributeNS(ANDROID_NAMESPACE, "android:debuggable", "true")
        }
    }
}
