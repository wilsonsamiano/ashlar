package com.wilson.win10launcher

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView

/**
 * Packs tiles into a fixed column grid, filling holes.
 * A small tile is 2x2 cells and a medium tile is 4x4, so four small
 * tiles sit in the square one medium tile would take. GridLayoutManager
 * never does that — it leaves the space under a short tile empty.
 */
class TileLayoutManager(
    private val cols: Int,
    private val spanOf: (Int) -> Int,
    private val rowsOf: (Int) -> Int,
    private val originOf: (Int) -> Pair<Int, Int>? = { null },
    private val appendAtEnd: (Int) -> Boolean = { false }
) : RecyclerView.LayoutManager() {

    private val slots = ArrayList<Rect>()
    private val showingScratch = HashSet<Int>()
    private var scrollOffset = 0
    /** Length of the grid along the scroll direction. */
    private var contentExtent = 0
    /** Pixels the tiles are pulled past the edge. Positive moves them down, or right. */
    private var bungee = 0
    private var pull = 0f
    private var spring: android.animation.ValueAnimator? = null
    var allowBungee = false
    /** Landscape pans the same arrangement sideways. Portrait stays vertical. */
    var horizontal = false
        private set
    private var rowsPerPage = 1
    private val visualToRaw = HashMap<Int, Int>()

    fun hasBungee() = bungee != 0 || pull != 0f

    fun cancelSpring() {
        spring?.cancel()
        spring = null
    }

    /** Rubber-band back to the edge, with a little overshoot. */
    fun settleBungee() {
        if (!hasBungee()) return
        if (spring?.isRunning == true) return
        val from = bungee
        pull = 0f
        spring = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 480
            interpolator = android.view.animation.OvershootInterpolator(1.35f)
            // Slide the tiles that are already on screen. A requestLayout per
            // frame re-measured and re-placed every tile 60 times a second.
            addUpdateListener {
                val t = it.animatedValue as Float
                val next = (from * (1f - t)).toInt()
                if (next != bungee) {
                    offsetAlong(next - bungee)
                    bungee = next
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (bungee != 0) offsetAlong(-bungee)
                    bungee = 0
                    pull = 0f
                    spring = null
                }
            })
            start()
        }
    }

    override fun generateDefaultLayoutParams(): RecyclerView.LayoutParams {
        return RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    override fun canScrollVertically() = !horizontal

    override fun canScrollHorizontally() = horizontal

    override fun supportsPredictiveItemAnimations() = false

    /** The tile under the finger. Layout must not scrap it or the drag dies. */
    var held: View? = null

    override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        if (itemCount == 0) {
            detachAndScrapAttachedViews(recycler)
            slots.clear()
            contentExtent = 0
            scrollOffset = 0
            return
        }
        if (state.isPreLayout || width <= 0 || height <= 0) return
        val land = width > height
        if (land != horizontal) {
            horizontal = land
            scrollOffset = 0
            bungee = 0
            pull = 0f
        }
        val keep = held
        val keepX = keep?.translationX ?: 0f
        val keepY = keep?.translationY ?: 0f
        var i = childCount - 1
        while (i >= 0) {
            if (getChildAt(i) !== keep) detachAndScrapViewAt(i, recycler)
            i--
        }
        pack()
        val maxScroll = (contentExtent - viewport()).coerceAtLeast(0)
        if (scrollOffset > maxScroll) scrollOffset = maxScroll
        if (scrollOffset < 0) scrollOffset = 0
        fill(recycler)
        keep?.translationX = keepX
        keep?.translationY = keepY
        keep?.bringToFront()
    }

    override fun scrollVerticallyBy(
        dy: Int,
        recycler: RecyclerView.Recycler,
        state: RecyclerView.State
    ): Int = if (horizontal) 0 else scrollBy(dy, recycler)

    override fun scrollHorizontallyBy(
        dx: Int,
        recycler: RecyclerView.Recycler,
        state: RecyclerView.State
    ): Int = if (!horizontal) 0 else scrollBy(dx, recycler)

    private fun scrollBy(delta: Int, recycler: RecyclerView.Recycler): Int {
        if (delta == 0 || itemCount == 0) return 0
        val view = viewport()
        val maxScroll = (contentExtent - view).coerceAtLeast(0)
        if (allowBungee && (bungee != 0 || pull != 0f)) {
            spring?.cancel()
            spring = null
            pull -= delta
            val sameSide = (bungee > 0 && pull > 0f) || (bungee < 0 && pull < 0f)
            if (!sameSide) {
                offsetAlong(-bungee)
                val rest = (-pull).toInt()
                bungee = 0
                pull = 0f
                if (rest != 0) scrollBy(rest, recycler)
                return delta
            }
            val next = resist(pull)
            offsetAlong(next - bungee)
            bungee = next
            return delta
        }
        val travel = when {
            delta > 0 -> delta.coerceAtMost(maxScroll - scrollOffset)
            else -> delta.coerceAtLeast(-scrollOffset)
        }
        if (allowBungee && travel != delta) {
            if (travel != 0) {
                scrollOffset += travel
                offsetAlong(-travel)
                fill(recycler)
            }
            pull = -(delta - travel).toFloat()
            val next = resist(pull)
            offsetAlong(next - bungee)
            bungee = next
            return delta
        }
        if (travel == 0) return 0
        scrollOffset += travel
        offsetAlong(-travel)
        fill(recycler)
        return travel
    }

    /**
     * Tell RecyclerView which tiles are about to scroll in, so it binds them
     * between frames instead of in the middle of one.
     */
    override fun collectAdjacentPrefetchPositions(
        dx: Int,
        dy: Int,
        state: RecyclerView.State,
        layoutPrefetchRegistry: RecyclerView.LayoutManager.LayoutPrefetchRegistry
    ) {
        val delta = if (horizontal) dx else dy
        if (delta == 0 || slots.isEmpty() || viewport() <= 0) return
        val reach = viewport() / 2
        val near: Int
        val far: Int
        if (delta > 0) {
            near = scrollOffset + viewport()
            far = near + delta + reach
        } else {
            far = scrollOffset
            near = far + delta - reach
        }
        val count = minOf(slots.size, state.itemCount)
        for (pos in 0 until count) {
            val slot = slots[pos]
            val slotStart = if (horizontal) slot.left else slot.top
            val slotEnd = if (horizontal) slot.right else slot.bottom
            if (slotEnd <= near || slotStart >= far) continue
            val edge = if (delta > 0) slotStart - (scrollOffset + viewport()) else scrollOffset - slotEnd
            layoutPrefetchRegistry.addPosition(pos, edge.coerceAtLeast(0))
        }
    }

    private fun resist(raw: Float): Int {
        val max = (viewport() / 2.2f).coerceAtLeast(1f)
        val sign = if (raw < 0f) -1f else 1f
        val dist = kotlin.math.abs(raw)
        val eased = max * (1f - 1f / (1f + dist / (max * 0.5f)))
        return (sign * eased).toInt()
    }

    override fun computeVerticalScrollOffset(state: RecyclerView.State) = if (horizontal) 0 else scrollOffset

    override fun computeVerticalScrollRange(state: RecyclerView.State) = if (horizontal) 0 else contentExtent

    override fun computeVerticalScrollExtent(state: RecyclerView.State) = if (horizontal) 0 else height

    override fun computeHorizontalScrollOffset(state: RecyclerView.State) = if (horizontal) scrollOffset else 0

    override fun computeHorizontalScrollRange(state: RecyclerView.State) = if (horizontal) contentExtent else 0

    override fun computeHorizontalScrollExtent(state: RecyclerView.State) = if (horizontal) width else 0

    /** Cell under a dragged tile's top-left, in grid coordinates. */
    fun cellAt(viewLeft: Float, viewTop: Float): Pair<Int, Int> {
        val contentW = width - paddingLeft - paddingRight
        val cell = if (contentW > 0) contentW / cols else 1
        val col = kotlin.math.round((viewLeft - paddingLeft) / cell).toInt()
        val row = kotlin.math.round((viewTop + scrollOffset - paddingTop) / cell).toInt()
        if (!horizontal) return col.coerceAtLeast(0) to row.coerceAtLeast(0)
        val gridX = kotlin.math.round((viewLeft + scrollOffset - paddingLeft) / cell.toFloat()).toInt().coerceAtLeast(0)
        val local = kotlin.math.round((viewTop - paddingTop) / cell.toFloat()).toInt().coerceAtLeast(0)
        val page = gridX / cols
        val visual = page * rowsPerPage + local
        val raw = visualToRaw[visual] ?: visual
        return (gridX % cols) to raw.coerceAtLeast(0)
    }

    private fun pack() {
        slots.clear()
        val contentW = width - paddingLeft - paddingRight
        if (contentW <= 0) return
        val cell = contentW / cols
        val used = HashSet<Long>()
        fun free(c: Int, r: Int, w: Int, h: Int): Boolean {
            if (c + w > cols) return false
            for (y in r until r + h) {
                for (x in c until c + w) {
                    if ((y.toLong() * cols + x) in used) return false
                }
            }
            return true
        }
        val colOf = IntArray(itemCount)
        val rowOf = IntArray(itemCount)
        val wOf = IntArray(itemCount)
        val hOf = IntArray(itemCount)
        var depth = 0
        for (i in 0 until itemCount) {
            val w = spanOf(i).coerceIn(1, cols)
            val h = rowsOf(i).coerceAtLeast(1)
            val saved = if (appendAtEnd(i)) null else originOf(i)
            var row = if (appendAtEnd(i)) depth else 0
            var col = 0
            if (saved != null) {
                col = saved.first.coerceIn(0, (cols - w).coerceAtLeast(0))
                row = saved.second.coerceAtLeast(0)
                for (y in row until row + h) {
                    for (x in col until col + w) used.add(y.toLong() * cols + x)
                }
            } else {
                var found = false
                val limit = row + itemCount * (h + 2) + 8
                while (!found && row < limit) {
                    var c = 0
                    while (c <= cols - w) {
                        if (free(c, row, w, h)) {
                            for (y in row until row + h) {
                                for (x in c until c + w) used.add(y.toLong() * cols + x)
                            }
                            col = c
                            found = true
                            break
                        }
                        c++
                    }
                    if (!found) row++
                }
            }
            colOf[i] = col
            rowOf[i] = row
            wOf[i] = w
            hOf[i] = h
            if (row + h > depth) depth = row + h
        }
        visualToRaw.clear()
        val shiftAt = HashMap<Int, Int>()
        if (horizontal) {
            val usableH = (height - paddingTop - paddingBottom).coerceAtLeast(cell)
            rowsPerPage = (usableH / cell).coerceAtLeast(1)
            val heightAtRow = HashMap<Int, Int>()
            for (i in 0 until itemCount) {
                val prev = heightAtRow[rowOf[i]] ?: 0
                if (hOf[i] > prev) heightAtRow[rowOf[i]] = hOf[i]
            }
            var shift = 0
            for (raw in heightAtRow.keys.sorted()) {
                val h = heightAtRow[raw] ?: 1
                val local = (raw + shift) % rowsPerPage
                if (h < rowsPerPage && local + h > rowsPerPage) shift += rowsPerPage - local
                shiftAt[raw] = shift
                visualToRaw[raw + shift] = raw
            }
        }
        var bottom = paddingTop
        var right = paddingLeft
        for (i in 0 until itemCount) {
            val col = colOf[i]
            val row = rowOf[i]
            val w = wOf[i]
            val h = hOf[i]
            val rect = if (horizontal) {
                val visual = row + (shiftAt[row] ?: 0)
                val page = visual / rowsPerPage
                val local = visual % rowsPerPage
                val left = paddingLeft + (page * cols + col) * cell
                val top = paddingTop + local * cell
                Rect(left, top, left + w * cell, top + h * cell)
            } else {
                val left = paddingLeft + col * cell
                val top = paddingTop + row * cell
                Rect(left, top, left + w * cell, top + h * cell)
            }
            slots.add(rect)
            if (rect.bottom > bottom) bottom = rect.bottom
            if (rect.right > right) right = rect.right
        }
        contentExtent = if (horizontal) right + paddingRight else bottom + paddingBottom
    }

    private fun viewport() = if (horizontal) width else height

    private fun offsetAlong(d: Int) {
        if (horizontal) offsetChildrenHorizontal(d) else offsetChildrenVertical(d)
    }

    private fun onScreen(slot: Rect, start: Int, end: Int): Boolean {
        return if (horizontal) slot.right > start && slot.left < end
        else slot.bottom > start && slot.top < end
    }

    private fun fill(recycler: RecyclerView.Recycler) {
        val start = scrollOffset
        val end = scrollOffset + viewport()
        var i = childCount - 1
        while (i >= 0) {
            val child = getChildAt(i) ?: break
            if (child === held) {
                i--
                continue
            }
            val pos = getPosition(child)
            val slot = slots.getOrNull(pos)
            if (slot == null || !onScreen(slot, start, end)) {
                removeAndRecycleView(child, recycler)
            }
            i--
        }
        val showing = showingScratch
        showing.clear()
        for (n in 0 until childCount) {
            showing.add(getPosition(getChildAt(n)!!))
        }
        for (pos in slots.indices) {
            if (pos in showing) continue
            val slot = slots[pos]
            if (!onScreen(slot, start, end)) continue
            val child = recycler.getViewForPosition(pos)
            addView(child)
            place(child, slot)
        }
    }

    private fun place(child: View, slot: Rect) {
        val lp = child.layoutParams as RecyclerView.LayoutParams
        val w = (slot.width() - lp.leftMargin - lp.rightMargin).coerceAtLeast(1)
        val h = (slot.height() - lp.topMargin - lp.bottomMargin).coerceAtLeast(1)
        child.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        val left = slot.left + lp.leftMargin + if (horizontal) bungee - scrollOffset else 0
        val t = slot.top + lp.topMargin + if (horizontal) 0 else bungee - scrollOffset
        layoutDecorated(child, left, t, left + child.measuredWidth, t + child.measuredHeight)
    }
}
