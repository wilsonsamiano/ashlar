package com.wilson.win10launcher

import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.GridView
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** All Apps page that lives next to Start, so a swipe can drag it with the finger. */
class AllAppsPanel(
    private val activity: AppCompatActivity,
    private val page: View,
    private val prefs: Prefs,
    private val onLaunch: (AppList.App, View) -> Unit,
    private val onPinned: () -> Unit
) {
    val list: RecyclerView = page.findViewById(R.id.appsList)
    private val search: EditText = page.findViewById(R.id.searchBox)
    private var all: List<AppList.App> = emptyList()
    private val adapter = AppsAdapter()
    private val icons = java.util.concurrent.ConcurrentHashMap<String, Drawable>()
    /** Icons with the mask already drawn, by app and shape. Filled off the UI thread. */
    private val masked = java.util.concurrent.ConcurrentHashMap<String, Drawable.ConstantState>()
    private val rowIconPx = (44 * activity.resources.displayMetrics.density).toInt()

    private fun maskedIcon(key: String, raw: Drawable, shape: String): Drawable {
        val mk = key + "|" + shape
        masked[mk]?.let { return it.newDrawable(activity.resources) }
        val copy = raw.constantState?.newDrawable(activity.resources) ?: raw
        val out = IconMasks.apply(activity.resources, copy, shape, rowIconPx)
        out.constantState?.let { masked[mk] = it }
        return out.constantState?.newDrawable(activity.resources) ?: out
    }

    fun bind() {
        val title = page.findViewById<TextView>(R.id.titleBar)
        title.text = "All apps"
        title.setTextColor(prefs.fgColor())
        page.setBackgroundColor(if (prefs.glassHome) 0xF206121C.toInt() else prefs.bgColor())
        paintSearchField(search, prefs.fgColor())
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = show(s?.toString().orEmpty())
        })
        search.isFocusable = true
        search.isFocusableInTouchMode = true
        list.layoutManager = LinearLayoutManager(activity)
        list.adapter = adapter
        list.itemAnimator = null
        list.setHasFixedSize(true)
        list.setItemViewCacheSize(24)
        (list.layoutManager as LinearLayoutManager).initialPrefetchItemCount = 8
        all = (AppList.get(activity.packageManager) + AppList.App(Tile.CLOCK_PKG, Tile.CLOCK_CLS, "Clock"))
            .sortedWith(compareBy({ it.label.lowercase() }, { it.pkg }))
        show("")
        preloadIcons()
    }

    private var seenSeq = Int.MIN_VALUE

    /**
     * Coming back to Start. Only re-scan the apps if something was installed,
     * removed, or updated. A full scan loads every label on a second thread,
     * and it used to start on every return, right on top of the unfold.
     * Otherwise just re-sort New and Most used, which is cheap.
     */
    fun resume() {
        val pm = activity.packageManager
        if (seenSeq == Int.MIN_VALUE || Prefs.packagesChangedSince(pm, seenSeq)) {
            reload()
        } else {
            val q = search.text?.toString().orEmpty().trim().lowercase()
            val filtered = if (q.isEmpty()) all else all.filter { it.label.lowercase().contains(q) }
            val rows = buildSections(filtered, q.isEmpty())
            if (rows != adapter.current()) adapter.submit(rows)
        }
    }

    /** Pull a fresh app list. Newly installed apps land in New until they are opened. */
    fun reload() {
        seenSeq = Prefs.packageSeq(activity.packageManager)
        IconCache.clear()
        AppList.refreshAsync(activity.packageManager) { fresh ->
            if (activity.isDestroyed) return@refreshAsync
            val next = (fresh + AppList.App(Tile.CLOCK_PKG, Tile.CLOCK_CLS, "Clock"))
                .sortedWith(compareBy({ it.label.lowercase() }, { it.pkg }))
            val q = search.text?.toString().orEmpty()
            val trimmed = q.trim().lowercase()
            val filtered = if (trimmed.isEmpty()) next else next.filter { it.label.lowercase().contains(trimmed) }
            val rows = buildSections(filtered, trimmed.isEmpty())
            val changed = next != all || rows != adapter.current()
            all = next
            if (changed) adapter.submit(rows)
            preloadIcons()
        }
    }

    private fun preloadIcons() {
        val apps = all
        val pm = activity.packageManager
        val shape = prefs.iconShape
        val missing = apps.filter { app ->
            val key = app.pkg + "\n" + app.cls
            !Tile.isClock(app.pkg, app.cls) && (!icons.containsKey(key) || !masked.containsKey(key + "|" + shape))
        }
        if (missing.isEmpty()) return
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            var n = 0
            for (app in missing) {
                val key = app.pkg + "\n" + app.cls
                try {
                    val raw = icons[key]
                        ?: pm.getActivityIcon(android.content.ComponentName(app.pkg, app.cls)).also { icons[key] = it }
                    // Draw the mask here too, so binding a row is only a lookup.
                    maskedIcon(key, raw, shape)
                } catch (_: Exception) {
                }
                n++
                if (n % 24 == 0) activity.runOnUiThread { if (!activity.isDestroyed) adapter.notifyDataSetChanged() }
            }
            if (n > 0) activity.runOnUiThread { if (!activity.isDestroyed) adapter.notifyDataSetChanged() }
        }.start()
    }

    fun hideKeyboard() {
        search.clearFocus()
        val imm = activity.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(page.windowToken, 0)
    }

    private fun show(query: String) {
        val q = query.trim().lowercase()
        val filtered = if (q.isEmpty()) all else all.filter { it.label.lowercase().contains(q) }
        adapter.submit(buildSections(filtered, q.isEmpty()))
    }

    private fun buildSections(apps: List<AppList.App>, grouped: Boolean): List<Row> {
        val rows = mutableListOf<Row>()
        if (grouped) {
            // Read the counts and the known set once. Asking per app parsed
            // the launch JSON hundreds of times on the UI thread.
            val known = prefs.knownAppSet()
            val self = activity.packageName
            val counts = prefs.launchCountMap()
            fun isNew(pkg: String) = known != null && pkg != self && pkg !in known
            val fresh = apps.filter { isNew(it.pkg) }
            val used = apps.filter { !isNew(it.pkg) && (counts[it.pkg] ?: 0) > 0 }
                .sortedWith(compareByDescending<AppList.App> { counts[it.pkg] ?: 0 }
                    .thenBy { it.label.lowercase() })
                .take(prefs.topAppCount)
            if (fresh.isNotEmpty()) {
                rows.add(Row.Header("New", null))
                fresh.forEach { rows.add(Row.Item(it)) }
            }
            if (used.isNotEmpty()) {
                rows.add(Row.Header("Most used", null))
                used.forEach { rows.add(Row.Item(it)) }
            }
        }
        var last = '\u0000'
        for (app in apps) {
            val letter = app.label.firstOrNull()?.uppercaseChar() ?: '#'
            val bucket = if (letter.isLetter()) letter else '#'
            if (bucket != last) {
                rows.add(Row.Header(bucket.toString(), bucket))
                last = bucket
            }
            rows.add(Row.Item(app))
        }
        return rows
    }

    private fun pin(app: AppList.App) {
        prefs.addTile(Tile(app.pkg, app.cls, app.label, Tile.MEDIUM))
        Toast.makeText(activity, "Pinned ${app.label}", Toast.LENGTH_SHORT).show()
        onPinned()
    }

    private fun menu(app: AppList.App, anchor: View) {
        val popup = PopupMenu(activity, anchor)
        popup.menu.add("Pin to Start")
        val uninstall = Uninstall.label(activity, app.pkg, app.cls)
        if (uninstall != null) popup.menu.add(uninstall)
        popup.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "Pin to Start" -> pin(app)
                "Uninstall", "Uninstall updates", "App info" ->
                    Uninstall.start(activity, app.pkg, app.label)
            }
            true
        }
        popup.setOnDismissListener { PressBeam.release(anchor) }
        popup.show()
    }

    private fun letters() {
        val letters = all.map {
            val c = it.label.firstOrNull()?.uppercaseChar() ?: '#'
            if (c.isLetter()) c else '#'
        }.distinct().sorted()
        val grid = GridView(activity).apply {
            numColumns = 5
            adapter = ArrayAdapter(activity, android.R.layout.simple_list_item_1, letters.map { it.toString() })
        }
        val dialog = AlertDialog.Builder(activity).setView(grid).create()
        grid.setOnItemClickListener { _, _, pos, _ ->
            val want = letters[pos]
            val idx = adapter.current().indexOfFirst { it is Row.Header && it.letter == want }
            if (idx >= 0) (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(idx, 0)
            dialog.dismiss()
        }
        dialog.show()
    }

    private sealed class Row {
        data class Header(val title: String, val letter: Char?) : Row()
        data class Item(val app: AppList.App) : Row()
    }

    private inner class AppsAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows: List<Row> = emptyList()
        /** Theme colors, read once per list instead of once per row. */
        private var ink = prefs.fgColor()
        private var accent = prefs.accentColor
        private var shape = prefs.iconShape
        fun submit(r: List<Row>) {
            rows = r
            ink = prefs.fgColor()
            accent = prefs.accentColor
            shape = prefs.iconShape
            notifyDataSetChanged()
        }
        fun current() = rows
        override fun getItemViewType(position: Int) = if (rows[position] is Row.Header) 0 else 1
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return if (viewType == 0) {
                HeaderVH(inf.inflate(R.layout.item_header, parent, false))
            } else {
                AppVH(inf.inflate(R.layout.item_app, parent, false)).also { vh ->
                    vh.itemView.isLongClickable = false
                    vh.itemView.setOnTouchListener { v, e ->
                        PressBeam.onTouch(v, vh.icon, e, accent) {
                            val app = vh.app ?: return@onTouch
                            menu(app, v)
                        }
                    }
                }
            }
        }
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            when (val r = rows[position]) {
                is Row.Header -> {
                    val vh = h as HeaderVH
                    vh.letter.text = r.title
                    vh.letter.setTextColor(android.graphics.Color.WHITE)
                    vh.box.setBackgroundColor(accent)
                    vh.itemView.setOnClickListener { if (r.letter != null) letters() }
                }
                is Row.Item -> {
                    val vh = h as AppVH
                    vh.app = r.app
                    vh.label.text = r.app.label
                    vh.label.setTextColor(ink)
                    val key = r.app.pkg + "\n" + r.app.cls
                    val raw = icons[key]
                    if (Tile.isClock(r.app.pkg, r.app.cls)) {
                        vh.icon.setImageResource(android.R.drawable.ic_lock_idle_alarm)
                        vh.icon.imageTintList = ColorStateList.valueOf(ink)
                    } else if (raw != null) {
                        vh.icon.imageTintList = null
                        vh.icon.setImageDrawable(maskedIcon(key, raw, shape))
                    } else {
                        vh.icon.imageTintList = null
                        vh.icon.setImageDrawable(null)
                    }
                    vh.itemView.setOnClickListener { onLaunch(r.app, vh.itemView) }
                    vh.itemView.setOnLongClickListener(null)
                }
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is AppVH) PressBeam.clear(holder.itemView)
        }
        inner class HeaderVH(v: View) : RecyclerView.ViewHolder(v) {
            val box: View = v.findViewById(R.id.headerBox)
            val letter: TextView = v.findViewById(R.id.headerLetter)
        }
        inner class AppVH(v: View) : RecyclerView.ViewHolder(v) {
            val icon: ImageView = v.findViewById(R.id.appIcon)
            val label: TextView = v.findViewById(R.id.appLabel)
            var app: AppList.App? = null
        }
    }
}

