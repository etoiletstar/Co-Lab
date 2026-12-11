package com.colab.spatial.content

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.colab.spatial.R
import com.colab.spatial.data.*
import com.colab.spatial.ui.components.*
import com.colab.spatial.ui.theme.CoLabPalette as Brand
import com.pico.spatial.ui.design.*
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

object Windows {
    const val Workbench = "colab.workbench"
    const val Canvas = "colab.canvas"
    const val Assistant = "colab.assistant"
    const val Artifacts = "colab.artifacts"
    const val Feishu = "colab.feishu"
    val satellites = listOf(Workbench, Artifacts, Assistant, Feishu)
    internal val mounted = mutableStateMapOf<String, Int>()
    fun pin(slot: Int) = "colab.pin.$slot"
}

@Composable internal fun workspaceStore(): WorkspaceStore = WorkspaceStore.get(LocalContext.current)

@Composable
internal fun WorkspaceStatTile(value: String, label: String, accent: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(accent.copy(alpha = 0.16f))
            .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        DText(value, 20, bold = true, color = Brand.workspaceInk)
        DText(label, 12, alpha = 0.78f, color = Brand.workspaceInk)
    }
}

@Composable
internal fun WorkspacePage(
    title: String, icon: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier.fillMaxSize()) {
        TitleBar(title = {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(30.dp).clip(RoundedCornerShape(10.dp))
                        .background(Brush.linearGradient(listOf(Brand.brandBlue, Brand.artifactInk))),
                    contentAlignment = Alignment.Center
                ) {
                    BrandIcon(icon, Modifier.size(17.dp), tint = Color.White)
                }
                Text(title, style = PicoTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
        })
        Column(
            Modifier.weight(1f)
                .padding(horizontal = 18.dp, vertical = 8.dp)
                .glass(26, fill = Brand.workspaceSurface, material = true)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            content()
            val message = workspaceStore().permissionMessage
            if (message.isNotBlank()) Caption(message)
        }
    }
}

@Composable
internal fun WorkspaceAction(label: String, enabled: Boolean = true, secondary: Boolean = false,
                             icon: String? = null, denied: String? = null, onClick: () -> Unit) {
    val modifier = Modifier.testTag(label).then(
        if (denied == null) Modifier else Modifier.semantics { contentDescription = "$label · $denied" }
    )
    Button(onClick = onClick, enabled = enabled && denied == null,
        colors = if (secondary) ButtonDefaults.buttonColors(containerColor = PicoTheme.colorScheme.fillSecondary,
            contentColor = PicoTheme.colorScheme.labelPrimary) else ButtonDefaults.buttonColors(
            containerColor = Brand.brandBlue, contentColor = PicoTheme.colorScheme.labelPrimaryLight),
        leadingIcon = icon?.let { { BrandIcon(it) } }, modifier = modifier
    ) { Text(if (denied == null) label else "🔒 $label") }
}

@Composable
internal fun WorkspaceTabs(labels: List<String>, active: Int, onTab: (Int) -> Unit) {
    ActionRow {
        labels.forEachIndexed { index, label ->
            ToggleableChip(label = { Text(label) }, isToggleOn = active == index, onClick = { onTab(index) })
        }
    }
}

@Composable
internal fun ActionRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
internal fun ScrollBody(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable
internal fun WorkspaceCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().glass(18, Brand.paper).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
internal fun Caption(text: String) {
    Text(text, style = PicoTheme.typography.bodySmall, color = PicoTheme.colorScheme.labelSecondary)
}

@Composable
internal fun EditField(
    label: String, value: String, limit: Int = 120, secret: Boolean = false, readOnly: Boolean = false,
    onChange: (String) -> Unit
) {
    val keyboardModifier = Modifier.onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        key.action == android.view.KeyEvent.ACTION_DOWN &&
            key.repeatCount > 0 && key.isPrintingKey && !key.isCtrlPressed && !key.isMetaPressed
    }
    TextField(value, { onChange(it.take(limit)) }, readOnly = readOnly,
        modifier = Modifier.fillMaxWidth().then(keyboardModifier)
            .testTag(label).semantics { contentDescription = label },
        placeholder = { Text(label) }, singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
}

@Composable
private fun NotesField(label: String, value: String, limit: Int = 12000, enabled: Boolean = true, onChange: (String) -> Unit) {
    TextArea(value, { onChange(it.take(limit)) }, enabled = enabled, modifier = Modifier.fillMaxWidth().height(108.dp).testTag(label).semantics { contentDescription = label },
        placeholder = { Text(label) }, maxLines = 4)
}

@Composable
fun WorkbenchPage() {
    val store = workspaceStore()
    val state = store.state
    var tab by rememberSaveable { mutableIntStateOf(store.workbenchStartTab) }
    var agent by rememberSaveable { mutableStateOf("海盐") }
    var capture by rememberSaveable { mutableStateOf("") }
    var prompt by rememberSaveable { mutableStateOf("") }
    val input = if (tab == 0) capture else prompt
    val selected = state.selected
    val createDenied = store.lock(TeamAction.CREATE)
    WorkspacePage("创意工作台", "chat.svg") {
        // 品牌团队实况与指标头卡（与正中央深透玻璃视觉统一）
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .background(Brush.horizontalGradient(listOf(Color(0x443B72FF), Color(0x336D4AFF))))
                .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.spatial_agent), null, Modifier.size(38.dp))
                Column {
                    DText("Co-Lab 团队协同中", 15, bold = true)
                    DText("${state.nodes.size} 画布节点 · ${state.completedTasks}/${state.taskCount} 任务完成", 12, alpha = 0.78f)
                }
            }
            AvatarStack(26)
        }
        ActionRow {
            WorkspaceAction("返回项目列表", secondary = true) { store.returnToProjectList() }
            WorkspaceAction("定位画布", secondary = true, icon = "Branch.svg") { store.locate(state.selectedId) }
        }
        if (store.teamSettings.accountName.isBlank()) {
            ActionRow {
                TeamRole.entries.forEach { role ->
                    ToggleableChip(label = { Text(role.label) }, isToggleOn = role == store.teamRole,
                        onClick = { store.switchRole(role) })
                }
            }
        } else {
            Caption(store.teamRole.label)
        }
        Caption("${store.teamSettings.actorName} · ${store.teamStatus.label}")
        WorkspaceTabs(listOf("采集", "Agent"), tab) { tab = it }
        ScrollBody(Modifier.weight(1f)) {
            TeamCloudSettings(store)
            if (createDenied != null) Caption(createDenied)
            if (tab == 1) {
                ActionRow {
                    listOf("海盐" to "协作 Agent", "青柠" to "设计 Agent").forEach { (name, role) ->
                        ToggleableChip(label = { Text("$name · $role") }, isToggleOn = agent == name, onClick = { agent = name })
                    }
                }
                var keyInput by remember { mutableStateOf("") }
                Caption(if (store.ecnuConfigured) "已配置 ECNU · 将请求及选中节点发送到 ECNU"
                    else "本地规则 · 配置 ECNU 后可使用在线模型")
                EditField("ECNU API Key", keyInput, 512, secret = true) { keyInput = it }
                ActionRow {
                    WorkspaceAction("保存密钥", enabled = keyInput.isNotBlank() && !store.ecnuTesting) {
                        if (store.saveEcnuKey(keyInput)) keyInput = ""
                    }
                    if (store.ecnuConfigured) {
                        WorkspaceAction("测试连接", enabled = !store.ecnuTesting, secondary = true) { store.testEcnu() }
                        WorkspaceAction("清除密钥", enabled = !store.ecnuTesting, secondary = true) { store.saveEcnuKey("") }
                    }
                }
                if (store.ecnuFeedback.isNotBlank()) DText(store.ecnuFeedback, 14, bold = true)
                if (store.agentStatus.isNotBlank()) Caption(store.agentStatus)
                Caption("上下文：${selected?.title ?: "暂无选中节点"}")
            }
            WorkspaceCard {
                NotesField(if (tab == 0) "录入 Idea" else "给 $agent 留一条委派", input, 4000) {
                    if (tab == 0) capture = it else prompt = it
                }
                WorkspaceAction(if (tab == 0) "存为草稿" else "委派并生成草稿", enabled = input.isNotBlank(),
                    icon = if (tab == 0) "add.svg" else "ai_stars.svg", denied = createDenied) {
                    if (tab == 0) store.addDraft("我", input, selected)
                    else store.askAgent(agent, input, selected)
                    if (tab == 0) capture = "" else prompt = ""
                }
            }
            state.drafts.filter { (it.agent == "我") == (tab == 0) }.forEach { draft ->
                key(draft.id) {
                    WorkspaceCard {
                        Caption("${draft.agent} · 草稿")
                        DText(draft.title, 20, bold = true)
                        DocumentBody(draft.body)
                        WorkspaceAction("采纳为项目 Idea", icon = "check.svg", denied = createDenied) {
                            store.adoptDraft(draft.id)
                            store.locate(store.state.selectedId)
                        }
                    }
                }
            }
        }
    }
}

