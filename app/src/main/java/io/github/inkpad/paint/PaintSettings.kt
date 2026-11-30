package io.github.inkpad.paint

import android.os.Handler
import android.os.Looper
import io.github.inkpad.AppModel
import io.github.inkpad.core.loadJson
import io.github.inkpad.core.saveJson
import java.io.File

/**
 * What the painting screen keeps between paintings (brushes changed, colours, swatches, how fingers
 * work), in a file of its own beside the app's settings: the app's own settings are left exactly
 * as they were, and keep only the keys they know.
 */
object PaintSettings {
    private var file: File? = null
    private var map: MutableMap<String, Any?>? = null
    private val handler = Handler(Looper.getMainLooper())
    private val write = Runnable { val f = file; val m = map; if (f != null && m != null) runCatching { saveJson(f, m) } }

    fun of(app: AppModel): MutableMap<String, Any?> {
        map?.let { return it }
        val f = File(app.context.filesDir, "paint-settings.json")
        file = f
        return (if (f.exists()) loadJson(f) else LinkedHashMap()).also { map = it }
    }

    fun saveSoon() {
        handler.removeCallbacks(write)
        handler.postDelayed(write, 400)
    }
}
