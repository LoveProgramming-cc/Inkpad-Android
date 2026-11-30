package io.github.inkpad.paint

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableIntStateOf
import io.github.inkpad.AppModel
import io.github.inkpad.core.Changed
import io.github.inkpad.core.fileLock
import io.github.inkpad.core.fileSign
import io.github.inkpad.core.paint.PaintDocument
import io.github.inkpad.core.paint.PaintEvent
import io.github.inkpad.core.paint.merge
import io.github.inkpad.core.trf
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.withLock

/**
 * One painting open: its document, its view and its autosave. It keeps a painting as the
 * notebook editor's session keeps a notebook (written off the main thread a moment after each
 * change, never over what a sync brought), and is a class of its own: paintings share nothing
 * of the notebook editor.
 */
class PaintSession(file: File, val app: AppModel) {
    var doc: PaintDocument = PaintDocument.load(file)
        private set
    var file: File = file
        private set
    var view: PaintView? = null
    val tick = mutableIntStateOf(0)
    var onEdit: (() -> Unit)? = null
    var onReplaced: (() -> Unit)? = null

    private var unlisten: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private val saveTimer = Runnable { save() }
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "paint-save").apply { isDaemon = true } }
    private var signature: String? = fileLock.withLock { fileSign(file) }
    private var refused = 0

    init {
        attach()
    }

    val title get() = file.nameWithoutExtension

    private fun attach() {
        // Undo keeps what strokes replaced; as much as a fifth of what this app may hold.
        doc.undoBudget = Runtime.getRuntime().maxMemory() / 5
        unlisten = doc.listen { e ->
            if (e is PaintEvent.State) {
                main.post {
                    tick.intValue++
                    if (doc.modified) {
                        scheduleSave()
                        onEdit?.invoke()
                    }
                }
            }
        }
    }

    private fun scheduleSave() {
        main.removeCallbacks(saveTimer)
        main.postDelayed(saveTimer, 2000)
    }

    fun busy(): Boolean = view?.busy() == true

    fun save(wait: Boolean = false) {
        main.removeCallbacks(saveTimer)
        if (!doc.modified) {
            if (wait) writer.submit {}.get()
            return
        }
        if (!wait && busy()) {
            scheduleSave()   // not in the middle of a stroke
            return
        }
        if (wait) writer.submit {}.get()
        if (changedOnDisk() && !busy()) runCatching { absorb() }
        val snap = doc.snapshot()
        val target = file
        val d = doc
        val force = refused >= 3
        d.savedRev = snap.rev
        val write: () -> String? = {
            fileLock.withLock {
                try {
                    val sign = PaintDocument.writeSnapshot(target, snap, if (target == file && !force) signature ?: fileSign(target) else null)
                    if (target == file) signature = sign
                    null
                } catch (e: Changed) {
                    "changed"
                } catch (e: Exception) {
                    e.message ?: e.toString()
                }
            }
        }
        if (wait) {
            val result = writer.submit<String?> { write() }.get()
            finishSave(d, result)
            if (result == "changed" && !busy() && refused <= 3) save(true)
        } else {
            writer.execute {
                val result = write()
                main.post { finishSave(d, result) }
            }
        }
    }

    private fun finishSave(d: PaintDocument, result: String?) {
        when (result) {
            null -> refused = 0
            "changed" -> {
                refused++
                d.savedRev = -1
                if (d === doc) scheduleSave()
            }
            else -> {
                d.savedRev = -1
                app.show(trf("自动保存失败：%s", result))
            }
        }
    }

    fun finishStroke() {
        view?.finishStroke()
    }

    fun close() {
        view?.finishStroke()
        save(wait = true)
        unlisten?.invoke()
        view?.release()
        writer.shutdown()
    }

    /** Deleted on another device: let go of it without writing anything. */
    fun discard() {
        unlisten?.invoke()
        unlisten = null
        view?.release()
        view = null
        writer.shutdown()
    }

    fun moved(to: File, sameContent: Boolean = true) = fileLock.withLock {
        file = to
        doc.file = to
        signature = if (sameContent) fileSign(to) else null
    }

    fun changedOnDisk(): Boolean = fileLock.withLock { fileSign(file) != signature }

    /** Take in what a sync wrote: read it again, or fold it into the edits made here. */
    fun absorb() {
        val loaded = fileLock.withLock { PaintDocument.load(file).also { signature = fileSign(file) } }
        if (doc.modified) {
            view?.finishStroke()
            merge(doc, loaded)
            doc.emit(PaintEvent.Canvas)
            doc.emit(PaintEvent.Layers)
            doc.emit(PaintEvent.Tiles(null))
            tick.intValue++
            scheduleSave()
            return
        }
        unlisten?.invoke()
        doc = loaded
        view?.setDocument(loaded)
        attach()
        tick.intValue++
        onReplaced?.invoke()
    }
}
