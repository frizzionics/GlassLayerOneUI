package com.drdisagree.glasslayer.xposed.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import com.drdisagree.glasslayer.data.source.PrefKeys
import com.drdisagree.glasslayer.xposed.glass.ComposeLiquidGlass
import com.drdisagree.glasslayer.xposed.hook.Guard
import com.drdisagree.glasslayer.xposed.hook.HookEnv
import com.drdisagree.glasslayer.xposed.hook.hookAllBefore
import java.lang.ref.WeakReference

/**
 * Glass behind Samsung's Quick Settings panel on One UI 8.5.
 *
 * Samsung's QS is a single AndroidComposeView inside QSContainerImpl, so there are no per-tile
 * Views and hooks on Compose functions were never effective on this build. Instead this hooks the
 * container's dispatchDraw (a plain View draw hook, the same mechanism as NotificationGlass),
 * reads where the panels are from Compose's semantics tree (see [ComposeSemantics]) and draws
 * glass behind the container's children. Samsung's own translucent fills draw on top.
 *
 * Containers are found by their Compose TestTag and each follows an existing GlassLayer surface:
 *   tile_layout_background            -> Tiles       (panel, plus a circle behind every tile)
 *   BrightBarWithTile, VolumeBarWithTile -> Brightness
 *   media_player_container            -> Media
 *   multisim_preferred_bar_container  -> Footer
 * Corner radii are estimates (see [Spec.radiusDp]); tile circles use their exact bounds.
 *
 * ComposeLiquidGlass keeps ONE rect per view and uses the union of those rects as the screen
 * area to capture for the backdrop. Drawing many pieces on one view would leave that rect at the
 * last piece, so a final zero-alpha piece covering everything drawn is issued: the renderer draws
 * nothing for alpha <= 0, but the view's rect (and therefore the capture area) covers every piece.
 */
object QsSemanticGlass {

    private const val CONTAINER = "${SystemUiModule.PACKAGE}.qs.QSContainerImpl"
    private const val COMPOSE_VIEW = "androidx.compose.ui.platform.AndroidComposeView"

    private const val TAG_PANEL = "tile_layout_background"

    private const val DISCOVERY_MS = 100L
    private const val MIN_ALPHA = 0.02f
    private const val MAX_DISCOVERY_LOGS = 3

    private const val KEY_TILE = 7100
    private const val KEY_UNION = 7999

    /** A container located by its Compose TestTag and the GlassLayer surface it follows. */
    private class Spec(
        val tag: String,
        val key: Int,
        val surfaceKey: String,
        val radiusDp: Float,
        val enabled: () -> Boolean
    )

    private val specs = listOf(
        Spec(TAG_PANEL, 7000, PrefKeys.TILES, 28f) { GlassConfig.tilesActive },
        Spec("BrightBarWithTile", 7001, PrefKeys.BRIGHTNESS, 36f) { GlassConfig.brightnessActive },
        Spec("VolumeBarWithTile", 7002, PrefKeys.BRIGHTNESS, 36f) { GlassConfig.brightnessActive },
        Spec("media_player_container", 7003, PrefKeys.MEDIA, 36f) { GlassConfig.mediaActive },
        Spec("multisim_preferred_bar_container", 7004, PrefKeys.FOOTER, 36f) { GlassConfig.footerActive }
    )

    private val wantedTags = specs.map { it.tag }.toSet()

    private var composeRef: WeakReference<View>? = null
    private var lastDiscovery = 0L
    private var containers: Map<String, Any> = emptyMap()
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
        if (!view.isShown || specs.none { it.enabled() }) return
        val compose = findCompose(view) ?: return
        val alpha = effectiveAlpha(compose, view)
        if (alpha <= MIN_ALPHA) return

        val now = SystemClock.uptimeMillis()
        if (now - lastDiscovery >= DISCOVERY_MS) {
            lastDiscovery = now
            discover(compose)
        }
        if (containers.isEmpty()) return

