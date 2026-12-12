package com.drdisagree.glasslayer.xposed.systemui

import com.drdisagree.glasslayer.xposed.hook.HookEnv
import com.drdisagree.glasslayer.xposed.hook.hookAllAfter
import com.drdisagree.glasslayer.xposed.hook.hookAllBefore
import java.util.concurrent.atomic.AtomicInteger

/**
 * TEMPORARY DIAGNOSTIC (probe 3) - not a feature. Remove by deleting this file and the
 * "QsControlProbe" line in SystemUiModule.installers.
 *
 * Tests the method-inlining theory. In probe 2, PanelTransitionAnimator.slide fired 268 times
 * while SecQSPanelComposeAdapter.setSlideFraction (a 14-instruction final method that slide calls)
 * fired 0 times although its hook was installed. The ART compiler can inline a tiny callee into its
 * caller, and a hook on the callee is then never reached. libxposed documents the remedy:
 * deoptimize the CALLER so it calls the hooked method again.
 *
 * This build hooks both methods exactly as before and additionally calls deoptimize on every
 * declared PanelTransitionAnimator.slide. If setSlideFraction now counts above zero, the theory is
 * confirmed (it was 0 without this). The counters are logged at container draw #150 and #600.
 */
object QsControlProbe {

    private const val CONTAINER = "${SystemUiModule.PACKAGE}.qs.QSContainerImpl"
    private const val ADAPTER = "${SystemUiModule.PACKAGE}.samsung.quicksetting.SecQSPanelComposeAdapter"
    private const val ANIMATOR = "${SystemUiModule.PACKAGE}.qs.animator.PanelTransitionAnimator"

    private val drawCount = AtomicInteger()
    private val slideCount = AtomicInteger()
    private val setSlideFractionCount = AtomicInteger()

    fun install(): Int {
        val container = HookEnv.findClass(CONTAINER)
        val adapter = HookEnv.findClass(ADAPTER)
        val animator = HookEnv.findClass(ANIMATOR)
        HookEnv.log("PROBE3 classes found: container=${container != null} adapter=${adapter != null} animator=${animator != null}")

        var hooks = 0

        hooks += animator.hookAllAfter("slide") { _, _ ->
            slideCount.incrementAndGet()
        }

        hooks += adapter.hookAllAfter("setSlideFraction") { _, _ ->
            setSlideFractionCount.incrementAndGet()
        }

        val deoptimized = animator?.declaredMethods
            ?.filter { it.name == "slide" }
            ?.map { method ->
                val ok = try {
                    HookEnv.module.deoptimize(method)
                } catch (_: Throwable) {
                    false
                }
                "${method.parameterTypes.size}args=$ok"
            }
        HookEnv.log("PROBE3 deoptimize(slide): ${deoptimized ?: "no class"}")

        hooks += container.hookAllBefore("dispatchDraw") { _ ->
            val n = drawCount.incrementAndGet()
            if (n == 150 || n == 600) {
                HookEnv.log("PROBE3 counters@draw#$n slide=${slideCount.get()} setSlideFraction=${setSlideFractionCount.get()}")
            }
        }

        return hooks
    }
}
