package com.opensolr.pdf.doc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import io.legere.pdfiumandroid.PdfDocument
import io.legere.pdfiumandroid.PdfPage
import io.legere.pdfiumandroid.PdfPasswordException
import io.legere.pdfiumandroid.PdfWriteCallback
import io.legere.pdfiumandroid.PdfiumCore
import io.legere.pdfiumandroid.util.AlreadyClosedBehavior
import io.legere.pdfiumandroid.util.Config
import io.legere.pdfiumandroid.DefaultLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.OutputStream
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * One character of a page: its text, what follows it (a space, a line break or nothing), its box as fractions of the
 * page with y down, and the word it belongs to (long press selects the whole word, the handles move by character).
 */
class Glyph(val text: String, val after: String, val box: RectF, val word: Int)

/** One open PDF. PDFium is used from a single thread, so every call goes through [thread]. */
class PdfDoc private constructor(
    /** Only touched on [thread], where another one may take its place, see [reopen]. */
    private var doc: PdfDocument,
    private val fd: ParcelFileDescriptor,
    /** height / width of every page; the first [MEASURED_AT_OPEN] are read at open, the rest start as the first page's and come in with [measure] */
    val ratios: FloatArray,
    /** Pages whose size is read so far; the others hold an estimate. */
    var measured: Int,
    /** Opening the file again costs next to nothing; a damaged one is read whole each time, and one from afar waits. */
    private val quick: Boolean,
    /** What the document was unlocked with, or null for one that asks for nothing. Kept in memory only, for [reopen]. */
    private val password: String?,
) : Closeable {

    val isProtected: Boolean get() = password != null

    val pageCount: Int get() = ratios.size

    /** Nothing is read from it any more, also while its closing still waits its turn on [thread]. */
    @Volatile
    var isClosed = false
        private set

    class PasswordProtected : Exception()

    companion object {
        val thread = Executors.newSingleThreadExecutor { r -> Thread(r, "pdfium").apply { priority = Thread.NORM_PRIORITY } }.asCoroutineDispatcher()

        private var core: PdfiumCore? = null

        /** Throws [PasswordProtected] when the document wants a password and [password] is missing or is not the right one. */
        suspend fun open(context: Context, uri: Uri, password: String? = null): PdfDoc {
            var opened: PdfDoc? = null
            try {
                return withContext(thread) { read(context, uri, password).also { opened = it } }
            } catch (e: CancellationException) {
                // the screen that asked for it is gone: nobody else would close it
                opened?.close()
                throw e
            }
        }

        private fun read(context: Context, uri: Uri, password: String?): PdfDoc {
            val pdfium = core ?: PdfiumCore(context.applicationContext, Config(DefaultLogger(), AlreadyClosedBehavior.IGNORE)).also { core = it }
            val fd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IllegalStateException("no file")
            val started = SystemClock.elapsedRealtime()
            val doc = try {
                openOn(pdfium, fd, password)
            } catch (e: PdfPasswordException) {
                fd.close()
                throw PasswordProtected()
            } catch (e: Exception) {
                fd.close()
                throw e
            }
            val quick = SystemClock.elapsedRealtime() - started < QUICK_MS
            val n = doc.getPageCount()
            // a long document opens at once: the first pages are measured now, the rest a chunk at a time after
            val first = minOf(n, MEASURED_AT_OPEN)
            val ratios = FloatArray(n)
            for (i in 0 until first) ratios[i] = ratioOf(doc, i)
            if (first > 0) for (i in first until n) ratios[i] = ratios[first - 1]
            return PdfDoc(doc, fd, ratios, first, quick, password)
        }

        /** The library closes the descriptor it is given together with the document, so it gets one of its own. */
        private fun openOn(pdfium: PdfiumCore, fd: ParcelFileDescriptor, password: String?): PdfDocument {
            val own = fd.dup()
            return try {
                pdfium.newDocument(own, password)
            } catch (e: Exception) {
                own.close()
                throw e
            }
        }

        /** The size stands in the page's entry: opening the page would read its pictures too, and keep them until the document is closed. */
        private fun ratioOf(doc: PdfDocument, i: Int): Float {
            // no page is open behind this one, so it is never closed either: the library asks for the size by the page's number
            val size = PdfPage(doc, i, 0L, HashMap()).getPageSize(72)
            return size.height.coerceAtLeast(1).toFloat() / size.width.coerceAtLeast(1)
        }

        /** Pages measured when the document opens. */
        const val MEASURED_AT_OPEN = 64

        /** The rest are measured in chunks of this size, between renders. */
        const val MEASURED_AT_ONCE = 512

        /** How much of the file may stay in memory, see [reopen]. */
        private const val HELD_AT_MOST = 128L * 1024 * 1024

        /** From how much on it is let go when the app goes out of sight. */
        private const val WORTH_LETTING_GO = 16L * 1024 * 1024

        private const val QUICK_MS = 300
    }

    /** The page last drawn in parts, only touched on [thread]: open, with the pictures it decoded, until another one is asked for. */
    private var page: PdfPage? = null

    private inline fun <T> onPage(index: Int, keep: Boolean, block: (PdfPage) -> T): T {
        val open = page
        if (open != null && open.pageIndex == index) return block(open)
        closePage()
        if (held > HELD_AT_MOST) reopen()
        val before = Debug.getNativeHeapAllocatedSize()
        val fresh = doc.openPage(index)
        held += max(0L, Debug.getNativeHeapAllocatedSize() - before)
        if (!keep) return fresh.use(block)
        page = fresh
        return block(fresh)
    }

    private fun closePage() {
        page?.close()
        page = null
    }

    /** What opening the pages gone through has read, pictures and all: PDFium lets go of it only when the document is closed. */
    private var held = 0L

    /** The file opened anew, and what was read of it so far let go. */
    private fun reopen() {
        held = 0
        if (!quick) return
        val fresh = try {
            openOn(core ?: return, fd, password)
        } catch (_: Exception) {
            return
        }
        // the file is no longer the one on screen: what was opened first goes on
        val stale = if (fresh.getPageCount() == ratios.size) doc.also { doc = fresh } else fresh
        try {
            stale.close()
        } catch (_: Exception) {
        }
    }

    /** Reads the size of the next chunk of pages; returns their ratios, starting at [measured], or null when all are known. */
    suspend fun measure(): Pair<Int, FloatArray>? = withContext(thread) {
        if (isClosed || measured >= ratios.size) return@withContext null
        val from = measured
        val to = minOf(ratios.size, from + MEASURED_AT_ONCE)
        val out = FloatArray(to - from) { ratioOf(doc, from + it) }
        from to out
    }

    /**
     * Draws page [index] into a new [width] x [height] picture: the whole page is [drawW] x [drawH] pixels and the picture
     * shows the part of it that starts at ([startX], [startY]) (zero or negative), so a zoomed page is drawn only where it
     * is on screen. Null when its turn came and it was no longer [wanted]. One to be [shown] goes to the graphics chip from
     * here, not inside the frame that first shows it.
     */
    suspend fun render(index: Int, width: Int, height: Int, startX: Int, startY: Int, drawW: Int, drawH: Int, shown: Boolean = true, wanted: () -> Boolean = { true }): Bitmap? = withContext(thread) {
        // a render queued behind others may no longer be wanted by the time its turn comes: nothing is made for it
        if (isClosed || !wanted()) return@withContext null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        // a page drawn in parts is drawn again at each stop
        onPage(index, keep = width < drawW || height < drawH) { it.renderPageBitmap(bitmap, startX, startY, drawW, drawH, true, false, Color.WHITE, Color.WHITE) }
        // all of it is painted over white: drawn as it is, not blended with what is under it
        bitmap.setHasAlpha(false)
        if (shown) bitmap.prepareToDraw()
        bitmap
    }

    /** The characters of page [index] from its own text layer; empty for a page that is a picture. */
    suspend fun glyphs(index: Int): List<Glyph> = withContext(thread) {
        if (isClosed) return@withContext emptyList()
        onPage(index, keep = false) { page ->
            val w = page.getPageWidthPoint().toFloat().coerceAtLeast(1f)
            val h = page.getPageHeightPoint().toFloat().coerceAtLeast(1f)
            page.openTextPage().use { text ->
                val n = text.textPageCountChars()
                if (n <= 0) return@use emptyList<Glyph>()
                val all = text.textPageGetText(0, n) ?: return@use emptyList<Glyph>()
                val out = ArrayList<Glyph>()
                var word = 0
                var gap = false
                for (i in 0 until minOf(n, all.length)) {
                    val c = all[i]
                    if (c == '\r' || c == '\u0000') continue
                    if (c.isWhitespace() || c == '\u0002') {
                        // what separates this character from the next one: a line break wins over a space
                        if (out.isNotEmpty()) {
                            val last = out.last()
                            val after = if (c == '\n' || last.after == "\n") "\n" else " "
                            if (last.after != after) out[out.size - 1] = Glyph(last.text, after, last.box, last.word)
                        }
                        gap = true
                        continue
                    }
                    val r = text.textPageGetCharBox(i) ?: continue
                    if (gap) { word++; gap = false }
                    val top = maxOf(r.top, r.bottom)
                    val bottom = minOf(r.top, r.bottom)
                    out += Glyph(c.toString(), "", RectF(minOf(r.left, r.right) / w, 1f - top / h, maxOf(r.left, r.right) / w, 1f - bottom / h), word)
                }
                out
            }
        }
    }

    /** Writes the document without its password into [out], for the printer, which has no way to ask for one. */
    suspend fun writeUnlocked(out: OutputStream, cancelled: () -> Boolean): Boolean = withContext(thread) {
        if (isClosed) return@withContext false
        var failed = false
        val saved = doc.saveAsCopy(object : PdfWriteCallback {
            override fun WriteBlock(data: ByteArray?): Int {
                if (failed || data == null || cancelled()) { failed = true; return 0 }
                // called from native code: nothing may be thrown through it
                try {
                    out.write(data)
                } catch (_: Exception) {
                    failed = true
                    return 0
                }
                return data.size
            }
        }, PdfDocument.FPDF_REMOVE_SECURITY)
        saved && !failed
    }

    /** Out of sight: what is open and what was read is let go; the next page drawn reads what it needs. */
    fun trim() = thread.executor.execute {
        if (isClosed) return@execute
        closePage()
        if (held > WORTH_LETTING_GO) reopen()
    }

    /** The closing waits on [thread] for the page being drawn there, never the screen. */
    override fun close() {
        if (isClosed) return
        isClosed = true
        thread.executor.execute {
            try {
                closePage()
            } catch (_: Exception) {
            }
            try {
                doc.close()
            } catch (_: Exception) {
            }
            try {
                fd.close()
            } catch (_: Exception) {
            }
        }
    }
}
