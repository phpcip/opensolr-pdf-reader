package com.opensolr.pdf.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.os.Build
import android.view.View
import android.widget.Magnifier
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import com.opensolr.pdf.doc.Ocr
import com.opensolr.pdf.doc.PdfDoc
import com.opensolr.pdf.doc.Glyph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The most a page's picture holds, 32 MB: the pages on screen and their neighbours then fit in the 128 MB the pictures may take at all. */
private const val MAX_PIXELS = 8 * 1024 * 1024

/** The longest picture a graphics chip takes in one piece. */
private const val MAX_SIDE = 16 * 1024

/**
 * The pages, one under the other, the width of the screen. Pinch and double tap zoom, drag and fling move the
 * pages with inertia; a zoomed page is drawn again at screen resolution once it stops moving. A long press selects
 * a word; its two handles then move by character, across pages, with a magnifier under the finger. The text comes
 * from the page's text layer or, on a page that is a picture, from OCR run then on that page only.
 */
@SuppressLint("ViewConstructor")
class PdfView(context: Context) : View(context) {

    /** What the screen around the pages hears from them. */
    interface Listener {
        fun onTap()
        fun onPage(page: Int, count: Int)
        /** The selected text and where it is on screen (top, bottom), or null text when nothing is selected. */
        fun onSelection(text: String?, top: Float, bottom: Float)
        fun onBusy(busy: Boolean)
        fun onNoText()
        fun onLongPress()
    }

    var listener: Listener? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val density = resources.displayMetrics.density
    private val gap = 3f * density

    var doc: PdfDoc? = null
        set(value) {
            if (field === value) return
            field = value
            reset()
            if (value != null) measureRest(value)
        }

    /** The sizes of the pages not read at open come in a chunk at a time; the page on screen stays where it is. */
    private fun measureRest(d: PdfDoc) {
        scope.launch {
            while (doc === d) {
                val (from, chunk) = d.measure() ?: break
                if (doc !== d) break
                d.measured = from + chunk.size
                // pages of the size already assumed, as in most documents: nothing moves and nothing is drawn again
                if (chunk.indices.all { d.ratios[from + it] == chunk[it] }) continue
                val anchor = pageAt(0f)
                val within = if (anchor >= 0 && heights.isNotEmpty()) ((oy / scale) - tops[anchor]) / heights[anchor].coerceAtLeast(1f) else 0f
                for (k in chunk.indices) {
                    val i = from + k
                    if (d.ratios[i] != chunk[k]) { d.ratios[i] = chunk[k]; base.remove(i) }
                }
                relayout()
                if (anchor >= 0 && anchor < tops.size) oy = (tops[anchor] + within * heights[anchor]) * scale
                dropDetails()
                clamp()
                invalidate()
                sharpen()
            }
        }
    }

    // layout, in document units: the width of the view at scale 1
    private var docW = 0f
    private var tops = FloatArray(0)
    private var heights = FloatArray(0)
    private var total = 0f

    private var scale = 1f
    private var ox = 0f
    private var oy = 0f

    private val maxScale = 8f

    private val base = object : LruCache<Int, Bitmap>(baseBudget()) {
        override fun sizeOf(key: Int, value: Bitmap) = value.byteCount
    }
    private val pending = HashSet<Int>()

    // the pages on screen at the last drawing and the number of the layout, read by the thread that draws the pictures
    @Volatile private var firstSeen = 0
    @Volatile private var lastSeen = -1
    @Volatile private var layoutGen = 0

    private class Detail(val docRect: RectF, val scale: Float, val bitmap: Bitmap)

    private val details = HashMap<Int, Detail>()
    @Volatile private var detailGen = 0

    private val glyphs = HashMap<Int, List<Glyph>>()
    /** The pages whose characters are being read or wait their turn, with what a long press on each is to do then. */
    private val loading = HashMap<Int, (() -> Unit)?>()
    /** The pages a drag went past and left before their turn came, so not read. */
    private val leftBehind = HashSet<Int>()

    /** A place in the text: a page and a character on it. */
    private data class Pos(val page: Int, val idx: Int) : Comparable<Pos> {
        override fun compareTo(other: Pos) = if (page != other.page) page.compareTo(other.page) else idx.compareTo(other.idx)
    }

