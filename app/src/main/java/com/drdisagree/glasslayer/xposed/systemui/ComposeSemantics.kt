package com.drdisagree.glasslayer.xposed.systemui

import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Reads Jetpack Compose's semantics tree by reflection so views that host Compose content can
 * learn where its panels and tiles are on screen. Samsung's Quick Settings is one
 * AndroidComposeView, so there are no per-tile Views to hook.
 *
 * Names used (all confirmed present in the One UI 8.5 SystemUI build, R8 keeps them):
 *   AndroidComposeView.semanticsOwner (field)
 *   SemanticsOwner.getUnmergedRootSemanticsNode()
 *   SemanticsNode.getChildren$ui_release(Boolean, Boolean), getBoundsInRoot(), getConfig(), id (field)
 *   Rect.left/top/right/bottom (fields), SemanticsConfiguration.iterator(), SemanticsPropertyKey.name (field)
 *
 * Containers are found by their TestTag, which on One UI 8.5 is a resource id such as
 * "com.android.systemui:id/tile_layout_background". Tiles are found structurally (OnClick plus
 * ToggleableState, tile-sized) because their tags are not stable.
 *
 * Deliberately free of Android imports so it can be unit-tested on a plain JVM.
 * Sizes are compared against the root width, so thresholds scale with screen density.
 */
object ComposeSemantics {

    class NodeInfo(val props: List<String>, val tag: String?, val description: String?)

    class Discovery(
        /** Nodes whose TestTag (after "id/") is one of the requested tags, first match per tag. */
        val containers: Map<String, Any>,
        /** One node per tile whose bounds are the visible circle of that tile. */
        val circles: List<Any>,
        /** Compact descriptions of large nodes, for identifying other containers in logs. */
        val bigNodes: List<String>
    )

    private const val MAX_VISITED = 600
    private const val MAX_DEPTH = 14
    private const val MAX_BIG = 30
    private const val CIRCLE_SEARCH_DEPTH = 3

    private val fieldCache = HashMap<Class<*>, HashMap<String, Field?>>()
    private val methodCache = HashMap<Class<*>, HashMap<String, Method?>>()
    private val infoCache = HashMap<Int, NodeInfo>()

    fun root(composeView: Any): Any? {
        val owner = field(composeView, "semanticsOwner") ?: return null
        return call(owner, "getUnmergedRootSemanticsNode")
    }

    /** Bounds relative to the Compose root as [left, top, right, bottom], or null if unreadable. */
    fun rect(node: Any): FloatArray? {
        val rect = call(node, "getBoundsInRoot") ?: return null
        val left = field(rect, "left") as? Float ?: return null
        val top = field(rect, "top") as? Float ?: return null
        val right = field(rect, "right") as? Float ?: return null
        val bottom = field(rect, "bottom") as? Float ?: return null
        return floatArrayOf(left, top, right, bottom)
    }

    fun children(node: Any): List<Any> {
        val list = call(node, "getChildren\$ui_release", false, false) as? List<*> ?: return emptyList()
        return list.filterNotNull()
    }

    fun info(node: Any): NodeInfo {
        val id = field(node, "id") as? Int ?: -1
        if (id >= 0) infoCache[id]?.let { return it }

        val names = ArrayList<String>()
        var tag: String? = null
        var description: String? = null
        val config = call(node, "getConfig")
        val iterator = if (config != null) call(config, "iterator") as? Iterator<*> else null
        if (iterator != null) {
            while (iterator.hasNext() && names.size < 12) {
                val entry = iterator.next() as? Map.Entry<*, *> ?: continue
                val key = entry.key ?: continue
                val name = (field(key, "name") as? String) ?: key.toString().take(24)
                names.add(name)
                if (name == "TestTag") tag = entry.value as? String
                if (name == "ContentDescription") {
                    description = (entry.value as? List<*>)?.firstOrNull()?.toString()?.take(28)
                }
            }
        }
        val info = NodeInfo(names, tag, description)
        if (id >= 0) {
            if (infoCache.size > 2000) infoCache.clear()
            infoCache[id] = info
        }
        return info
    }