internal fun WorkspaceStore.lock(action: TeamAction, node: WorkspaceNode? = null): String? =
    if (can(action, node)) null else denial(action)

@Composable
private fun TeamCloudSettings(store: WorkspaceStore) {
    val context = LocalContext.current
    val settings = store.teamSettings
    val signedIn = settings.accountName.isNotBlank()
    val pending = store.pendingTeamSession
    var loginOpen by rememberSaveable { mutableStateOf(false) }
    var roomOpen by rememberSaveable { mutableStateOf(false) }
    var copyMessage by remember(settings.roomId, settings.accountName) { mutableStateOf("") }
    var open by rememberSaveable { mutableStateOf(false) }
    var server by rememberSaveable(settings.serverUrl) { mutableStateOf(settings.serverUrl) }
    var room by rememberSaveable(settings.roomId) { mutableStateOf(settings.roomId) }
    var actor by rememberSaveable(settings.actorName) { mutableStateOf(settings.actorName) }
    var token by remember(settings.profile, settings.token) { mutableStateOf(settings.token) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(signedIn) {
        if (signedIn) {
            loginOpen = false
            open = false
        }
    }
    LaunchedEffect(settings.roomId) { roomOpen = false }
    ActionRow {
        if (signedIn) {
            WorkspaceAction(if (roomOpen) "收起房间设置" else "切换房间", secondary = true) { roomOpen = !roomOpen }
            WorkspaceAction("复制房间号", enabled = settings.roomId.isNotBlank(), secondary = true) {
                copyMessage = runCatching {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Co-Lab 房间号", settings.roomId))
                }.fold(
                    onSuccess = { "房间号已复制到 PICO 剪贴板" },
                    onFailure = { "复制失败，可选中下方房间号手动复制" }
                )
            }
            WorkspaceAction("退出登录", secondary = true) {
                if (store.signOut()) loginOpen = true
            }
        } else if (pending != null) {
            WorkspaceAction("取消登录", enabled = !store.authBusy, secondary = true) { store.signOut() }
        } else {
            WorkspaceAction(if (loginOpen) "收起登录" else "团队账号登录", secondary = loginOpen) {
                loginOpen = !loginOpen
                open = false
            }
            WorkspaceAction(if (open) "收起华为云设置" else "华为云同步设置", secondary = true) {
                open = !open
                loginOpen = false
            }
        }
        WorkspaceAction("🔄 立即同步", enabled = settings.configured, secondary = true) { store.syncNow() }
    }
    if (signedIn) {
        SelectionContainer {
            Caption("账号 ${settings.accountName} · 房间 ${settings.roomId}")
        }
        if (copyMessage.isNotBlank()) Caption(copyMessage)
        if (roomOpen) WorkspaceCard { TeamRoomFields(store, settings.roomId) }
        else if (store.authMessage.isNotBlank()) Caption(store.authMessage)
    } else if (pending != null) WorkspaceCard {
        TeamRoomFields(store, pending.roomId)
    } else if (loginOpen) WorkspaceCard {
        TeamLoginFields(store)
    }
    if (!signedIn && pending == null && open) WorkspaceCard {
        EditField("服务器地址（HTTP 或 HTTPS）", server, 2048) { server = it }
        EditField("房间号", room, 64) { room = it }
        EditField("成员名称", actor, 80) { actor = it }
        EditField("成员令牌（正式部署）", token, 512, secret = true) { token = it }
        if (token.isNotBlank() && server.trim().startsWith("http://")) Caption("正式部署请使用 HTTPS 传输成员令牌。")
        if (server.isNotBlank() && token.isBlank()) Caption("未配置成员令牌时，仅限受控网络演示。")
        val valid = (server.isBlank() || TeamSettings.validServer(server)) && TeamSettings.validRoom(room.trim()) && actor.isNotBlank()
        if (!valid) Caption("请输入有效服务器地址、房间号和成员名称。")
        if (error.isNotBlank()) Caption(error)
        WorkspaceAction("保存同步设置", valid) {
            val saved = store.configureTeam(settings.copy(serverUrl = server, roomId = room, actorName = actor, token = token))
            error = if (saved) "" else store.permissionMessage.ifBlank { "本机缓存保存失败，请重试。" }
            if (saved) open = false
        }
    }
}

@Composable
internal fun TeamLoginFields(store: WorkspaceStore, onLocal: (() -> Unit)? = null) {
    var username by rememberSaveable { mutableStateOf("") }
    var registering by rememberSaveable { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var inviteCode by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf(false) }
    WorkspaceTabs(listOf("使用已有账号", "注册账号"), if (registering) 1 else 0) { selected ->
        if (!store.authBusy && registering != (selected == 1)) {
            registering = selected == 1
            password = ""
            confirmation = ""
            showPassword = false
            inviteCode = ""
            submitted = false
        }
    }
    EditField("账号", username, 64, readOnly = store.authBusy) { username = it; submitted = false }
    EditField("密码", password, 128, readOnly = store.authBusy, secret = !showPassword) { password = it; submitted = false }
    val mismatch = registering && confirmation.isNotEmpty() && confirmation != password
    if (registering) {
        EditField("确认密码", confirmation, 128, readOnly = store.authBusy, secret = !showPassword) { confirmation = it; submitted = false }
        EditField("邀请码（选填）", inviteCode, 64, readOnly = store.authBusy, secret = true) { inviteCode = it }
        Caption(if (mismatch) "两次输入的密码不一致。" else "密码至少 12 位。")
    }
    WorkspaceAction(if (showPassword) "隐藏密码" else "显示密码", secondary = true) {
        showPassword = !showPassword
    }
    if (submitted && store.authMessage.isNotBlank()) {
        DText(store.authMessage, 16, bold = true)
    }
    val ready = username.isNotBlank() && password.isNotEmpty() &&
        (!registering || confirmation == password)
    val action = if (registering) "创建账号" else "登录"
    ActionRow {
        WorkspaceAction(if (store.authBusy) "$action 中…" else action, enabled = !store.authBusy && ready) {
            submitted = true
            if (registering) store.registerAccount(TeamSettings.PUBLIC_SERVER, username, password, inviteCode)
            else store.signIn(TeamSettings.PUBLIC_SERVER, username, password)
        }
        if (onLocal != null) WorkspaceAction("进入单人模式", enabled = !store.authBusy, secondary = true, onClick = onLocal)
    }
}

@Composable
internal fun TeamRoomFields(store: WorkspaceStore, initialRoom: String) {
    var room by rememberSaveable(initialRoom) { mutableStateOf("") }
    EditField("房间号", room, 64, readOnly = store.authBusy) { room = it }
    if (initialRoom.isNotBlank()) {
        SelectionContainer { Caption("当前关联房间：$initialRoom") }
    }
    if (store.authMessage.isNotBlank()) Caption(store.authMessage)
    ActionRow {
        WorkspaceAction("创建房间", enabled = !store.authBusy) { store.createRoom() }
        WorkspaceAction("加入房间", enabled = !store.authBusy && room.isNotBlank(), secondary = true) {
            store.joinRoom(room)
        }
    }
}

@Composable
private fun rememberRemoteText(id: String, remote: String): MutableState<String> {
    val input = rememberSaveable(id) { mutableStateOf(remote) }
    var previous by rememberSaveable(id) { mutableStateOf(remote) }
    LaunchedEffect(remote) {
        if (input.value == previous) input.value = remote
        previous = remote
    }
    return input
}

private enum class CanvasZone(val label: String) { IDEAS("原始 Idea"), REVIEW("待审提案"), DECISIONS("已确认决议") }

private data class CanvasDrag(val nodeId: String, val origin: Offset, val start: Offset, val pointer: Offset) {
    fun position(density: Float, maxY: Float): Offset {
        val position = origin + (pointer - start) / density
        return Offset(position.x.coerceIn(0f, 1800f), position.y.coerceIn(0f, maxY))
    }
}

@Composable
fun CanvasPage(
    layoutEnabled: Boolean,
    onLayout: (SpaceLayout) -> Unit,
    onBackToWorkspace: (() -> Unit)? = null
) {
    val store = workspaceStore()
    val state = store.state
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    val horizontal = rememberScrollState()
    val vertical = rememberScrollState()
    val density = LocalDensity.current.density
    val gridColor = Brand.grid
    var adding by rememberSaveable { mutableStateOf(false) }
    var childParentId by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by rememberSaveable { mutableStateOf(true) }
    var title by rememberSaveable { mutableStateOf("") }
    var body by rememberSaveable { mutableStateOf("") }
    var drag by remember { mutableStateOf<CanvasDrag?>(null) }
    var dropArea by remember { mutableStateOf(Rect.Zero) }
    var activeZone by rememberSaveable { mutableStateOf(CanvasZone.IDEAS) }
    var notice by remember { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }

    val reviewById = remember(state.proposals) { state.proposals.associateBy { it.nodeId } }
    val zones = remember(state.nodes, reviewById) {
        state.nodes.filter { reviewById[it.id]?.status != ReviewStatus.RETURNED }.groupBy { node ->
            when {
                node.pending -> CanvasZone.REVIEW
                node.kind == NodeKind.DECISION || node.kind == NodeKind.TASK -> CanvasZone.DECISIONS
                else -> CanvasZone.IDEAS
            }
        }
    }
    val heights = CanvasZone.entries.associateWith { zone ->
        (zones[zone].orEmpty().maxOfOrNull { it.y } ?: 0f).coerceAtLeast(720f) + 315f
    }
    val starts = buildMap {
        var y = 0f
        CanvasZone.entries.forEach { put(it, y); y += heights.getValue(it) }
    }
    val worldHeight = heights.values.sum()
    val scene = zones.flatMap { (zone, nodes) -> nodes.map { it.id to zone } }.toMap()
    val visibleNodes = state.nodes.filter { it.id in scene && (query.isBlank() || "${it.title} ${it.body}".contains(query, true)) }
    fun maxY(id: String) = heights.getValue(scene.getValue(id)) - 250f
    val overDropArea = drag?.let { it.pointer != it.start && dropArea.inflate(56f).contains(it.pointer) } == true
    val renderNodes = visibleNodes.map { node ->
        val activeDrag = drag?.takeIf { it.nodeId == node.id && !overDropArea } ?: return@map node
        val position = activeDrag.position(density, maxY(node.id))
        node.copy(x = position.x, y = position.y)
    }
    val byId = renderNodes.associateBy { it.id }
    fun globalY(node: WorkspaceNode) = starts.getValue(scene.getValue(node.id)) + node.y + 38f

    suspend fun pan(x: Float, y: Float) = coroutineScope {
        launch { horizontal.animateScrollTo((x.coerceAtLeast(0f) * density).roundToInt()) }
        launch { vertical.animateScrollTo((y.coerceAtLeast(0f) * density).roundToInt()) }
    }
    fun pinNode(nodeId: String) {
        if (!store.requirePermission(TeamAction.PIN)) return
        val slot = store.pin(nodeId)
        if (slot == null) {
            notice = "已打开 3 张空间便笺，移除一张后可继续。"
        } else {
            val id = Windows.pin(slot)
            navigator.openWindowContainer(id, tag = id)
            notice = "已打开空间便笺 $slot。抓住便笺上沿即可摆放。"
        }
    }

    val focus = store.canvasFocus
    LaunchedEffect(focus) {
        val node = state.nodes.firstOrNull { it.id == focus.first && it.id in scene } ?: return@LaunchedEffect
        query = ""
        activeZone = scene.getValue(node.id)
        pan(node.x - 32, globalY(node) - 52)
    }
    LaunchedEffect(query) {
        if (query.isBlank()) return@LaunchedEffect
        val node = visibleNodes.firstOrNull() ?: return@LaunchedEffect
        activeZone = scene.getValue(node.id)
        pan(node.x - 32, globalY(node) - 52)
    }
    val selected = state.selected
    WorkspacePage(
        "世界画布", "Branch.svg",
        // Share the native window material with the surrounding workspace panels.
        Modifier.fillMaxSize()
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1f)) {
                WorkspaceTabs(CanvasZone.entries.map { it.label }, activeZone.ordinal) { index ->
                    activeZone = CanvasZone.entries[index]
                    query = ""
                    scope.launch { pan(0f, starts.getValue(activeZone)) }
                }
            }
            SearchField(query, { query = it.take(120) }, onSearch = {}, modifier = Modifier.width(300.dp).testTag("搜索节点"),
                placeholder = { Text("搜索画布节点") })
            if (onBackToWorkspace != null) {
                WorkspaceAction("返回 WorkSpace", secondary = true, onClick = onBackToWorkspace)
            }
        }
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(20.dp))) {
                Box(Modifier.fillMaxSize()
                    // design-style: design-surface canvas-workarea
                    .verticalScroll(vertical).horizontalScroll(horizontal)) {
                    Box(Modifier.size(2140.dp, worldHeight.dp)) {
                        Canvas(Modifier.fillMaxSize()) {
                            val first = (vertical.value / (24 * density)).toInt().coerceAtLeast(0)
                            val rows = (first..(first + 90)).map { (it * 24 + 12) * density }
                            val dots = (12..2140 step 24).flatMap { x -> rows.map { y -> Offset(x * density, y) } }
                            drawPoints(dots, PointMode.Points, gridColor, strokeWidth = 2 * density, cap = StrokeCap.Round)
                            renderNodes.forEach { node ->
                                val parent = byId[node.parentId] ?: return@forEach
                                val start = Offset((parent.x + 150) * density, (globalY(parent) + 208) * density)
                                val end = Offset((node.x + 150) * density, globalY(node) * density)
                                val middle = (start.y + end.y) / 2
                                val path = Path().apply {
                                    moveTo(start.x, start.y)
                                    cubicTo(start.x, middle, end.x, middle, end.x, end.y)
                                }
                                drawPath(path, if (node.id == state.selectedId) Brand.brandBlue else gridColor, style = Stroke(2 * density))
                            }
                        }
                        CanvasZone.entries.forEach { zone ->
                            DText(zone.label, 20, bold = true, color = Brand.ink,
                                modifier = Modifier.offset(x = 40.dp, y = (starts.getValue(zone) + 12).dp))
                        }
                        renderNodes.forEach { node -> key(node.id) {
                            val expired = reviewById[node.id]?.status == ReviewStatus.EXPIRED
                            val cardNode = node.copy(
                                title = if (expired) "已过期 · ${node.title}" else node.title,
                                pending = node.pending && !expired,
                                body = if (node.note.isBlank()) node.body else node.note + "\n" + node.body
                            )
                            GraphNode(cardNode, state.selectedId == node.id,
                                onSelect = {
                                    store.select(node.id)
                                    editing = true
                                    if (node.pending) {
                                        store.locateReview(node.id)
                                        navigator.openWindowContainer(Windows.Assistant, tag = Windows.Assistant)
                                    }
                                },
                                onDragStart = { pointer ->
                                    store.select(node.id)
                                    store.state.selected?.takeIf { it.id == node.id }?.let { original ->
                                        drag = CanvasDrag(node.id, Offset(original.x, original.y), pointer, pointer)
                                    }
                                },
                                onDrag = { pointer ->
                                    drag = drag?.takeIf { it.nodeId == node.id }?.copy(pointer = pointer)
                                },
                                onDragEnd = {
                                    drag?.takeIf { it.nodeId == node.id }?.let { finished ->
                                        if (finished.pointer != finished.start && dropArea.inflate(56f).contains(finished.pointer)) pinNode(node.id)
                                        else {
                                            val position = finished.position(density, maxY(node.id))
                                            store.move(node.id, position.x, position.y, maxY(node.id))
                                        }
                                    }
                                    drag = null
                                },
                                onDragCancel = { drag = null },
                                modifier = Modifier.offset { IntOffset((node.x * density).roundToInt(), (globalY(node) * density).roundToInt()) }
                                    .zIndex(if (drag?.nodeId == node.id) 1f else 0f)
                                    .size(300.dp, 208.dp).testTag("node.${node.id}"))
                        } }
                    }
                }
                if (query.isNotBlank() && renderNodes.isEmpty()) {
                    Box(Modifier.align(Alignment.Center).glass(18, Brand.paper).padding(16.dp)) { DText("没有找到匹配的节点", 18, color = Brand.workspaceInk) }
                }
                Column(
                    Modifier.align(Alignment.BottomEnd).padding(16.dp)
                        .onGloballyPositioned { dropArea = it.boundsInRoot() }
                        .glass(20, if (overDropArea) Brand.brandBlue else Brand.paper)
                        .clickable { selected?.let { pinNode(it.id) } }
                        .widthIn(min = 240.dp).padding(horizontal = 18.dp, vertical = 14.dp)
                        .testTag("MR 便笺投放区"),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    DText(if (overDropArea) "✨ 松手生成 MR 便笺" else "📌 拖到这里 / 点击生成 MR 便笺", 17, bold = true)
                    DText("直接拖卡片过来，或点此立即弹出当前节点", 13, alpha = 0.85f)
                }
            }
            if (editing && selected != null) {
                key(selected.id) {
                    val panel = Modifier.width(380.dp).fillMaxHeight()
                    if (selected.pending) {
                        ScrollBody(panel.glass(18, Brand.paper).padding(12.dp)) {
                            val status = reviewById[selected.id]?.status ?: ReviewStatus.PENDING
                            WorkspaceAction("收起节点详情", secondary = true) { editing = false }
                            Caption(status.label)
                            if (store.can(TeamAction.EDIT, selected)) NodeEditFields(selected, store)
                            else {
                                DText(selected.title, 20, bold = true)
                                DocumentBody(selected.body)
                            }
                            WorkspaceAction("打开评审", secondary = true) {
                                store.locateReview(selected.id)
                                navigator.openWindowContainer(Windows.Assistant, tag = Windows.Assistant)
                            }
                            NodeDeleteActions(selected, store) { editing = false }
                            NodeComments(selected, store)
                        }
                    } else CanvasNodeEditor(selected, store, panel, onAddChild = {
                        childParentId = selected.id
                        adding = true
                    }, onClose = { editing = false })
                }
            }
        }
        if (adding) WorkspaceCard {
            val parentId = childParentId
            val parent = state.nodes.firstOrNull { it.id == parentId && !it.pending }
            if (parentId != null) Caption(parent?.let { "添加子节点 · ${it.title}" } ?: "父节点已不可用")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextField(title, { title = it.take(120) }, modifier = Modifier.weight(1f).testTag("便笺标题"),
                    placeholder = { Text("便笺标题") }, singleLine = true)
                TextField(body, { body = it.take(12000) }, modifier = Modifier.weight(2f).testTag("便笺正文"),
                    placeholder = { Text("正文（选填）") }, singleLine = true)
                WorkspaceAction(if (parentId == null) "创建便笺" else "创建子节点",
                    enabled = title.isNotBlank() && (parentId == null || parent != null),
                    denied = store.lock(TeamAction.CREATE)) {
                    if (parentId == null) store.addIdea(title, body)
                    else store.addChildIdea(parentId, title, body)
                    store.locate(store.state.selectedId)
                    title = ""
                    body = ""
                    adding = false
                    editing = true
                }
                WorkspaceAction("取消新建", secondary = true) { adding = false }
            }
        }
        if (notice.isNotBlank()) Caption(notice)
        ActionRow(Modifier.glass(24, ChipFill).padding(8.dp)) {
            WorkspaceAction("新建便笺", icon = "add.svg", denied = store.lock(TeamAction.CREATE)) {
                adding = !adding || childParentId != null
                childParentId = null
            }
            WorkspaceAction("撤销", store.canUndo, secondary = true, denied = store.lock(TeamAction.UNDO)) { store.undo() }
            WorkspaceAction("固定到 MR 空间", selected != null, secondary = true, denied = store.lock(TeamAction.PIN)) { selected?.let { pinNode(it.id) } }
            if (!editing) WorkspaceAction("编辑节点", selected != null, secondary = true) { editing = true }
            SpaceLayout.entries.forEach { layout ->
                ToggleableChip(label = { Text(layout.label) }, isToggleOn = state.layout == layout,
                    onClick = { if (layoutEnabled && state.layout != layout) onLayout(layout) })
            }
            WorkspaceAction("重置布局", layoutEnabled, secondary = true) { onLayout(SpaceLayout.COLLABORATION) }
            Windows.satellites.forEach { id ->
                val label = when (id) {
                    Windows.Workbench -> "工作台"
                    Windows.Assistant -> "评审"
                    Windows.Artifacts -> "知识库"
                    else -> "飞书"
                }
                WorkspaceAction(label, layoutEnabled, secondary = true) { navigator.openWindowContainer(id, tag = id) }
            }
        }
        if (store.persistenceMessage.contains("失败")) Caption(store.persistenceMessage)
    }
}

