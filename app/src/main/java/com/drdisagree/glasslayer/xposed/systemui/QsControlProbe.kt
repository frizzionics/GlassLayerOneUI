package com.drdisagree.glasslayer.xposed.systemui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
import com.drdisagree.glasslayer.xposed.hook.HookEnv
import com.drdisagree.glasslayer.xposed.hook.hookAllAfter
import com.drdisagree.glasslayer.xposed.hook.hookAllBefore
import java.util.concurrent.atomic.AtomicInteger

/**
 * TEMPORARY DIAGNOSTIC - not a feature. Remove by deleting this file and the single
 * "QsControlProbe" line in SystemUiModule.installers.
 *
 * Positive control for Quick Settings on One UI 8.5. Every earlier test hooked Samsung's
 * tile composables and never produced an on-screen effect, so it was unknown whether hooks
 * take effect in the QS area at all. This probe uses only mechanisms already proven on
 * this device:
 *  - a plain View draw hook (same technique as NotificationGlass hooking
 *    NotificationBackgroundView.onDraw) on QSContainerImpl.dispatchDraw, painting a
 *    translucent magenta rectangle behind the container's children;
 *  - log-only hooks on methods Samsung's own logs show running when QS opens.
 *
 * Reading the result:
 *  - magenta visible + "dispatchDraw" lines: View-level hooks work in QS, so the tile
 *    composable targets were the problem, not the hooking setup;
 *  - "dispatchDraw" lines but no magenta: hook fires, painting is covered or clipped;
 *  - no PROBE lines at all: hooks installed here do not take effect in QS.
 *
 * Log output is kept tiny on purpose: HookReporter keeps only the last 80 lines.
 */
object QsControlProbe {

    private const val CONTAINER = "${SystemUiModule.PACKAGE}.qs.QSContainerImpl"
    private const val ADAPTER = "${SystemUiModule.PACKAGE}.samsung.quicksetting.SecQSPanelComposeAdapter"
    private const val COMPOSE_HOST = "${SystemUiModule.PACKAGE}.samsung.quicksetting.SecQSPanelCompose"

    private const val MAX_TREE_NODES = 40
    private const val MAX_TREE_DEPTH = 6

    private val drawCount = AtomicInteger()
    private val slideCount = AtomicInteger()
    private val paint = Paint().apply { color = Color.argb(0x66, 0xFF, 0x00, 0xFF) }

    fun install(): Int {
        val container = HookEnv.findClass(CONTAINER)
        val adapter = HookEnv.findClass(ADAPTER)
        val composeHost = HookEnv.findClass(COMPOSE_HOST)
        HookEnv.log("PROBE classes found: container=${container != null} adapter=${adapter != null} composeHost=${composeHost != null}")

        var hooks = 0

        hooks += container.hookAllBefore("dispatchDraw") { chain ->
            val view = chain.thisObject as? View ?: return@hookAllBefore
            val canvas = chain.args.firstOrNull() as? Canvas ?: return@hookAllBefore
            canvas.drawRect(0f, 0f, view.width.toFloat(), view.height.toFloat(), paint)
            val n = drawCount.incrementAndGet()
            if (n == 1 || n == 30 || n % 500 == 0) {
                HookEnv.log("PROBE QSContainerImpl.dispatchDraw #$n size=${view.width}x${view.height} attached=${view.isAttachedToWindow}")
            }
            if (n == 1 || n == 30) describeTree(view, n)
        }

        hooks += container.hookAllAfter("onFinishInflate") { chain, _ ->
            HookEnv.log("PROBE QSContainerImpl.onFinishInflate fired, view=${chain.thisObject?.javaClass?.name}")
        }

        hooks += adapter.hookAllAfter("setSlideFraction") { chain, _ ->
            val n = slideCount.incrementAndGet()
            if (n == 1 || n % 50 == 0) {
                HookEnv.log("PROBE SecQSPanelComposeAdapter.setSlideFraction #$n value=${chain.args.firstOrNull()}")
            }
        }

        hooks += composeHost.hookAllAfter("attachComposeView") { _, _ ->
            HookEnv.log("PROBE SecQSPanelCompose.attachComposeView fired")
        }

        return hooks
    }

    private fun describeTree(root: View, n: Int) {
        val out = StringBuilder("PROBE tree@#").append(n).append(':')
        var nodes = 0

        fun walk(view: View, depth: Int) {
            if (nodes >= MAX_TREE_NODES || depth > MAX_TREE_DEPTH) return
            nodes++
            val name = view.javaClass.name
            out.append(" | ").append(depth).append(' ').append(name.substringAfterLast('.'))
                .append(' ').append(view.width).append('x').append(view.height)
            if (name.contains("ComposeView")) out.append(" [COMPOSE]")
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i), depth + 1)
            }
        }

        try {
            walk(root, 0)
            HookEnv.log(out.toString())
        } catch (throwable: Throwable) {
            HookEnv.log("PROBE tree walk failed", throwable)
        }
    }
}
