package com.drdisagree.glasslayer.xposed.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import com.drdisagree.glasslayer.xposed.hook.HookEnv
import com.drdisagree.glasslayer.xposed.hook.hookAllAfter
import com.drdisagree.glasslayer.xposed.hook.hookAllBefore
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger

/**
 * TEMPORARY DIAGNOSTIC (probe 2) - not a feature. Remove by deleting this file and the single
 * "QsControlProbe" line in SystemUiModule.installers.
 *
 * Probe 1 showed that a plain View draw hook on QSContainerImpl.dispatchDraw works in Quick
 * Settings, and that all of Samsung's QS UI is one AndroidComposeView inside that container.
 * This probe answers: where does each panel/tile sit, and can we read that?
 *
 *  1. Every ~250 ms it reads Compose's semantics tree by reflection (AndroidComposeView
 *     .semanticsOwner -> unmerged root node -> children -> boundsInRoot) and draws a coloured
 *     outline behind the container for each node found (colour = tree depth). One screenshot
 *     shows which tiles/containers are reachable. It also logs a one-line dump (id, depth,
 *     bounds, semantics property names) at draw #30, #120 and #400.
 *  2. It counts PanelTransitionAnimator.slide against SecQSPanelComposeAdapter.setSlideFraction
 *     (slide calls setSlideFraction). Both counts are printed in the dump line: if slide fires
 *     and setSlideFraction never does, hooks on that kind of method are being bypassed.
 *
 * Reflection uses names confirmed to exist in the One UI 8.5 SystemUI build. Any failure
 * disables the semantics part and logs once. HookReporter keeps only the last 80 log lines,
 * so output is kept to a handful of lines.
 */
object QsControlProbe {

    private const val CONTAINER = "${SystemUiModule.PACKAGE}.qs.QSContainerImpl"
    private const val ADAPTER = "${SystemUiModule.PACKAGE}.samsung.quicksetting.SecQSPanelComposeAdapter"
    private const val ANIMATOR = "${SystemUiModule.PACKAGE}.qs.animator.PanelTransitionAnimator"
    private const val COMPOSE_VIEW = "androidx.compose.ui.platform.AndroidComposeView"

    private const val MAX_NODES = 60
    private const val MAX_DEPTH = 12
    private const val REFRESH_MS = 250L

    private class Box(
        val depth: Int,
        val id: Int,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val props: String
    )

    private val drawCount = AtomicInteger()
    private val slideCount = AtomicInteger()
    private val slideFractionCount = AtomicInteger()

    @Volatile
    private var boxes: List<Box> = emptyList()
    private var lastRefresh = 0L
    private var composeRef: WeakReference<View>? = null
    private var semanticsDisabled = false

    private val strokes = intArrayOf(Color.MAGENTA, Color.CYAN, Color.YELLOW, Color.GREEN).map { stroke ->
        Paint().apply {
            color = stroke
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
    }

    fun install(): Int {
        val container = HookEnv.findClass(CONTAINER)
        val adapter = HookEnv.findClass(ADAPTER)
        val animator = HookEnv.findClass(ANIMATOR)
        HookEnv.log("PROBE2 classes found: container=${container != null} adapter=${adapter != null} animator=${animator != null}")

        var hooks = 0

        hooks += container.hookAllBefore("dispatchDraw") { chain ->
            val view = chain.thisObject as? View ?: return@hookAllBefore
            val canvas = chain.args.firstOrNull() as? Canvas ?: return@hookAllBefore
            val n = drawCount.incrementAndGet()

            val now = SystemClock.uptimeMillis()
            if (!semanticsDisabled && now - lastRefresh >= REFRESH_MS) {
                lastRefresh = now
                try {
                    refresh(view)
                } catch (throwable: Throwable) {
                    semanticsDisabled = true
                    HookEnv.log("PROBE2 semantics refresh failed, disabled", throwable)
                }
            }

            for (box in boxes) {
                canvas.drawRect(box.left, box.top, box.right, box.bottom, strokes[box.depth % strokes.size])
            }
            if (n == 30 || n == 120 || n == 400) dump(n, view)
        }

        hooks += animator.hookAllAfter("slide") { _, _ ->
            slideCount.incrementAndGet()
        }

        hooks += adapter.hookAllAfter("setSlideFraction") { _, _ ->
            slideFractionCount.incrementAndGet()
        }

        return hooks
    }

    private fun refresh(container: View) {
        val compose = findCompose(container) ?: return
        val owner = field(compose, "semanticsOwner") ?: error("no semanticsOwner field")
        val root = call(owner, "getUnmergedRootSemanticsNode") ?: error("no unmerged root node")

        val composeLoc = IntArray(2)
        val containerLoc = IntArray(2)
        compose.getLocationInWindow(composeLoc)
        container.getLocationInWindow(containerLoc)
        val dx = (composeLoc[0] - containerLoc[0]).toFloat()
        val dy = (composeLoc[1] - containerLoc[1]).toFloat()

        val found = ArrayList<Box>()

        fun walk(node: Any, depth: Int) {
            if (found.size >= MAX_NODES || depth > MAX_DEPTH) return
            val rect = call(node, "getBoundsInRoot")
            if (rect != null) {
                val left = field(rect, "left") as? Float
                val top = field(rect, "top") as? Float
                val right = field(rect, "right") as? Float
                val bottom = field(rect, "bottom") as? Float
                if (left != null && top != null && right != null && bottom != null) {
                    found.add(
                        Box(
                            depth,
                            (field(node, "id") as? Int) ?: -1,
                            left + dx, top + dy, right + dx, bottom + dy,
                            propertyNames(node)
                        )
                    )
                }
            }
            val children = call(node, "getChildren\$ui_release", false, false) as? List<*> ?: return
            for (child in children) {
                if (child != null) walk(child, depth + 1)
            }
        }

        walk(root, 0)
        boxes = found
    }

    private fun propertyNames(node: Any): String {
        val config = call(node, "getConfig") ?: return ""
        val iterator = call(config, "iterator") as? Iterator<*> ?: return ""
        val names = ArrayList<String>()
        while (iterator.hasNext() && names.size < 6) {
            val entry = iterator.next() as? Map.Entry<*, *> ?: continue
            val key = entry.key ?: continue
            names.add((field(key, "name") as? String) ?: key.toString().take(24))
        }
        return names.joinToString(",")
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

    private fun dump(n: Int, view: View) {
        val out = StringBuilder("PROBE2 sem@#").append(n)
            .append(" draw=").append(drawCount.get())
            .append(" slide=").append(slideCount.get())
            .append(" setSlideFraction=").append(slideFractionCount.get())
            .append(" nodes=").append(boxes.size)
            .append(" container=").append(view.width).append('x').append(view.height).append(':')
        for (box in boxes) {
            out.append(" | ").append(box.depth).append(' ').append(box.id)
                .append(" [").append(box.left.toInt()).append(',').append(box.top.toInt())
                .append(',').append(box.right.toInt()).append(',').append(box.bottom.toInt())
                .append("] ").append(box.props)
        }
        HookEnv.log(out.toString())
    }

    private fun field(target: Any, name: String): Any? {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            try {
                val field = type.getDeclaredField(name)
                field.isAccessible = true
                return field.get(target)
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        return null
    }

    private fun call(target: Any, name: String, vararg args: Any?): Any? {
        var type: Class<*>? = target.javaClass
        while (type != null) {
            for (method in type.declaredMethods) {
                if (method.name == name && method.parameterTypes.size == args.size) {
                    method.isAccessible = true
                    return method.invoke(target, *args)
                }
            }
            type = type.superclass
        }
        return null
    }
}