@Composable
private fun CanvasNodeEditor(
    node: WorkspaceNode, store: WorkspaceStore, modifier: Modifier,
    onAddChild: () -> Unit, onClose: () -> Unit
) {
    val editDenied = store.lock(TeamAction.EDIT, node)
    var createTask by rememberSaveable { mutableStateOf(false) }
    var taskTitle by rememberSaveable { mutableStateOf("") }
    val navigator = LocalSpatialNavigator.current
    ScrollBody(modifier.glass(18, Brand.paper).padding(12.dp)) {
        ActionRow {
            KindBadge(node.kind)
            WorkspaceAction("收起节点详情", secondary = true, onClick = onClose)
        }
        if (node.kind == NodeKind.TASK) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = node.completed, onCheckedChange = { store.toggleTask(node.id) }, enabled = store.can(TeamAction.EDIT, node),
                    modifier = Modifier.semantics { contentDescription = "任务完成状态" })
                Caption(if (node.completed) "已完成" else "标记完成")
            }
        }
        if (node.kind != NodeKind.DECISION || editDenied == null) NodeEditFields(node, store)
        else {
            DText(node.title, 20, bold = true)
            DocumentBody(node.body)
        }
        WorkspaceAction("添加子节点", secondary = true, icon = "add.svg",
            denied = store.lock(TeamAction.CREATE), onClick = onAddChild)
        if (node.kind == NodeKind.DECISION) {
            WorkspaceAction("由决议创建任务", secondary = true, icon = "task.svg", denied = store.lock(TeamAction.TASK)) { createTask = !createTask }
            if (createTask) {
                EditField("任务标题", taskTitle) { taskTitle = it }
                WorkspaceAction("创建任务", enabled = taskTitle.isNotBlank(), denied = store.lock(TeamAction.TASK)) {
                    store.addTask(node.id, taskTitle)
                    store.locate(store.state.selectedId)
                    taskTitle = ""
                    createTask = false
                }
            }
        }
        if (node.kind == NodeKind.TASK || node.kind == NodeKind.DECISION) {
            var owner by rememberRemoteText(node.id, node.author)
            var due by rememberRemoteText(node.id, node.dueDate)
            EditField("负责人", owner, 80, readOnly = editDenied != null) { owner = it }
            EditField("截止日期（YYYY-MM-DD）", due, 10, readOnly = editDenied != null) { due = it }
            val validDate = due.isBlank() || runCatching { java.time.LocalDate.parse(due) }.isSuccess
            WorkspaceAction("保存负责人和截止日期", validDate && (owner != node.author || due != node.dueDate), secondary = true, denied = editDenied) {
                store.editDeliveryDetails(node.id, owner, due)
            }
        }
        if (node.note.isNotBlank()) Caption("空间便笺备注 · ${node.note}")
        WorkspaceAction("查看关联证据", secondary = true) {
            store.openEvidence()
            navigator.openWindowContainer(Windows.Artifacts, tag = Windows.Artifacts)
        }
        NodeDeleteActions(node, store, onClose)
        if (editDenied != null) Caption(editDenied)
        NodeComments(node, store)
    }
}