    private var selStart: Pos? = null
    private var selEnd: Pos? = null
    private val hasSelection get() = selStart != null && selEnd != null

    // 0 = nothing, 1 = the start handle, 2 = the end handle (the long press drags the end one)
    private var dragging = 0
    private var dragDX = 0f
    private var dragDY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var currentPage = -1

    private val handleR = 11f * density
    private var magnifier: Magnifier? = null

    private val bg = Paint().apply { color = Color.parseColor("#E9E6E1") }
    private val white = Paint().apply { color = Color.WHITE }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val highlight = Paint().apply { color = Color.parseColor("#55C05520") }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#C05520") }

    private val scroller = OverScroller(context)
    private var animator: ValueAnimator? = null

    private fun baseBudget(): Int = (Runtime.getRuntime().maxMemory() / 4).coerceAtMost(128L * 1024 * 1024).toInt()

    private fun reset() {
        base.evictAll()
        base.resize(baseBudget())
        pending.clear()
        dropDetails()
        glyphs.clear()
        loading.clear()
        leftBehind.clear()
        selStart = null
        selEnd = null
        dragging = 0
        pressed = false
        scale = 1f
        ox = 0f
        oy = 0f
        currentPage = -1
        relayout()
        invalidate()
        sharpen()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // keep the same place in the document when the screen turns
        val anchor = if (total > 0) (oy + oldh / 2f) / (total * scale) else 0f
        val drawnAt = docW
        relayout()
        // the pages keep their size when only the height changed, and so do their pictures
        if (docW != drawnAt) {
            base.evictAll()
            base.resize(baseBudget())
            dropDetails()
        }
        if (total > 0) oy = anchor * total * scale - h / 2f
        clamp()
        invalidate()
        sharpen()
    }

    private fun relayout() {
        layoutGen++
        val d = doc
        docW = min(width.toFloat(), pageLimit())
        if (d == null || docW <= 0f) {
            tops = FloatArray(0); heights = FloatArray(0); total = 0f
            return
        }
        val n = d.pageCount
        tops = FloatArray(n)
        heights = FloatArray(n)
        var y = 0f
        for (i in 0 until n) {
            tops[i] = y
            heights[i] = docW * d.ratios[i]
            y += heights[i] + gap
        }
        total = max(0f, y - gap)
        clamp()
    }

    /**
     * The widest a page stands at scale 1: the whole screen on a phone or a tablet held upright; on a wide screen a
     * width to read at, its middle, instead of letters blown up from side to side.
     */
    private fun pageLimit(): Float = max(840f * density, height / 1.414f)

    private fun clamp() {
        val vw = width.toFloat()
        val vh = height.toFloat()
        val contentW = docW * scale
        ox = if (contentW <= vw) (contentW - vw) / 2f else ox.coerceIn(0f, contentW - vw)
        val contentH = total * scale
        oy = if (contentH <= vh) (contentH - vh) / 2f else oy.coerceIn(0f, contentH - vh)
    }

    // ---------------- drawing ----------------

    private fun pageScreen(i: Int, out: RectF): RectF {
        out.set(-ox, tops[i] * scale - oy, docW * scale - ox, (tops[i] + heights[i]) * scale - oy)
        return out
    }

    /** The first page whose bottom (plus [slack]) reaches document y [y], by halving: a frame costs the same on page 1 and page 5000. */
    private fun firstEndingAt(y: Float, slack: Float): Int {
        var lo = 0
        var hi = tops.size - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (tops[mid] + heights[mid] + slack < y) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun visibleRange(): IntRange {
        if (tops.isEmpty()) return IntRange.EMPTY
        val top = (oy) / scale
        val bottom = (oy + height) / scale
        val first = firstEndingAt(top, 0f)
        var last = first
        while (last < tops.size - 1 && tops[last + 1] < bottom) last++
        return first..last
    }

    private val rect = RectF()
    private val dst = RectF()

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
        if (doc == null || tops.isEmpty()) return
        val range = visibleRange()
        firstSeen = range.first
        lastSeen = range.last
        for (i in range) {
            val r = pageScreen(i, rect)
            val b = base.get(i)
            if (b != null) canvas.drawBitmap(b, null, r, bitmapPaint) else {
                canvas.drawRect(r, white)
                requestBase(i)
            }
            if (needsDetail(i)) details[i]?.let { d ->
                dst.set(d.docRect.left * scale - ox, d.docRect.top * scale - oy, d.docRect.right * scale - ox, d.docRect.bottom * scale - oy)
                canvas.drawBitmap(d.bitmap, null, dst, bitmapPaint)
            }
            drawSelection(canvas, i, r)
        }
        // the neighbours are ready before they scroll in
        if (!range.isEmpty()) {
            makeRoom(range)
            if (range.first > 0) requestBase(range.first - 1)
            if (range.last < tops.size - 1) requestBase(range.last + 1)
        }
        drawHandles(canvas)
        val mid = pageAt(height / 2f)
        if (mid >= 0 && mid != currentPage) {
            currentPage = mid
            listener?.onPage(mid, tops.size)
        }
    }