        val composeLocation = IntArray(2)
        val viewLocation = IntArray(2)
        compose.getLocationInWindow(composeLocation)
        view.getLocationInWindow(viewLocation)
        val dx = (composeLocation[0] - viewLocation[0]).toFloat()
        val dy = (composeLocation[1] - viewLocation[1]).toFloat()
        val density = view.resources.displayMetrics.density

        var unionLeft = Float.MAX_VALUE
        var unionTop = Float.MAX_VALUE
        var unionRight = -Float.MAX_VALUE
        var unionBottom = -Float.MAX_VALUE

        for (spec in specs) {
            if (!spec.enabled()) continue
            val node = containers[spec.tag] ?: continue
            val bounds = ComposeSemantics.rect(node) ?: continue
            val left = bounds[0] + dx
            val top = bounds[1] + dy
            val right = bounds[2] + dx
            val bottom = bounds[3] + dy
            val width = right - left
            val height = bottom - top
            if (width <= 0f || height <= 0f) continue

            val surface = GlassConfig.surface(spec.surfaceKey)
            val radius = minOf(spec.radiusDp * density, width / 2f, height / 2f)
            val drawn = ComposeLiquidGlass.drawView(
                view, canvas, left, top, width, height,
                FloatArray(8) { radius },
                surface.blurRadiusPx, Color.TRANSPARENT, surface.style, alpha, spec.key
            )
            if (spec.tag == TAG_PANEL) {
                frames++
                if (drawn) panelDrawn++ else panelPending++

                // Tiles outside the panel (hidden rows) exist in the semantics tree, so clip to it.
                val saved = canvas.save()
                canvas.clipRect(left, top, right, bottom)
                circles.forEachIndexed { index, tile ->
                    val tileBounds = ComposeSemantics.rect(tile) ?: return@forEachIndexed
                    val tileWidth = tileBounds[2] - tileBounds[0]
                    val tileHeight = tileBounds[3] - tileBounds[1]
                    if (tileWidth <= 0f || tileHeight <= 0f) return@forEachIndexed
                    val tileRadius = minOf(tileWidth, tileHeight) / 2f
                    ComposeLiquidGlass.drawView(
                        view, canvas, tileBounds[0] + dx, tileBounds[1] + dy, tileWidth, tileHeight,
                        FloatArray(8) { tileRadius },
                        surface.blurRadiusPx, Color.TRANSPARENT, surface.style, alpha, KEY_TILE + index
                    )
                }
                canvas.restoreToCount(saved)
            }

            unionLeft = minOf(unionLeft, left)
            unionTop = minOf(unionTop, top)
            unionRight = maxOf(unionRight, right)
            unionBottom = maxOf(unionBottom, bottom)
        }
        if (unionRight <= unionLeft || unionBottom <= unionTop) return

        val marker = GlassConfig.surface(PrefKeys.TILES)
        ComposeLiquidGlass.drawView(
            view, canvas, unionLeft, unionTop, unionRight - unionLeft, unionBottom - unionTop,
            FloatArray(8),
            marker.blurRadiusPx, Color.TRANSPARENT, marker.style, 0f, KEY_UNION
        )

        if (frames == 200 || frames == 1500) {
            HookEnv.log(
                "QSG stats frames=$frames panelDrawn=$panelDrawn panelPending=$panelPending " +
                    "containers=${containers.keys} tiles=${circles.size} alpha=$alpha"
            )
        }
    }

    private fun discover(compose: View) {
        val root = ComposeSemantics.root(compose)
        if (root == null) {
            containers = emptyMap()
            circles = emptyList()
            return
        }
        val found = ComposeSemantics.discover(root, wantedTags)
        containers = found.containers
        circles = found.circles

        val score = found.containers.size * 100 + found.circles.size
        if (score > bestScore && discoveryLogs < MAX_DISCOVERY_LOGS) {
            bestScore = score
            discoveryLogs++
            HookEnv.log("QSG discovery#$discoveryLogs containers=${found.containers.keys} tiles=${found.circles.size}")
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
            if (view is ViewGroup && depth < 8) {
                for (i in 0 until view.childCount) {
                    search(view.getChildAt(i), depth + 1)?.let { return it }
                }
            }
            return null
        }

        return search(root, 0)?.also { composeRef = WeakReference(it) }
    }
}