@Composable
private fun NodeEditFields(node: WorkspaceNode, store: WorkspaceStore) {
    val denied = store.lock(TeamAction.EDIT, node)
    var title by rememberRemoteText(node.id, node.title)
    var body by rememberRemoteText(node.id, node.body)
    EditField("节点标题", title, readOnly = denied != null) { title = it }
    NotesField("节点正文", body, enabled = denied == null) { body = it }
    WorkspaceAction("保存修改", title.isNotBlank() && (title != node.title || body != node.body), denied = denied) {
        store.edit(node.id, title, body)
    }
}

@Composable
private fun NodeDeleteActions(node: WorkspaceNode, store: WorkspaceStore, onDeleted: () -> Unit) {
    if (store.state.nodes.size == 1 || store.state.artifacts.any { it.sourceNodeId == node.id }) return
    var deleting by rememberSaveable(node.id) { mutableStateOf(false) }
    val denied = store.lock(TeamAction.DELETE, node)
    if (deleting) {
        ActionRow {
            WorkspaceAction("确认删除", denied = denied) {
                store.deleteIdea(node.id)
                if (store.state.nodes.none { it.id == node.id }) onDeleted()
            }
            WorkspaceAction("取消", secondary = true) { deleting = false }
        }
    } else WorkspaceAction("删除节点", secondary = true, denied = denied) { deleting = true }
}

