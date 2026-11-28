package com.soul.islandmiddle

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.glass.GlassNavigationRail
import top.yukonga.miuix.kmp.glass.GlassNavigationRailDefaults
import top.yukonga.miuix.kmp.glass.GlassNavigationRailState
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.glass.rememberGlassNavigationRailState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Refresh
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported

internal const val PREF_GLASS_ENABLED = "glass_enabled"
internal const val PREF_GLASS_TRANSPARENCY = "glass_transparency"
internal const val PREF_GLASS_BLUR_RADIUS = "glass_blur_radius"

internal const val DEFAULT_GLASS_ENABLED = true
internal const val DEFAULT_GLASS_TRANSPARENCY = 8L
internal const val DEFAULT_GLASS_BLUR_RADIUS = 30L
internal const val MAX_GLASS_TRANSPARENCY = 100L
internal const val MIN_GLASS_BLUR_RADIUS = 8L
internal const val MAX_GLASS_BLUR_RADIUS = 80L

/** 底栏目的地。图标来自 `MiuixIcons`，标题与 [Tab] 保持一致。 */
internal data class BottomDestination(val title: String, val icon: ImageVector)

/**
 * 玻璃（HyperOS 4 风格）的开关与强度，一次会话内保持 [Stable]，改动只需重算受影响的玻璃面。
 *
 * [transparency] 是"不着色"的百分比：0 表示完全按模糊结果着色，100 表示完全不着色。
 */
@Stable
internal class UiGlassSettings(
    enabled: Boolean = DEFAULT_GLASS_ENABLED,
    transparency: Long = DEFAULT_GLASS_TRANSPARENCY,
    blurRadius: Long = DEFAULT_GLASS_BLUR_RADIUS,
) {
    var enabled by mutableStateOf(enabled)
    var transparency by mutableLongStateOf(transparency.coerceIn(0L, MAX_GLASS_TRANSPARENCY))
    var blurRadius by mutableLongStateOf(blurRadius.coerceIn(MIN_GLASS_BLUR_RADIUS, MAX_GLASS_BLUR_RADIUS))

    val tintStrength: Float get() = 1f - transparency / MAX_GLASS_TRANSPARENCY.toFloat()
    val blurRadiusDp: Dp get() = blurRadius.toInt().dp
}

/**
 * 玻璃是否真正生效。运行时不支持 AGSL（Android 13 以下）或用户关掉玻璃时返回 false ——
 * 此时不录制页面，顶栏/底栏走 [SmallTopAppBar] / [NavigationBar] 的实色回退路径。
 */
internal fun glassAvailable(settings: UiGlassSettings): Boolean =
    settings.enabled && isRuntimeShaderSupported()

/**
 * 把整页内容录进一层 [LayerBackdrop]，供 [IslandTopBar] / [IslandBottomBar] 采样。
 *
 * 录制层与玻璃面必须是兄弟节点：录制层挂页面内容，玻璃面留在 `Scaffold` 的
 * topBar/bottomBar 槽里，否则会形成"自己采样自己"的采样环。关闭玻璃时返回 null，
 * 此时不要调用 [Modifier.recordPage]，避免无谓的图层录制开销。
 */
@Composable
internal fun rememberPageBackdrop(settings: UiGlassSettings): LayerBackdrop? =
    if (glassAvailable(settings)) rememberLayerBackdrop() else null

/** 挂到"要被采样、但不含玻璃面"的不透明子树上；`backdrop` 为 null 时原样返回。 */
internal fun Modifier.recordPage(backdrop: LayerBackdrop?): Modifier =
    if (backdrop == null) this else this.layerBackdrop(backdrop)

@Composable
internal fun IslandTopBar(
    title: String,
    subtitle: String,
    scrollBehavior: ScrollBehavior?,
    backdrop: LayerBackdrop?,
    onRestartSystemUi: () -> Unit,
) {
    // 统一用单行小顶栏：大标题画在左上角，会与宽屏玻璃 rail 面板抢同一块区域导致文字重叠。
    if (backdrop != null) {
        GlassTopAppBar(
            title = title,
            expandable = false,
            scrollBehavior = scrollBehavior,
            backdrop = backdrop,
            progressiveBlur = true,
            actions = {
                // 顶栏内自动继承顶栏的 backdrop / material，无需再传 backdrop。
                GlassIconButton(onClick = onRestartSystemUi) {
                    Icon(
                        imageVector = MiuixIcons.Refresh,
                        contentDescription = "重启 SystemUI",
                    )
                }
            },
        )
    } else {
        SmallTopAppBar(
            title = title,
            scrollBehavior = scrollBehavior,
            actions = {
                IconButton(onClick = onRestartSystemUi) {
                    Icon(
                        imageVector = MiuixIcons.Refresh,
                        contentDescription = "重启 SystemUI",
                    )
                }
            },
        )
    }
}

@Composable
internal fun IslandBottomBar(
    destinations: List<BottomDestination>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    backdrop: LayerBackdrop?,
) {
    if (backdrop != null) {
        GlassNavigationBar(
            items = destinations.map { GlassNavigationItem(it.icon, label = it.title) },
            selectedIndex = selectedIndex,
            onSelect = onSelect,
            backdrop = backdrop,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
    } else {
        NavigationBar {
            destinations.forEachIndexed { index, destination ->
                NavigationBarItem(
                    selected = selectedIndex == index,
                    onClick = { onSelect(index) },
                    icon = destination.icon,
                    label = destination.title,
                )
            }
        }
    }
}

/**
 * 宽屏侧边导航状态。生命周期内的展开/收起形态由它持有，配置变更可恢复。
 * 只在宽屏路径创建；窄屏不读它，避免无谓的形变订阅。
 */
@Composable
internal fun rememberRailState() = rememberGlassNavigationRailState(initialExpanded = true)

/**
 * 让页面内容按 rail 的形变进度让出起始侧空间：progress=0（收起胶囊）不让位，
 * progress=1（展开面板）让出 Margin + ExpandedWidth。在 layout 阶段读取 progress，
 * 形变逐帧只触发 measure/place，不触发重组；背景仍可 edge-to-edge，只有前景被推移。
 */
internal fun Modifier.railContentClearance(state: GlassNavigationRailState): Modifier =
    this.layout { measurable, constraints ->
        val inset = (
            (GlassNavigationRailDefaults.Margin + GlassNavigationRailDefaults.ExpandedWidth)
                .toPx() * state.progress
            ).roundToInt()
        val placeable = measurable.measure(constraints.offset(horizontal = -inset))
        layout(constraints.maxWidth, placeable.height) {
            placeable.placeRelative(inset, 0)
        }
    }

/**
 * 宽屏玻璃侧边栏。与 [IslandTopBar] / [IslandBottomBar] 一样，glass 关闭或运行时不支持 AGSL
 * 时回退到实色 [NavigationRail]；glass 可用时 [GlassNavigationRail] 作为 overlay 悬浮，
 * 必须放在录制层之外（兄弟节点）采样页面，否则会形成“自己采样自己”的环。
 */
@Composable
internal fun IslandNavigationRail(
    destinations: List<BottomDestination>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    backdrop: LayerBackdrop?,
    state: GlassNavigationRailState,
) {
    if (backdrop != null) {
        GlassNavigationRail(
            items = destinations.map { GlassNavigationItem(it.icon, label = it.title) },
            selectedIndex = selectedIndex,
            onSelect = onSelect,
            backdrop = backdrop,
            state = state,
        )
    }
}