    fun discover(root: Any, wantedTags: Set<String>): Discovery {
        val rootRect = rect(root) ?: return Discovery(emptyMap(), emptyList(), emptyList())
        val unit = (rootRect[2] - rootRect[0]).coerceAtLeast(1f)

        val containers = LinkedHashMap<String, Any>()
        val circles = ArrayList<Any>()
        val big = ArrayList<String>()
        var visited = 0

        fun walk(node: Any, depth: Int) {
            if (visited >= MAX_VISITED || depth > MAX_DEPTH) return
            visited++
            val bounds = rect(node)
            if (bounds != null) {
                val width = bounds[2] - bounds[0]
                val height = bounds[3] - bounds[1]
                val info = info(node)
                val tag = info.tag?.substringAfter("id/")
                if (tag != null && tag in wantedTags && tag !in containers) containers[tag] = node
                if (width >= 0.45f * unit && height >= 0.09f * unit && big.size < MAX_BIG) {
                    big.add(describe(depth, node, bounds, info))
                }
                if (isTile(info, width, height, unit)) {
                    circleOf(node, unit)?.let { circles.add(it) }
                    return
                }
            }
            for (child in children(node)) walk(child, depth + 1)
        }

        walk(root, 0)
        return Discovery(containers, circles, big)
    }

    private fun isTile(info: NodeInfo, width: Float, height: Float, unit: Float): Boolean =
        info.props.contains("OnClick") && info.props.contains("ToggleableState") &&
            width in (0.12f * unit)..(0.4f * unit) && height in (0.09f * unit)..(0.3f * unit)

    /** The visible circle inside a tile: the smallest square node of plausible size below it. */
    private fun circleOf(tile: Any, unit: Float): Any? {
        var best: Any? = null
        var bestSize = Float.MAX_VALUE

        fun search(node: Any, depth: Int) {
            for (child in children(node)) {
                val bounds = rect(child)
                if (bounds != null) {
                    val width = bounds[2] - bounds[0]
                    val height = bounds[3] - bounds[1]
                    val square = kotlin.math.abs(width - height) <= 3f
                    if (square && width >= 0.08f * unit && width <= 0.2f * unit && width < bestSize) {
                        best = child
                        bestSize = width
                    }
                }
                if (depth + 1 < CIRCLE_SEARCH_DEPTH) search(child, depth + 1)
            }
        }

        search(tile, 0)
        return best
    }

    private fun describe(depth: Int, node: Any, bounds: FloatArray, info: NodeInfo): String {
        val id = field(node, "id") as? Int ?: -1
        val out = StringBuilder()
        out.append('d').append(depth).append(" id").append(id)
            .append(" [").append(bounds[0].toInt()).append(',').append(bounds[1].toInt())
            .append(',').append(bounds[2].toInt()).append(',').append(bounds[3].toInt()).append(']')
        if (info.tag != null) out.append(" tag=").append(info.tag)
        if (info.description != null) out.append(" desc=").append(info.description)
        out.append(" {").append(info.props.take(6).joinToString(",")).append('}')
        return out.toString()
    }

    private fun field(target: Any, name: String): Any? {
        val type = target.javaClass
        val perClass = fieldCache.getOrPut(type) { HashMap() }
        val field = if (perClass.containsKey(name)) {
            perClass[name]
        } else {
            findField(type, name).also { perClass[name] = it }
        }
        return field?.get(target)
    }

    private fun findField(start: Class<*>, name: String): Field? {
        var type: Class<*>? = start
        while (type != null) {
            try {
                return type.getDeclaredField(name).also { it.isAccessible = true }
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            }
        }
        return null
    }

    private fun call(target: Any, name: String, vararg args: Any?): Any? {
        val type = target.javaClass
        val perClass = methodCache.getOrPut(type) { HashMap() }
        val key = name + "/" + args.size
        val method = if (perClass.containsKey(key)) {
            perClass[key]
        } else {
            findMethod(type, name, args.size).also { perClass[key] = it }
        }
        return method?.invoke(target, *args)
    }

    private fun findMethod(start: Class<*>, name: String, argc: Int): Method? {
        var type: Class<*>? = start
        while (type != null) {
            for (method in type.declaredMethods) {
                if (method.name == name && method.parameterTypes.size == argc) {
                    method.isAccessible = true
                    return method
                }
            }
            type = type.superclass
        }
        return null
    }
}