@Composable
private fun NodeComments(node: WorkspaceNode, store: WorkspaceStore) {
    var comment by rememberSaveable(node.id) { mutableStateOf("") }
    HorizontalDivider()
    node.comments.forEach { Caption("${it.author} · ${it.text}") }
    NotesField("补充讨论", comment, 4000) { comment = it }
    WorkspaceAction("发布讨论", comment.isNotBlank(), secondary = true) {
        store.comment(node.id, comment)
        comment = ""
    }
}

@Composable
fun PinPage(slot: Int) {
    val store = workspaceStore()
    val navigator = LocalSpatialNavigator.current
    val node = store.state.nodes.firstOrNull { it.id == store.state.pins[slot] }
    LaunchedEffect(node == null) { if (node == null) navigator.closeWindowContainer() }
    if (node == null) return
    WorkspacePage("空间便笺 $slot", "Branch.svg") {
        ScrollBody(Modifier.weight(1f)) {
            DText(node.title, 20, bold = true)
            if (node.kind == NodeKind.TASK) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Checkbox(checked = node.completed, onCheckedChange = { store.toggleTask(node.id) }, enabled = store.can(TeamAction.EDIT, node),
                        modifier = Modifier.semantics { contentDescription = "任务完成状态" })
                    Caption(if (node.completed) "已完成" else "标记完成")
                }
            }
            if (node.body.isNotBlank()) DocumentBody(node.body)
            if (store.can(TeamAction.EDIT, node)) NotesField("空间便笺备注", node.note) { store.editPinNote(node.id, it) }
            else {
                if (node.note.isNotBlank()) DocumentBody(node.note)
                Caption(store.denial(TeamAction.EDIT))
            }
        }
        ActionRow {
            WorkspaceAction("回到画布") { store.locate(node.id) }
            WorkspaceAction("移除便笺", secondary = true, denied = store.lock(TeamAction.PIN)) {
                store.unpin(slot)
                navigator.closeWindowContainer()
            }
        }
    }
}