    /** The range of characters of page [i] inside the selection, or null. */
    private fun rangeOn(i: Int): IntRange? {
        val a = selStart ?: return null
        val b = selEnd ?: return null
        if (i < a.page || i > b.page) return null
        val list = glyphs[i] ?: return null
        if (list.isEmpty()) return null
        val from = if (i == a.page) a.idx else 0
        val to = if (i == b.page) b.idx else list.size - 1
        return if (from <= to) from..to else null
    }

    private fun glyphScreen(g: Glyph, page: RectF, out: RectF): RectF {
        out.set(page.left + g.box.left * page.width(), page.top + g.box.top * page.height(), page.left + g.box.right * page.width(), page.top + g.box.bottom * page.height())
        return out
    }

    /** The selection drawn line by line: one even band per line, from its first selected character to its last. */
    private fun drawSelection(canvas: Canvas, i: Int, page: RectF) {
        val range = rangeOn(i) ?: return
        val list = glyphs[i] ?: return
        var k = range.first
        while (k <= range.last) {
            var top = list[k].box.top
            var bottom = list[k].box.bottom
            var left = list[k].box.left
            var right = list[k].box.right
            var j = k
            while (j < range.last) {
                val cur = list[j]
                val next = list[j + 1]
                if (cur.after == "\n") break
                // a character that does not overlap the line vertically starts a new line
                val overlap = minOf(bottom, next.box.bottom) - maxOf(top, next.box.top)
                if (overlap < 0.4f * minOf(bottom - top, next.box.bottom - next.box.top) || next.box.left < left) break
                j++
                top = minOf(top, next.box.top)
                bottom = maxOf(bottom, next.box.bottom)
                left = minOf(left, next.box.left)
                right = maxOf(right, next.box.right)
            }
            val pad = (bottom - top) * 0.15f
            dst.set(page.left + left * page.width(), page.top + (top - pad) * page.height(), page.left + right * page.width(), page.top + (bottom + pad) * page.height())
            canvas.drawRect(dst, highlight)
            k = j + 1
        }
    }

    /** Where the handles stand: the bottom left corner of the first character and the bottom right one of the last. */
    private fun handlePoint(pos: Pos, start: Boolean): Pair<Float, Float>? {
        val list = glyphs[pos.page] ?: return null
        val g = list.getOrNull(pos.idx) ?: return null
        val page = pageScreen(pos.page, RectF())
        glyphScreen(g, page, dst)
        return (if (start) dst.left else dst.right) to dst.bottom
    }

    private fun drawHandles(canvas: Canvas) {
        val a = selStart ?: return
        val b = selEnd ?: return
        handlePoint(a, true)?.let { (x, y) ->
            canvas.drawCircle(x - handleR, y + handleR, handleR, handlePaint)
            canvas.drawRect(x - handleR, y, x, y + handleR, handlePaint)
        }
        handlePoint(b, false)?.let { (x, y) ->
            canvas.drawCircle(x + handleR, y + handleR, handleR, handlePaint)
            canvas.drawRect(x, y, x + handleR, y + handleR, handlePaint)
        }
    }

    /** How large page [i]'s picture is against the page: 1, or less for a page so long that a whole picture of it is too much. */
    private fun pictureScale(i: Int): Float {
        val pixels = docW * heights[i]
        return if (pixels <= MAX_PIXELS) 1f else min(sqrt(MAX_PIXELS / pixels), MAX_SIDE / heights[i])
    }

    private fun pictureWidth(i: Int) = (docW * pictureScale(i)).toInt()

