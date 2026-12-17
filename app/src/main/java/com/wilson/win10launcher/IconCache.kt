package com.wilson.win10launcher

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.LruCache
import java.util.concurrent.Executors

/**
 * Tile icons, loaded off the UI thread.
 *
 * getActivityIcon is a binder call plus a resource decode, and the icon mask
 * draws a fresh bitmap. Doing that inside onBindViewHolder made the grid
 * hitch every time a tile scrolled in or the screen came back from an app.
 * Now a bind only reads this cache. A miss is filled on a background thread
 * and handed back to the view that asked, if it still shows the same tile.
 */
object IconCache {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "ashlar-icons")
    }

    /** Masked icons, by component, shape and pixel size. */
    private val shaped = LruCache<String, Drawable.ConstantState>(160)
    /** Keys already queued, so a fast scroll doesn't queue one icon ten times. */
    private val pending = HashSet<String>()
    private val waiting = HashMap<String, MutableList<(Drawable?) -> Unit>>()

    private fun key(pkg: String, cls: String, shape: String, size: Int) = "$pkg/$cls|$shape|$size"

    /** A ready icon, or null. Never blocks. */
    fun peek(ctx: Context, pkg: String, cls: String, shape: String, size: Int): Drawable? =
        shaped.get(key(pkg, cls, shape, size))?.newDrawable(ctx.resources)

    /** Load in the background. [done] runs on the UI thread. */
    fun load(ctx: Context, pkg: String, cls: String, shape: String, size: Int, done: (Drawable?) -> Unit) {
        val k = key(pkg, cls, shape, size)
        shaped.get(k)?.let {
            done(it.newDrawable(ctx.resources))
            return
        }
        waiting.getOrPut(k) { ArrayList(2) }.add(done)
        if (!pending.add(k)) return
        val app = ctx.applicationContext
        worker.execute {
            val made = build(app, pkg, cls, shape, size)
            main.post {
                pending.remove(k)
                made?.constantState?.let { shaped.put(k, it) }
                val list = waiting.remove(k) ?: return@post
                for (cb in list) cb(made?.constantState?.newDrawable(app.resources) ?: made)
            }
        }
    }

    /** Warm the cache for a set of tiles before they are bound. */
    fun warm(ctx: Context, tiles: List<Tile>, shape: String, sizeOf: (Tile) -> Int) {
        for (t in tiles) {
            if (t.isClock()) continue
            val size = sizeOf(t)
            if (size <= 0) continue
            if (shaped.get(key(t.pkg, t.cls, shape, size)) != null) continue
            load(ctx, t.pkg, t.cls, shape, size) {}
        }
    }

    /** Icons changed on disk, for example an app update. */
    fun clear() {
        shaped.evictAll()
    }

    private fun build(ctx: Context, pkg: String, cls: String, shape: String, size: Int): Drawable? {
        return try {
            val raw = ctx.packageManager.getActivityIcon(ComponentName(pkg, cls))
            IconMasks.apply(ctx.resources, raw, shape, size)
        } catch (e: Exception) {
            null
        }
    }
}