@Composable
fun AssistantPage() {
    val store = workspaceStore()
    val state = store.state
    val navigator = LocalSpatialNavigator.current
    val focus = store.reviewFocus
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    val byId = remember(state.proposals) { state.proposals.associateBy { it.nodeId } }
    val queue = remember(state.nodes, byId) {
        state.nodes.filter { node ->
            node.pending && byId[node.id]?.status in setOf(null, ReviewStatus.PENDING, ReviewStatus.EXPIRED)
        }.sortedBy { byId[it.id]?.status == ReviewStatus.EXPIRED }
    }
    LaunchedEffect(focus, tab) {
        if (focus.first.isEmpty()) return@LaunchedEffect
        if (tab != 0) return@LaunchedEffect
        val index = queue.indexOfFirst { it.id == focus.first }
        if (index >= 0) listState.scrollToItem(index)
    }
    LaunchedEffect(focus) { if (focus.first.isNotEmpty()) tab = 0 }
    val deadline = store.nextInspectionAt
    var clock by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(deadline) {
        clock = System.currentTimeMillis()
        if (deadline != null) while (true) {
            delay(1000)
            clock = System.currentTimeMillis()
        }
    }
    val changes = remember(state.nodes, state.evidence, state.inspected, state.proposals) { WorkspaceReview.diff(state) }
    val currentSources = remember(state.nodes, state.evidence, state.proposals) { WorkspaceReview.snapshot(state) }
    val remaining = deadline?.let { (it - clock + 999).coerceAtLeast(0) / 1000 }
    val inspectDenied = store.lock(TeamAction.INSPECT)
    val reviewDenied = store.lock(TeamAction.REVIEW)
    WorkspacePage("编排与评审", "ai_stars.svg") {
        // 总 Agent 定时巡检仪表盘头卡
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .background(Brush.horizontalGradient(listOf(Color(0x446D4AFF), Color(0x333B72FF))))
                .border(1.dp, Color.White.copy(alpha = 0.24f), RoundedCornerShape(16.dp))
                .padding(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.spatial_agent), null, Modifier.size(40.dp))
                Column {
                    DText("海盐 · 总 Agent 编排引擎", 15, bold = true)
                    DText(
                        remaining?.let { "距下次自动巡检：${it / 60} 分 ${it % 60} 秒" } ?: "定时巡检已暂停",
                        12, alpha = 0.85f
                    )
                }
            }
            if (store.inspectionSummary.isNotBlank()) Caption(store.inspectionSummary)
            WorkspaceAction("⚡ 立即巡检", icon = "ai_stars.svg", denied = inspectDenied) { store.inspect(); tab = 0 }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WorkspaceStatTile("+${changes.count { it.kind == ChangeKind.ADDED }}", "新增 Idea", Brand.decisionInk, Modifier.weight(1f))
            WorkspaceStatTile("~${changes.count { it.kind == ChangeKind.MODIFIED }}", "修改变动", Brand.brandBlue, Modifier.weight(1f))
            WorkspaceStatTile("${queue.size}", "待审提案", Brand.ideaInk, Modifier.weight(1f))
        }
        WorkspaceTabs(listOf("待审", "运行记录"), tab) { tab = it }
        ActionRow {
            InspectionInterval.entries.forEach { interval ->
                ToggleableChip(label = { Text(if (inspectDenied == null) interval.label else "🔒 ${interval.label}") },
                    isToggleOn = state.interval == interval, enabled = inspectDenied == null, onClick = { store.setInterval(interval) })
            }
        }
        if (reviewDenied != null) Caption(reviewDenied)
        if (tab == 0) {
            if (queue.isEmpty()) Caption("暂无待审提案")
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(queue, key = { it.id }) { node ->
                    val proposal = byId[node.id]
                    val status = proposal?.let { WorkspaceReview.proposalStatus(it, currentSources) } ?: ReviewStatus.PENDING
                    var rewrite by rememberSaveable { mutableStateOf(false) }
                    var rewritten by rememberRemoteText(node.id, node.body)
                    WorkspaceCard(Modifier.testTag("review.${node.id}")) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Chip(label = { Text(status.label) }, onClick = null)
                            if (focus.first == node.id) Caption("来自画布定位")
                            Caption(proposal?.kind?.label ?: "待确认观点")
                        }
                        DText(node.title, 20, bold = true)
                        DocumentBody(node.body)
                        proposal?.diffs.orEmpty().forEach { change ->
                            HorizontalDivider()
                            if (change.before == change.after) {
                                Caption("来源 · ${change.after?.title}\n${change.after?.body}")
                            } else {
                                Caption("${change.kind.label} · ${(change.after ?: change.before)?.title}")
                                change.before?.let { Caption("− ${it.title}\n${it.body}") }
                                change.after?.let { Caption("+ ${it.title}\n${it.body}") }
                            }
                            val source = change.key.substringAfter(':')
                            val evidence = state.evidence.firstOrNull { it.id == source && change.key.startsWith("evidence:") }
                            val nodeSource = state.nodes.firstOrNull { it.id == source && change.key.startsWith("node:") }
                            ActionRow {
                                if (nodeSource != null) WorkspaceAction("定位来源节点", secondary = true) { store.locate(source) }
                                if (evidence != null) WorkspaceAction("定位来源证据", secondary = true) {
                                    store.openEvidence(evidence.id)
                                    navigator.openWindowContainer(Windows.Artifacts, tag = Windows.Artifacts)
                                }
                                evidence?.nodeIds?.firstOrNull()?.let { linked ->
                                    WorkspaceAction("定位关联节点", secondary = true) { store.locate(linked) }
                                }
                            }
                        }
                        if (proposal == null) {
                            WorkspaceAction("定位来源节点", secondary = true) { store.locate(node.id) }
                        }
                        if (status == ReviewStatus.PENDING) {
                            ActionRow {
                                WorkspaceAction("采纳为决议", denied = reviewDenied) { store.review(node.id, true); store.locate(node.id) }
                                WorkspaceAction("改写后确认", secondary = true, denied = reviewDenied) { rewrite = !rewrite }
                                WorkspaceAction("退回", secondary = true, denied = reviewDenied) { store.review(node.id, false) }
                            }
                            if (rewrite) {
                                NotesField("改写决议正文", rewritten) { rewritten = it }
                                WorkspaceAction("确认改写", rewritten.isNotBlank(), denied = reviewDenied) {
                                    store.review(node.id, true, rewritten)
                                    store.locate(node.id)
                                }
                            }
                        } else Caption("来源已变化。可重新巡检后审阅最新版本。")
                    }
                }
            }
        } else {
            ScrollBody(Modifier.weight(1f)) {
                if (state.runs.isEmpty()) Caption("暂无巡检运行记录")
                state.runs.forEach { run ->
                    WorkspaceCard {
                        DText(formatTime(run.at), 18, bold = true)
                        Caption("新增 ${run.added} · 修改 ${run.modified} · 删除 ${run.deleted} · 生成 ${run.proposals} 条提案")
                    }
                }
                state.proposals.filter { it.status == ReviewStatus.CONFIRMED || it.status == ReviewStatus.RETURNED }.forEach { proposal ->
                    val node = state.nodes.firstOrNull { it.id == proposal.nodeId } ?: return@forEach
                    Caption("${proposal.status.label} · ${node.title}")
                }
            }
        }
    }
}