    private fun pictureHeight(i: Int) = (heights[i] * pictureScale(i)).toInt()

    /** Whether the picture of page [i] is too small for what is on screen, so its visible part is drawn on its own. */
    private fun needsDetail(i: Int) = scale > 1.01f || pictureScale(i) < 1f

    /** The pages on screen and their neighbours always fit: otherwise each one drawn throws another out, and they are drawn again without end. */
    private fun makeRoom(range: IntRange) {
        var bytes = 0L
        for (i in max(0, range.first - 1)..min(tops.size - 1, range.last + 1)) bytes += 4L * pictureWidth(i) * pictureHeight(i)
        if (bytes > base.maxSize()) base.resize(bytes.toInt())
    }

    private fun requestBase(i: Int) {
        val d = doc ?: return
        if (d.isClosed || i in pending || base.get(i) != null) return
        val w = pictureWidth(i)
        val h = pictureHeight(i)
        if (w <= 0 || h <= 0) return
        val gen = layoutGen
        // a page scrolled past before its turn is not drawn at all, so the one the pages stop at does not wait for it
        val wanted = { gen == layoutGen && i >= firstSeen - 1 && i <= lastSeen + 1 }
        pending += i
        scope.launch {
            try {
                val bmp = d.render(i, w, h, 0, 0, w, h, wanted = wanted)
                // a page whose real size came in while it was drawn is drawn again at that size
                if (bmp != null && doc === d && i < heights.size && pictureWidth(i) == w && pictureHeight(i) == h) base.put(i, bmp)
                // also when it was not drawn: if it is back on screen by now, the next drawing asks for it again
                invalidate()
            } catch (_: Exception) {
            } finally {
                pending -= i
            }
        }
    }

    private val detailTask = Runnable { renderDetails() }

    private fun scheduleDetails() {
        // the pages stopped: the bar over the selection comes back where the selection now is
        publishSelection()
        sharpen()
    }

    private fun sharpen() {
        removeCallbacks(detailTask)
        if (visibleRange().any { needsDetail(it) }) postDelayed(detailTask, 120) else dropDetails()
    }

    /** Also those still being drawn. */
    private fun dropDetails() {
        detailGen++
        details.clear()
    }

    /** The visible part of each page at the resolution of the screen, once the pages stop moving. */
    private fun renderDetails() {
        val d = doc ?: return
        val gen = ++detailGen
        val s = scale
        for (i in visibleRange()) {
            if (!needsDetail(i)) { details.remove(i); continue }
            val r = RectF(pageScreen(i, rect))
            val v = RectF(max(0f, r.left), max(0f, r.top), min(width.toFloat(), r.right), min(height.toFloat(), r.bottom))
            if (v.width() < 1f || v.height() < 1f) continue
            val docRect = RectF((v.left + ox) / s, (v.top + oy) / s, (v.right + ox) / s, (v.bottom + oy) / s)
            // what is on screen is sharp already: nothing moved, or by whole pixels inside what was drawn
            val drawn = details[i]
            if (drawn != null && drawn.scale == s && drawn.docRect.contains(docRect) &&
                wholePixels((docRect.left - drawn.docRect.left) * s) && wholePixels((docRect.top - drawn.docRect.top) * s)) continue
            val bw = v.width().toInt()
            val bh = v.height().toInt()
            val startX = (r.left - v.left).toInt()
            val startY = (r.top - v.top).toInt()
            val drawW = r.width().toInt()
            val drawH = r.height().toInt()
            scope.launch {
                try {
                    // the pages moved again while this waited its turn: it is not drawn at all
                    val bmp = d.render(i, bw, bh, startX, startY, drawW, drawH) { gen == detailGen } ?: return@launch
                    if (gen == detailGen && doc === d) {
                        details[i] = Detail(docRect, s, bmp)
                        invalidate()
                    }
                } catch (_: Exception) {
                }
            }
        }
        details.keys.retainAll(visibleRange().toSet())
    }

    private fun wholePixels(d: Float) = abs(d - d.roundToInt()) < 0.05f

    // ---------------- gestures ----------------

    private fun pageAt(y: Float): Int {
        if (tops.isEmpty()) return -1
        val docY = (y + oy) / scale
        return firstEndingAt(docY, gap / 2f)
    }