/** Search field that stays readable. The stock box is white, and dark theme text is white too. */
internal fun paintSearchField(search: android.widget.EditText, ink: Int) {
    val lightInk = android.graphics.Color.red(ink) > 160 &&
        android.graphics.Color.green(ink) > 160 &&
        android.graphics.Color.blue(ink) > 160
    val field = if (lightInk) 0xFF1A1A1A.toInt() else 0xFFFFFFFF.toInt()
    val hint = if (lightInk) 0xFFC6C6C6.toInt() else 0xFF555555.toInt()
    val line = if (lightInk) 0xFF6A6A6A.toInt() else 0xFFBDBDBD.toInt()
    val d = search.resources.displayMetrics.density
    search.setTextColor(ink)
    search.setHintTextColor(hint)
    search.backgroundTintList = null
    search.background = android.graphics.drawable.GradientDrawable().apply {
        setColor(field)
        cornerRadius = 2f * d
        setStroke((1f * d).toInt().coerceAtLeast(1), line)
    }
    if (android.os.Build.VERSION.SDK_INT >= 29) {
        search.textCursorDrawable = android.graphics.drawable.GradientDrawable().apply {
            setColor(ink)
            setSize((2f * d).toInt().coerceAtLeast(2), (18f * d).toInt())
        }
    }
}
