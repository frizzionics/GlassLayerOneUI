package com.drdisagree.glasslayer.xposed.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import com.drdisagree.glasslayer.data.source.PrefKeys
import com.drdisagree.glasslayer.xposed.glass.ComposeLiquidGlass
import com.drdisagree.glasslayer.xposed.hook.Guard
import com.drdisagree.glasslayer.xposed.hook.HookEnv
import com.drdisagree.glasslayer.xposed.hook.hookAllBefore
import java.lang.ref.WeakReference

/**
 * PROTOTYPE: glass behind Samsung's Quick Settings panel and tile circles on One UI 8.5.
 *
 * Samsung's QS is a single AndroidComposeView inside QSContainerImpl, so there are no per-tile
 * Views and hooks on Compose functions were never effective on this build. Instead this hooks the
 * container's dispatchDraw (a plain View draw hook, the same mechanism as NotificationGlass),
 * reads where the panel and tiles are from Compose's semantics tree (see [ComposeSemantics]) and
 * draws glass behind the container's children. Samsung's own translucent fills draw on top.
 *
 * Follows the existing "Tiles" surface toggle. Corner radius of the panel is an estimate
 * ([PANEL_RADIUS_DP]); tile circles use their exact bounds.
 *
 * ComposeLiquidGlass keeps ONE rect per view and uses the union of those rects as the screen
 * area to capture for the backdrop. Drawing many pieces on one view would leave that rect at the
 * last piece, so a final zero-alpha piece covering the whole panel is issued: the renderer draws
 * nothing for alpha <= 0, but the view's rect (and therefore the capture area) covers every tile.
 */
object QsSemanticGlass {

    private const val CONTAINER = "${SystemUiModule.PACKAGE}.qs.QSContainerImpl"
    private const val COMPOSE_VIEW = "androidx.compose.ui.platform.AndroidComposeView"

    private const val PANEL_RADIUS_DP = 28f
    private const val DISCOVERY_MS = 100L
    private const val MIN_ALPHA = 0.02f

    private const val KEY_PANEL = 7000
    private const val KEY_TILE = 7100
    private const val KEY_UNION = 7999
    private const val MAX_DISCOVERY_LOGS = 4

    private var composeRef: WeakReference<View>? = null
    private var lastDiscovery = 0L
    private var panel: Any? = null
    private var circles: List<Any> = emptyList()

    private var bestScore = -1
    private var discoveryLogs = 0
    private var frames = 0
    private var panelDrawn = 0
    private var panelPending = 0

    fun install(): Int {
        val container = HookEnv.findClass(CONTAINER)
        return container.hookAllBefore("dispatchDraw") { chain ->
            val view = chain.thisObject as? View ?: return@hookAllBefore
            val canvas = chain.args.firstOrNull() as? Canvas ?: return@hookAllBefore
            Guard.run("QsSemanticGlass.draw", Unit) { draw(view, canvas) }
        }
    }

    private fun draw(view: View, canvas: Canvas) {
        if (!GlassConfig.tilesActive || !view.isShown) return
        val compose = findCompose(view) ?: return
        val alpha = effectiveAlpha(compose, view)
        if (alpha <= MIN_ALPHA) return

        val now = SystemClock.uptimeMillis()
        if (now - lastDiscovery >= DISCOVERY_MS) {
            lastDiscovery = now
            discover(compose)
        }
        val panelNode = panel ?: return

        val composeLocation = IntArray(2)
        val viewLocation = IntArray(2)
        compose.getLocationInWindow(composeLocation)
        view.getLocationInWindow(viewLocation)
        val dx = (composeLocation[0] - viewLocation[0]).toFloat()
        val dy = (composeLocation[1] - viewLocation[1]).toFloat()

        val bounds = ComposeSemantics.rect(panelNode) ?: return
        val left = bounds[0] + dx
        val top = bounds[1] + dy
        val right = bounds[2] + dx
        val bottom = bounds[3] + dy
        val width = right - left
        val height = bottom - top
        if (width <= 0f || height <= 0f) return

        val surface = GlassConfig.surface(PrefKeys.TILES)
        val density = view.resources.displayMetrics.density
        val panelRadius = minOf(PANEL_RADIUS_DP * density, width / 2f, height / 2f)

        frames++
        val drawn = ComposeLiquidGlass.drawView(
            view, canvas, left, top, width, height,
            FloatArray(8) { panelRadius },
            surface.blurRadiusPx, Color.TRANSPARENT, surface.style, alpha, KEY_PANEL
        )
        if (drawn) panelDrawn++ else panelPending++

        // Tiles outside the panel (hidden rows) exist in the semantics tree, so clip to the panel.
        val saved = canvas.save()
        canvas.clipRect(left, top, right, bottom)
        circles.forEachIndexed { index, node ->
            val tile = ComposeSemantics.rect(node) ?: return@forEachIndexed
            val tileWidth = tile[2] - tile[0]
            val tileHeight = tile[3] - tile[1]
            if (tileWidth <= 0f || tileHeight <= 0f) return@forEachIndexed
            val radius = minOf(tileWidth, tileHeight) / 2f
            ComposeLiquidGlass.drawView(
                view, canvas, tile[0] + dx, tile[1] + dy, tileWidth, tileHeight,
                FloatArray(8) { radius },
                surface.blurRadiusPx, Color.TRANSPARENT, surface.style, alpha, KEY_TILE + index
            )
        }
        canvas.restoreToCount(saved)

        ComposeLiquidGlass.drawView(
            view, canvas, left, top, width, height,
            FloatArray(8),
            surface.blurRadiusPx, Color.TRANSPARENT, surface.style, 0f, KEY_UNION
        )

        if (frames == 200 || frames == 1500) {
            HookEnv.log(
                "QSG stats frames=$frames panelDrawn=$panelDrawn panelPending=$panelPending " +
                    "tiles=${circles.size} alpha=$alpha"
            )
        }
    }

    private fun discover(compose: View) {
        val root = ComposeSemantics.root(compose)
        if (root == null) {
            panel = null
            circles = emptyList()
            return
        }
        val found = ComposeSemantics.discover(root)
        panel = found.panel
        circles = found.circles

        val score = found.bigNodes.size * 100 + found.circles.size
        if (score > bestScore && discoveryLogs < MAX_DISCOVERY_LOGS) {
            bestScore = score
            discoveryLogs++
            HookEnv.log(
                "QSG discovery#$discoveryLogs panel=${found.panel != null} tiles=${found.circles.size} " +
                    "big=${found.bigNodes.size}: " + found.bigNodes.joinToString(" | ")
            )
        }
    }

    /** Product of view alphas from the Compose view up to (not including) the container. */
    private fun effectiveAlpha(compose: View, container: View): Float {
        var alpha = 1f
        var current: View? = compose
        while (current != null && current !== container) {
            alpha *= current.alpha
            current = current.parent as? View
        }
        return alpha.coerceIn(0f, 1f)
    }

    private fun findCompose(root: View): View? {
        composeRef?.get()?.let { if (it.isAttachedToWindow) return it }

        fun search(view: View, depth: Int): View? {
            if (view.javaClass.name == COMPOSE_VIEW) return view
            if (view is android.view.ViewGroup && depth < 8) {
                for (i in 0 until view.childCount) {
                    search(view.getChildAt(i), depth + 1)?.let { return it }
                }
            }
            return null
        }

        return search(root, 0)?.also { composeRef = WeakReference(it) }
    }
}