    private fun moveBy(dx: Float, dy: Float) {
        ox += dx
        oy += dy
        clamp()
        invalidate()
    }

    private fun zoomTo(s: Float, fx: Float, fy: Float) {
        val ns = s.coerceIn(1f, maxScale)
        val docX = (fx + ox) / scale
        val docY = (fy + oy) / scale
        scale = ns
        ox = docX * ns - fx
        oy = docY * ns - fy
        clamp()
        invalidate()
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomTo(scale * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) = scheduleDetails()
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (scaleDetector.isInProgress) return false
            moveBy(distanceX, distanceY)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (scaleDetector.isInProgress) return false
            val vh = height.toFloat()
            val contentH = total * scale
            val minY = if (contentH <= vh) oy.toInt() else 0
            val maxY = if (contentH <= vh) oy.toInt() else (contentH - vh).toInt()
            val narrow = docW * scale <= width
            scroller.fling(ox.toInt(), oy.toInt(), -velocityX.toInt(), -velocityY.toInt(),
                if (narrow) ox.toInt() else 0, if (narrow) ox.toInt() else (docW * scale - width).toInt(), minY, maxY)
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (hasSelection) clearSelection() else listener?.onTap()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val target = if (scale < 1.5f) 2.5f else 1f
            animateZoom(target, e.x, e.y)
            return true
        }

