package com.colab.spatial

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.unit.dp
import com.colab.spatial.content.*
import com.colab.spatial.data.SpaceLayout
import com.colab.spatial.data.WorkspaceStore
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.dsl.*
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

fun mainApp(scope: SpatialAppScope) = with(scope) {
    // The default window is centered by the OS. After entry it stays alive as the canvas anchor.
    DefaultWindowContainer {
        PicoTheme {
            val store = WorkspaceStore.get(scope.context)
            val navigator = LocalSpatialNavigator.current
            val homeState = rememberSaveableStateHolder()
            var inProject by rememberSaveable { mutableStateOf(false) }
            var exampleIndex by rememberSaveable { mutableIntStateOf(-1) }
            var showCanvasInCenter by rememberSaveable { mutableStateOf(false) }
            var arrangement by remember { mutableIntStateOf(0) }
            var arranging by remember { mutableStateOf(false) }
            val returnRequest = store.returnRequest
            var handledReturn by rememberSaveable { mutableIntStateOf(returnRequest) }
            LaunchedEffect(returnRequest) {
                if (returnRequest != handledReturn) {
                    handledReturn = returnRequest
                    inProject = false
                }
            }
            LaunchedEffect(inProject, arrangement) {
                if (inProject) {
                    arranging = true
                    try {
                        if (arrangement > 0) {
                            Windows.satellites.forEach { navigator.closeWindowContainer(it, tag = it) }
                            withTimeoutOrNull(1800) {
                                snapshotFlow { Windows.satellites.none { it in Windows.mounted } }.first { it }
                            }
                        }
                        Windows.satellites.forEach { navigator.openWindowContainer(it, tag = it) }
                    } finally {
                        arranging = false
                    }
                } else {
                    (Windows.satellites + (1..3).map(Windows::pin)).forEach {
                        navigator.closeWindowContainer(it, tag = it)
                    }
                }
            }
            LaunchedEffect(inProject) {
                if (inProject) store.state.pins.keys.forEach {
                    val id = Windows.pin(it)
                    navigator.openWindowContainer(id, tag = id)
                }
            }
            if (inProject) {
                if (showCanvasInCenter) {
                    CanvasPage(
                        layoutEnabled = !arranging,
                        onLayout = {
                            store.setLayout(it)
                            arrangement++
                        },
                        onBackToWorkspace = { showCanvasInCenter = false }
                    )
                } else {
                    ProjectWorkspaceChrome(
                        exampleIndex = exampleIndex,
                        onReturnHome = { inProject = false },
                        onSendIdea = { text ->
                            store.askAgent("海盐", text, store.state.selected)
                            store.addIdea(text.take(40), text)
                            showCanvasInCenter = true
                        },
                        onOpenFeishu = {
                            navigator.openWindowContainer(Windows.Feishu, tag = Windows.Feishu)
                        },
                        onOpenCanvas = {
                            if (exampleIndex == 0 && store.campusDemoNodeCount > 0) {
                                store.locate("demo-campus-guide")
                            }
                            showCanvasInCenter = true
                        }
                    )
                }
            } else {
                homeState.SaveableStateProvider("project-list") {
                    HomePage(onEnterExample = { index ->
                        exampleIndex = index
                        if (index == 0) store.loadCampusDemo()
                        store.prepareProject(false)
                        showCanvasInCenter = false
                        arrangement = 0
                        inProject = true
                    }, onEnterProject = { window ->
                        exampleIndex = -1
                        store.prepareProject(window == Windows.Assistant)
                        showCanvasInCenter = (window == Windows.Canvas)
                        arrangement = 0
                        inProject = true
                    })
                }
            }
        }
    }

    fun satellite(
        id: String,
        width: Int,
        height: Int,
        anchorId: String,
        orientation: Placement.Orientation,
        content: @Composable () -> Unit
    ) {
        WindowContainer(
            id = id,
            form = Form.Planar,
            defaultSize = WindowContainerSize(width.dp, height.dp),
            placement = {
                val layout = WorkspaceStore.get(scope.context).state.layout
                val gap = when (layout) {
                    SpaceLayout.FOCUS -> if (id == Windows.Workbench) 24 else 48
                    SpaceLayout.COLLABORATION -> 20
                    SpaceLayout.DELIVERY -> if (id == Windows.Feishu || id == Windows.Artifacts) 16 else 36
                }
                val anchor = containers.firstOrNull { it.id == anchorId }
                    ?: containers.firstOrNull { it.id == Windows.Canvas }
                anchor?.let { Placement.placement(it, orientation, gap.dp) } ?: Placement.none()
            }
        ) {
            DisposableEffect(id) {
                Windows.mounted[id] = (Windows.mounted[id] ?: 0) + 1
                onDispose {
                    val count = (Windows.mounted[id] ?: 1) - 1
                    if (count == 0) Windows.mounted.remove(id) else Windows.mounted[id] = count
                }
            }
            PicoTheme { content() }
        }
    }
    // 零抬头舒适布局：左翼上下两窗（采集 + 编排评审）｜ 正中主画布 ｜ 右翼上下两窗（知识库 + 飞书交付）
    satellite(Windows.Workbench, 660, 560, Windows.Canvas, Placement.Orientation.Left) { WorkbenchPage() }
    satellite(Windows.Artifacts, 680, 560, Windows.Canvas, Placement.Orientation.Right) { ArtifactsPage() }
    satellite(Windows.Assistant, 660, 460, Windows.Workbench, Placement.Orientation.Bottom) { AssistantPage() }
    satellite(Windows.Feishu, 680, 460, Windows.Artifacts, Placement.Orientation.Bottom) { FeishuPage() }
    (1..3).forEach { slot ->
        WindowContainer(id = Windows.pin(slot), form = Form.Planar,
            defaultSize = WindowContainerSize(420.dp, 340.dp), worldScale = WorldScale.Fixed,
            placement = {
                val canvas = containers.firstOrNull { it.id == Windows.Canvas }
                val gap = (20 + (slot - 1) * 40).dp
                canvas?.let { Placement.bottom(it, gap) } ?: Placement.none()
            }
        ) { PicoTheme { PinPage(slot) } }
    }
}