@Composable
fun ArtifactsPage() {
    val context = LocalContext.current
    val store = workspaceStore()
    val state = store.state
    val focus = store.evidenceFocus
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var evidenceOpen by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var entryTitle by rememberSaveable { mutableStateOf("") }
    var entryBody by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val activeEvidence = state.evidence.sortedByDescending { state.selectedId in it.nodeIds }
    LaunchedEffect(focus) { if (focus.second > 0) tab = 0 }
    LaunchedEffect(focus, tab) {
        if (tab == 0 && focus.first.isNotEmpty()) {
            val index = activeEvidence.indexOfFirst { it.id == focus.first }
            if (index >= 0) listState.scrollToItem(index)
        }
    }
    LaunchedEffect(state.selectedId) {
        if (tab == 0 && activeEvidence.firstOrNull()?.nodeIds?.contains(state.selectedId) == true) listState.scrollToItem(0)
    }
    WorkspacePage("项目知识库", "File.svg") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WorkspaceStatTile("${state.evidence.size}", "共享证据", Brand.brandBlue, Modifier.weight(1f))
            WorkspaceStatTile("${state.nodes.count { it.kind == NodeKind.DECISION && !it.pending }}", "确认决议", Brand.decisionInk, Modifier.weight(1f))
            WorkspaceStatTile("${state.artifacts.size}", "沉淀产物", Brand.artifactInk, Modifier.weight(1f))
        }
        WorkspaceTabs(listOf("证据", "成果"), tab) { tab = it; notice = "" }
        if (tab == 0) {
            if (evidenceOpen) {
                WorkspaceCard {
                    EditField("证据标题", entryTitle) { entryTitle = it }
                    EditField("外链（可选）", url, 2048) { url = it }
                    NotesField("访谈、调研资料或飞书妙记片段", entryBody) { entryBody = it }
                    val validUrl = url.isBlank() || FeishuBridge.isWebLink(url)
                    if (!validUrl) Caption("请输入有效的 HTTP 或 HTTPS 链接")
                    ActionRow {
                        WorkspaceAction("保存证据", entryTitle.isNotBlank() && validUrl,
                            denied = store.lock(if (editingId == null) TeamAction.EVIDENCE else TeamAction.MANAGE_EVIDENCE)) {
                            store.saveEvidence(editingId, entryTitle, entryBody, url)
                            evidenceOpen = false
                        }
                        WorkspaceAction("取消", secondary = true) { evidenceOpen = false }
                    }
                }
            } else WorkspaceAction("新增证据", icon = "add.svg", denied = store.lock(TeamAction.EVIDENCE)) {
                editingId = null; entryTitle = ""; entryBody = ""; url = ""; evidenceOpen = true
            }
            if (notice.isNotBlank()) Caption(notice)
            if (activeEvidence.isEmpty()) Caption("暂无项目证据")
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(activeEvidence, key = { it.id }) { entry ->
                    val linked = state.selectedId in entry.nodeIds
                    var deleting by rememberSaveable { mutableStateOf(false) }
                    WorkspaceCard(Modifier.testTag("evidence.${entry.id}")) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (linked || focus.first == entry.id) BrandIcon("check.svg", tint = Brand.brandBlue)
                            val firstLink = entry.nodeIds.firstOrNull()
                            val titleAction = if (firstLink == null) Modifier else Modifier.spatialHoverEffect()
                                .clickable(role = Role.Button, onClickLabel = "定位画布节点") { store.locate(firstLink) }
                            DText(entry.title, 20, bold = true, modifier = titleAction)
                        }
                        if (linked) Chip(label = { Text("已关联当前节点") }, onClick = null)
                        if (entry.body.isNotBlank()) DocumentBody(entry.body)
                        if (entry.url.isNotBlank()) Caption(entry.url)
                        ActionRow {
                            if (entry.url.isNotBlank()) WorkspaceAction("在浏览器打开", secondary = true) {
                                notice = FeishuBridge.openExternalBrowser(context, entry.url)
                            }
                            WorkspaceAction("🔗 关联到当前画布节点", enabled = state.selected != null && !linked, secondary = true,
                                denied = store.lock(TeamAction.EVIDENCE)) {
                                store.linkEvidence(entry.id, state.selectedId)
                            }
                        }
                        entry.nodeIds.forEach { nodeId ->
                            val source = state.nodes.firstOrNull { it.id == nodeId } ?: return@forEach
                            WorkspaceAction("定位 · ${source.title.take(24)}", secondary = true) { store.locate(nodeId) }
                        }
                        ActionRow {
                            WorkspaceAction("编辑证据", secondary = true, denied = store.lock(TeamAction.MANAGE_EVIDENCE)) {
                                editingId = entry.id; entryTitle = entry.title; entryBody = entry.body; url = entry.url
                                evidenceOpen = true
                            }
                            WorkspaceAction(if (deleting) "确认删除证据" else "删除证据", secondary = true,
                                denied = store.lock(TeamAction.MANAGE_EVIDENCE)) {
                                if (deleting) store.deleteEvidence(entry.id) else deleting = true
                            }
                            if (deleting) WorkspaceAction("取消", secondary = true) { deleting = false }
                        }
                    }
                }
            }
        } else {
            var selectedVersion by rememberSaveable { mutableStateOf<String?>(null) }
            var writing by rememberSaveable { mutableStateOf(false) }
            var sourceId by rememberSaveable { mutableStateOf<String?>(null) }
            var title by rememberSaveable { mutableStateOf("") }
            var markdown by rememberSaveable { mutableStateOf("") }
            val artifact = state.artifacts.firstOrNull { it.id == selectedVersion }
            ScrollBody(Modifier.weight(1f)) {
                Text("已确认决议", style = PicoTheme.typography.titleSmall)
                val decisions = state.nodes.filter { it.kind == NodeKind.DECISION && !it.pending }
                if (decisions.isEmpty()) Caption("暂无已确认决议")
                decisions.forEach { node ->
                    WorkspaceCard {
                        DText(node.title, 20, bold = true)
                        DocumentBody(node.body)
                        ActionRow {
                            WorkspaceAction("回到画布", secondary = true) { store.locate(node.id) }
                            node.parentId?.let { source ->
                                WorkspaceAction("定位来源", secondary = true) { store.locate(source) }
                            }
                        }
                    }
                }
                HorizontalDivider()
                Text("Markdown 版本历史", style = PicoTheme.typography.titleSmall)
                ActionRow {
                    WorkspaceAction("保存 Markdown 版本", enabled = state.selected != null, secondary = true, denied = store.lock(TeamAction.ARTIFACT)) {
                        val selected = state.selected ?: return@WorkspaceAction
                        sourceId = selected.id
                        title = selected.title
                        markdown = WorkspaceOperations.localDraft(state)
                        writing = true
                    }
                }
                if (writing) {
                    WorkspaceCard {
                        EditField("版本标题", title) { title = it }
                        NotesField("Markdown 正文", markdown, 24000) { markdown = it }
                        WorkspaceAction("保存版本", title.isNotBlank() && markdown.isNotBlank() &&
                            state.nodes.any { it.id == sourceId }, denied = store.lock(TeamAction.ARTIFACT)) {
                            sourceId?.let { store.saveArtifact(title, markdown, it) }
                            selectedVersion = store.state.artifacts.firstOrNull()?.id
                            writing = false
                        }
                    }
                }
                state.artifacts.forEach { version ->
                    WorkspaceAction("${version.title} · ${formatTime(version.createdAt)}", secondary = version.id != selectedVersion) {
                        selectedVersion = version.id
                    }
                }
                if (artifact != null) {
                    WorkspaceCard {
                        SelectionContainer { DocumentBody(artifact.markdown) }
                        ActionRow {
                            WorkspaceAction("复制 Markdown", secondary = true) {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("Co-Lab Markdown", artifact.markdown))
                                notice = "已复制 Markdown"
                            }
                            WorkspaceAction("定位来源节点", secondary = true) { store.locate(artifact.sourceNodeId) }
                        }
                        if (notice.isNotBlank()) Caption(notice)
                    }
                }
            }
        }
    }
}

internal fun formatTime(timestamp: Long): String = DateFormat.getDateTimeInstance().format(Date(timestamp))