        override fun onLongPress(e: MotionEvent) = startSelection(e.x, e.y)
    })

    private fun animateZoom(target: Float, fx: Float, fy: Float) {
        animator?.cancel()
        val from = scale
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { zoomTo(from + (target - from) * (it.animatedValue as Float), fx, fy) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) = scheduleDetails()
            })
            start()
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            ox = scroller.currX.toFloat()
            oy = scroller.currY.toFloat()
            clamp()
            postInvalidateOnAnimation()
            if (scroller.isFinished) scheduleDetails()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true)
            animator?.cancel()
            removeCallbacks(detailTask)
            pressed = false
            if (hasSelection) grabHandle(event.x, event.y)
        }
        if (dragging != 0) {
            lastX = event.x
            lastY = event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> dragTo(event.x, event.y)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    endDrag()
                    // the long press that started the drag is over for the gesture detector too
                    val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    gestures.onTouchEvent(cancel)
                    cancel.recycle()
                }
            }
            return true
        }
        scaleDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            pressed = false
            if (scroller.isFinished) scheduleDetails()
            publishSelection()
        } else if (event.actionMasked == MotionEvent.ACTION_MOVE && hasSelection) {
            listener?.onSelection(null, 0f, 0f)
        }
        return true
    }

    // ---------------- selection ----------------

    private fun pointOnPage(page: Int, x: Float, y: Float): Pair<Float, Float> {
        val r = pageScreen(page, rect)
        return ((x - r.left) / r.width()) to ((y - r.top) / r.height())
    }

    private fun distance(g: Glyph, nx: Float, ny: Float): Float {
        val dx = if (nx < g.box.left) g.box.left - nx else if (nx > g.box.right) nx - g.box.right else 0f
        val dy = if (ny < g.box.top) g.box.top - ny else if (ny > g.box.bottom) ny - g.box.bottom else 0f
        return hypot(dx, dy)
    }

    private fun nearest(list: List<Glyph>, nx: Float, ny: Float): Int {
        var best = -1
        var bestD = Float.MAX_VALUE
        for ((k, g) in list.withIndex()) {
            val dx = if (nx < g.box.left) g.box.left - nx else if (nx > g.box.right) nx - g.box.right else 0f
            val dy = if (ny < g.box.top) g.box.top - ny else if (ny > g.box.bottom) ny - g.box.bottom else 0f
            // being on the right line matters more than being near the character
            val d = hypot(dx, dy * 3f)
            if (d < bestD) { bestD = d; best = k }
        }
        return best
    }

    /** The characters of [page]: its text layer, or OCR when the page is a picture. Null while they are read. */
    private fun glyphsOf(page: Int, then: (() -> Unit)? = null): List<Glyph>? {
        glyphs[page]?.let { return it }
        val d = doc ?: return null
        if (page in loading) {
            if (loading[page] == null) loading[page] = then
            return null
        }
        loading[page] = then
        scope.launch {
            var list: List<Glyph>? = try { d.glyphs(page) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
            if (list.isNullOrEmpty()) {
                listener?.onBusy(true)
                list = try {
                    val w = (docW * 2f).coerceIn(1600f, 2480f).toInt()
                    val h = (w * d.ratios[page]).toInt().coerceAtMost(w * 4)
                    Ocr.glyphs(context) { if (withContext(Dispatchers.Main) { textWanted(page) }) d.render(page, w, h, 0, 0, w, h, shown = false) else null }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                } finally {
                    listener?.onBusy(false)
                }
            }
            if (doc !== d) return@launch
            val done = loading.remove(page)
            // not read, as nobody needed it when its turn came: asked for again, it is read then
            if (list == null) { leftBehind += page; return@launch }
            leftBehind -= page
            glyphs[page] = list
            invalidate()
            done?.invoke()
        }
        return null
    }

    /**
     * Whether the characters of [page] are still needed when their turn comes: a long press waits for them, the selection
     * runs over the page or, while one of its ends is dragged, would run over it up to the pages the finger has reached.
     */
    private fun textWanted(page: Int): Boolean {
        if (loading[page] != null) return true
        val a = selStart ?: return false
        val b = selEnd ?: return false
        val seen = visibleRange()
        if (dragging != 0) return page >= min(a.page, seen.first) && page <= max(b.page, seen.last)
        return page in seen || page in a.page..b.page
    }

    private fun startSelection(x: Float, y: Float) {
        val page = pageAt(y)
        if (page < 0) return
        val (nx, ny) = pointOnPage(page, x, y)
        listener?.onLongPress()
        val pick = pick@{ list: List<Glyph> ->
            if (list.isEmpty()) { listener?.onNoText(); return@pick }
            val k = nearest(list, nx, ny)
            // nothing written where the finger pressed: no selection somewhere else on the page
            val g = list.getOrNull(k)
            if (g == null || distance(g, nx, ny) > 0.04f) { listener?.onNoText(); return@pick }
            val w = g.word
            var a = k
            var b = k
            while (a > 0 && list[a - 1].word == w) a--
            while (b < list.size - 1 && list[b + 1].word == w) b++
            selStart = Pos(page, a)
            selEnd = Pos(page, b)
            invalidate()
            // the finger that pressed now drags the end of the selection
            if (dragging == 0 && pressed) {
                dragging = 2
                dragDX = 0f
                dragDY = 0f
                showMagnifier(lastX, lastY)
            } else {
                publishSelection()
            }
        }
        pressed = true
        lastX = x
        lastY = y
        val list = glyphsOf(page) { glyphs[page]?.let { if (selStart == null) pick(it) } }
        if (list != null) pick(list)
    }

    private var pressed = false

    /** A finger that lands on a handle drags it instead of the pages. */
    private fun grabHandle(x: Float, y: Float) {
        val a = selStart ?: return
        val b = selEnd ?: return
        val reach = handleR * 2.6f
        handlePoint(b, false)?.let { (hx, hy) ->
            if (hypot(x - (hx + handleR), y - (hy + handleR)) < reach) { dragging = 2; dragDX = x - hx; dragDY = y - hy }
        }
        if (dragging == 0) handlePoint(a, true)?.let { (hx, hy) ->
            if (hypot(x - (hx - handleR), y - (hy + handleR)) < reach) { dragging = 1; dragDX = x - hx; dragDY = y - hy }
        }
        if (dragging != 0) {
            listener?.onSelection(null, 0f, 0f)
            showMagnifier(x, y)
        }
    }

    /** Moves the handle being dragged to the character under the finger, on whichever page it is. */
    private fun dragTo(x: Float, y: Float) {
        val tx = x - dragDX
        // the handle hangs under the text: aim at the line just above its corner
        val ty = y - dragDY - 6f * density
        val page = pageAt(ty.coerceIn(0f, height.toFloat()))
        val list = glyphsOf(page) ?: return
        if (list.isEmpty()) return
        val (nx, ny) = pointOnPage(page, tx, ty)
        val k = nearest(list, nx.coerceIn(-0.05f, 1.05f), ny.coerceIn(-0.05f, 1.05f))
        if (k < 0) return
        // a page left behind by an earlier drag is read before the selection runs over it, or its text would be missing
        val other = (if (dragging == 2) selStart else selEnd)!!.page
        val unread = leftBehind.filter { it in min(page, other)..max(page, other) }
        unread.forEach { glyphsOf(it) }
        if (unread.isNotEmpty()) return
        val p = Pos(page, k)
        if (dragging == 2) selEnd = p else selStart = p
        val a = selStart!!
        val b = selEnd!!
        if (a > b) {
            selStart = b
            selEnd = a
            dragging = if (dragging == 2) 1 else 2
        }
        showMagnifier(tx, ty)
        edgeScroll()
        invalidate()
    }

    private val edgeTask = object : Runnable {
        override fun run() {
            if (dragging == 0) return
            val zone = 56f * density
            val step = when {
                lastY < zone -> -(zone - lastY) / 3f
                lastY > height - zone -> (lastY - (height - zone)) / 3f
                else -> 0f
            }
            if (step != 0f) {
                val before = oy
                moveBy(0f, step)
                if (oy != before) dragTo(lastX, lastY)
                postOnAnimation(this)
            }
        }
    }

    /** Near the top or bottom edge the pages scroll on their own, so a selection can run across pages. */
    private fun edgeScroll() {
        removeCallbacks(edgeTask)
        postOnAnimation(edgeTask)
    }

    private fun endDrag() {
        dragging = 0
        pressed = false
        removeCallbacks(edgeTask)
        magnifier?.dismiss()
        publishSelection()
        // the pages may have scrolled under the finger
        sharpen()
    }

    private fun showMagnifier(x: Float, y: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val m = magnifier ?: (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Magnifier.Builder(this).setInitialZoom(1.6f).setSize((140 * density).toInt(), (48 * density).toInt()).setCornerRadius(2 * density).build()
        } else {
            @Suppress("DEPRECATION") Magnifier(this)
        }).also { magnifier = it }
        m.show(x.coerceIn(0f, width.toFloat()), y.coerceIn(0f, height.toFloat()))
    }

    private fun publishSelection() {
        if (dragging != 0) return
        val a = selStart ?: return
        val b = selEnd ?: return
        val pa = handlePoint(a, true)
        val pb = handlePoint(b, false)
        val top = pa?.let { (_, y) -> y - (glyphs[a.page]?.getOrNull(a.idx)?.let { g -> (g.box.bottom - g.box.top) * heights[a.page] * scale } ?: 0f) } ?: 0f
        val bottom = (pb?.second ?: height.toFloat()) + handleR * 2
        listener?.onSelection(selectedText(), top, bottom)
    }

    private fun selectedText(): String {
        val a = selStart ?: return ""
        val b = selEnd ?: return ""
        val sb = StringBuilder()
        for (p in a.page..b.page) {
            val list = glyphs[p] ?: continue
            if (list.isEmpty()) continue
            val from = if (p == a.page) a.idx else 0
            val to = if (p == b.page) b.idx else list.size - 1
            if (p > a.page && sb.isNotEmpty()) sb.append('\n')
            for (k in from..to) {
                sb.append(list[k].text)
                if (k < to) sb.append(list[k].after)
            }
        }
        return sb.toString()
    }

    /** Every character of the page the selection starts on. */
    fun selectPage() {
        val page = selStart?.page ?: return
        val list = glyphs[page] ?: return
        if (list.isEmpty()) return
        selStart = Pos(page, 0)
        selEnd = Pos(page, list.size - 1)
        invalidate()
        publishSelection()
    }

    /** Jumps to the top of page [i] (0-based), at the zoom it is at. */
    fun goToPage(i: Int) {
        if (tops.isEmpty()) return
        val p = i.coerceIn(0, tops.size - 1)
        scroller.forceFinished(true)
        animator?.cancel()
        oy = tops[p] * scale
        clamp()
        invalidate()
        scheduleDetails()
    }

    /** Out of sight: only the pages on screen are kept, to be there at once on return. */
    fun trim() {
        val seen = visibleRange()
        for (i in base.snapshot().keys) if (i !in seen) base.remove(i)
        doc?.trim()
        // drawn anew on return, which asks for the neighbours again
        invalidate()
    }

    fun clearSelection() {
        selStart = null
        selEnd = null
        invalidate()
        listener?.onSelection(null, 0f, 0f)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        scope.cancel()
    }
}
