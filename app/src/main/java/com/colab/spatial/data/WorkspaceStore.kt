package com.colab.spatial.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.UUID

interface WorkspaceRepository {
    fun load(): WorkspaceState?
    fun save(state: WorkspaceState): Boolean
}

class LocalWorkspaceRepository(context: Context) : WorkspaceRepository {
    private val preferences = context.applicationContext.getSharedPreferences("colab_workspace_v1", Context.MODE_PRIVATE)
    override fun load(): WorkspaceState? = preferences.getString("snapshot", null)?.let(WorkspaceCodec::decode)
    override fun save(state: WorkspaceState): Boolean = preferences.edit().putString("snapshot", WorkspaceCodec.encode(state)).commit()
}

/** Mutations and scheduling run on the main dispatcher. Every window observes this same application store. */
class WorkspaceStore(
    private val repository: WorkspaceRepository,
    private val scope: CoroutineScope? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val sendCard: suspend (FeishuSettings, WorkspaceNode, String) -> FeishuPushResult = FeishuBridge::deliverCard,
    private val waitForInspection: suspend (Long) -> Unit = { delay(it) },
    private val teamStorage: TeamStorage? = null,
    private val teamRemote: TeamRemote = RemoteSyncClient(),
    private val ecnuPreferences: android.content.SharedPreferences? = null
) {
    private var ecnuKey by mutableStateOf(ecnuPreferences?.getString("ECNU_API_KEY", "").orEmpty())
    val ecnuConfigured: Boolean get() = ecnuKey.isNotBlank()
    var inspectionSummary by mutableStateOf("")
        private set
    private var inspectionRequest = 0
    var agentStatus by mutableStateOf("")
        private set

    var ecnuFeedback by mutableStateOf("")
        private set
    var ecnuTesting by mutableStateOf(false)
        private set

    fun saveEcnuKey(value: String): Boolean {
        val key = value.trim()
        if (ecnuPreferences?.edit()?.putString("ECNU_API_KEY", key)?.commit() != true) {
            ecnuFeedback = "密钥保存失败，请重试。"
            return false
        }
        ecnuKey = key
        ecnuFeedback = if (key.isBlank()) "ECNU 密钥已清除。" else "ECNU 密钥已保存。"
        return true
    }

    fun testEcnu() {
        val key = ecnuKey
        val appScope = scope ?: return
        if (key.isBlank() || ecnuTesting) return
        ecnuTesting = true
        ecnuFeedback = "正在测试两个模型…"
        appScope.launch {
            try {
                ecnuFeedback = listOf("ecnu-plus", "ecnu-max").map { model ->
                    val reply = EcnuClient.complete(key, model, "只回复 OK。", "连接测试")
                    if (reply == null) "$model 未返回结果" else "$model 测试通过"
                }.joinToString(" · ")
            } finally {
                ecnuTesting = false
            }
        }
    }

    var persistenceMessage by mutableStateOf("已保存在本机 · 单人模式")
        private set
    var state by mutableStateOf(runCatching { repository.load() ?: WorkspaceSeed.create() }.getOrElse {
        persistenceMessage = "本地数据读取失败，原记录已保留，当前使用示例。"
        WorkspaceSeed.create()
    })
        private set
    private val readFailed = persistenceMessage.startsWith("本地数据读取失败")
    private var history by mutableStateOf(listOf<Pair<WorkspaceState, WorkspaceState>>())
    val canUndo: Boolean get() = history.isNotEmpty()
    var canvasFocus by mutableStateOf(Pair("", 0))
        private set
    var evidenceFocus by mutableStateOf(Pair("", 0))
        private set
    var reviewFocus by mutableStateOf(Pair("", 0))
        private set
    var workbenchStartTab by mutableStateOf(0)
        private set
    var nextInspectionAt by mutableStateOf<Long?>(null)
        private set
    private var inspectionJob: Job? = null
    var returnRequest by mutableStateOf(0)
        private set

    var teamSettings by mutableStateOf(teamStorage?.loadSettings() ?: TeamSettings())
        private set
    val teamRole: TeamRole get() = teamSettings.role
    var teamStatus by mutableStateOf<TeamSyncStatus>(TeamSyncStatus.Local)
        private set
    var authBusy by mutableStateOf(false)
        private set
    var pendingTeamSession by mutableStateOf<TeamSettings?>(null)
        private set
    private var createRequestId: String? = null
    var authMessage by mutableStateOf("")
        private set
    var permissionMessage by mutableStateOf("")
        private set
    private var anchor = state.sharedSnapshot()
    private var acceptedRevision: Int? = null
    private var syncJob: Job? = null
    private var syncActive = false
    private var rejectedAt: Int? = null
    private var trackedDeliveries = 0
    private val syncSignal = Channel<Unit>(Channel.CONFLATED)
    private var generation = 0

    fun can(action: TeamAction, node: WorkspaceNode? = null): Boolean = when (teamRole) {
        TeamRole.OWNER -> true
        TeamRole.EDITOR -> when (action) {
            TeamAction.CREATE, TeamAction.EVIDENCE, TeamAction.PIN -> true
            TeamAction.EDIT, TeamAction.DELETE -> node != null && !node.pending && node.kind != NodeKind.DECISION &&
                (node.createdBy ?: node.author) == teamSettings.actorName
            else -> false
        }
        TeamRole.VIEWER -> false
    }

    val canDeliver: Boolean get() = can(TeamAction.DELIVER) && (!teamSettings.configured || teamStatus is TeamSyncStatus.Connected)

    fun denial(action: TeamAction): String = "🔒 权限不足：" + when {
        teamRole == TeamRole.VIEWER -> "访客仅可浏览和补充讨论"
        else -> action.denial
    }

    fun requirePermission(action: TeamAction, node: WorkspaceNode? = null): Boolean {
        if (can(action, node)) {
            permissionMessage = ""
            return true
        }
        permissionMessage = denial(action)
        return false
    }

    fun switchRole(role: TeamRole) {
        if (role == teamRole || teamSettings.accountName.isNotBlank() || authBusy) return
        val next = teamSettings.copy(role = role, actorName = role.actor, token = "")
        configureTeam(next.copy(token = teamStorage?.tokenFor(next).orEmpty()))
    }

    fun signIn(server: String, username: String, password: String) = authenticate(server, username, password, null)

    fun registerAccount(server: String, username: String, password: String, inviteCode: String = "") =
        authenticate(server, username, password, inviteCode.trim())

    private fun authenticate(server: String, username: String, password: String, inviteCode: String?) {
        val url = server.trim().trimEnd('/')
        val account = username.trim().lowercase()
        if (authBusy || pendingTeamSession != null || teamSettings.accountName.isNotBlank()) return
        authMessage = ""
        if (!TeamSettings.validLoginServer(url)) {
            authMessage = "请输入 HTTPS 服务器地址。本机调试可使用 localhost。"
            return
        }
        if (!account.matches(Regex("[a-z0-9_.-]{1,64}")) || password.isEmpty() || password.length > 128) {
            authMessage = "请输入有效的账号和密码。"
            return
        }
        if (inviteCode != null && (account.length < 3 || password.length < 12)) {
            authMessage = "注册需要至少 3 位账号和 12 位密码。"
            return
        }
        val appScope = scope ?: run {
            authMessage = "登录服务尚未就绪，请重试。"
            return
        }
        authBusy = true
        appScope.launch {
            try {
                pendingTeamSession = if (inviteCode == null) teamRemote.login(url, account, password)
                else teamRemote.register(url, account, password, inviteCode)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: SyncRejected) {
                authMessage = rejected.message.orEmpty()
            } catch (_: Exception) {
                authMessage = "无法连接账号服务，请检查服务器地址和网络后重试。"
            } finally {
                authBusy = false
            }
        }
    }

    fun joinRoom(roomCode: String) = enterRoom(roomCode.trim())

    fun createRoom() = enterRoom(null)

    private fun enterRoom(room: String?) {
        val session = pendingTeamSession ?: teamSettings.takeIf { it.accountName.isNotBlank() } ?: return
        if (authBusy) return
        authMessage = ""
        if (room != null && !TeamSettings.validRoom(room)) {
            authMessage = "请输入有效的房间号，可使用字母、数字、短横线和下划线。"
            return
        }
        val appScope = scope ?: return
        authBusy = true
        appScope.launch {
            try {
                val admission = if (room == null) {
                    val requestId = createRequestId ?: UUID.randomUUID().toString().also { createRequestId = it }
                    teamRemote.createRoom(session, requestId)
                } else teamRemote.joinRoom(session, room)
                if (!applyTeamSettings(admission.settings, admission.cloud)) {
                    authMessage = permissionMessage.ifBlank { "本机缓存保存失败，请重试。" }
                } else {
                    pendingTeamSession = null
                    createRequestId = null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: SyncRejected) {
                authMessage = rejected.message.orEmpty()
            } catch (_: Exception) {
                authMessage = "无法${if (room == null) "创建" else "加入"}房间，请检查网络后重试。"
            } finally {
                authBusy = false
            }
        }
    }

    fun signOut(): Boolean {
        val pending = pendingTeamSession
        val session = pending ?: teamSettings
        if (session.accountName.isBlank() || authBusy) return false
        if (pending == null && !applyTeamSettings(TeamSettings(roomId = session.roomId))) {
            authMessage = permissionMessage.ifBlank { "本机缓存保存失败，请重试。" }
            return false
        }
        pendingTeamSession = null
        createRequestId = null
        if (pending == null) teamStorage?.clearSession(session)
        authMessage = ""
        scope?.launch {
            try {
                teamRemote.logout(session)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Local sign-out is complete. An unreachable session expires on the server.
            }
        }
        return true
    }

    fun configureTeam(settings: TeamSettings): Boolean =
        !authBusy && teamSettings.accountName.isBlank() && settings.accountName.isBlank() && applyTeamSettings(settings)

    private fun applyTeamSettings(settings: TeamSettings, checkedRoom: CloudSnapshot? = null): Boolean {
        val next = settings.copy(serverUrl = settings.serverUrl.trim().trimEnd('/'), roomId = settings.roomId.trim(),
            actorName = settings.actorName.trim(), token = settings.token.trim())
        if ((next.configured && !TeamSettings.validServer(next.serverUrl)) || !TeamSettings.validRoom(next.roomId) ||
            next.actorName.isBlank() || next.actorName.length > 80 || next.token.any { it.isISOControl() }) return false
        if (next == teamSettings) {
            syncNow()
            return true
        }
        if (trackedDeliveries > 0) {
            permissionMessage = "飞书交付处理中，请在回执更新后切换身份或房间。"
            return false
        }
        val previous = teamSettings
        val original = state
        val oldRoomState = anchor.takeIf {
            acceptedRevision != null && previous.roomKey == next.roomKey && previous.token.isBlank() && next.token.isBlank()
        }
        if (previous.configured && !persistCurrent()) return false
        syncJob?.cancel()
        generation++
        syncActive = false
        teamSettings = next
        teamStorage?.saveSettings(next)
        if (previous.profile != next.profile) {
            history = emptyList()
            val local = if (!previous.configured) original else loadLocal()
            if (next.configured) loadCloud(oldRoomState ?: local, original.takeIf { previous.roomKey == next.roomKey })
            else {
                state = local
                anchor = state.sharedSnapshot()
                acceptedRevision = null
            }
        }
        if (checkedRoom != null && acceptedRevision == null) {
            anchor = checkedRoom.snapshot.sharedSnapshot()
            acceptedRevision = checkedRoom.revision
            state = checkedRoom.snapshot.withLocalView(state)
            persistCurrent()
        }
        permissionMessage = ""
        startSync()
        schedule()
        return true
    }

    private fun loadLocal(): WorkspaceState = runCatching { repository.load() }.getOrNull() ?: WorkspaceSeed.create()

    private fun loadCloud(initial: WorkspaceState, localView: WorkspaceState? = null) {
        val cached = teamStorage?.load(teamSettings)
        anchor = cached?.anchor ?: initial.sharedSnapshot()
        acceptedRevision = cached?.acceptedRevision
        state = cached?.working ?: localView?.let { initial.withLocalView(it) } ?: initial
    }

    fun syncNow() {
        if (teamSettings.configured) {
            rejectedAt = null
            syncSignal.trySend(Unit)
        }
    }

    private fun startSync() {
        rejectedAt = null
        if (!teamSettings.configured) {
            teamStatus = TeamSyncStatus.Local
            return
        }
        teamStatus = TeamSyncStatus.Connecting
        syncJob = scope?.launch {
            while (isActive) {
                syncOnce()
                withTimeoutOrNull(3000L) { syncSignal.receive() }
            }
        }
    }

    internal suspend fun syncOnce() {
        val settings = teamSettings
        if (!settings.configured || syncActive) return
        val requestGeneration = generation
        fun current() = generation == requestGeneration
        syncActive = true
        try {
            val remote = teamRemote.pull(settings)
            if (!current()) return
            if (remote == null && acceptedRevision != null) {
                teamStatus = TeamSyncStatus.Conflict("云端房间已不存在")
                return
            }
            if (remote == null && (teamRole != TeamRole.OWNER || rejectedAt == 0)) {
                teamStatus = TeamSyncStatus.Rejected("请由管理员初始化房间")
                return
            }
            if (remote != null) {
                if ((acceptedRevision ?: 0) > remote.revision) {
                    teamStatus = TeamSyncStatus.Conflict("云端版本倒退")
                    return
                }
                val receivedNewVersion = remote.revision != acceptedRevision
                if (receivedNewVersion) {
                    val working = mergeTeamSnapshots(anchor, state, remote.snapshot)
                    val intervalChanged = working.interval != state.interval
                    val remoteChanged = anchor.sharedContent() != remote.snapshot.sharedContent()
                    state = working
                    if (remoteChanged) history = emptyList()
                    anchor = remote.snapshot.sharedSnapshot()
                    acceptedRevision = remote.revision
                    if (intervalChanged) schedule()
                }
                if ((receivedNewVersion || persistenceMessage.contains("失败")) && !persistCurrent()) {
                    teamStatus = TeamSyncStatus.Offline(true)
                    return
                }
                if (state.sharedContent() == anchor.sharedContent()) {
                    if (rejectedAt == null) teamStatus = TeamSyncStatus.Connected(remote.revision, remote.updatedAt, remote.updatedBy)
                    return
                }
            }
            val expected = remote?.revision ?: 0
            val sent = state.sharedSnapshot().copy(revision = maxOf(state.revision, expected + 1))
            val receipt = try {
                teamRemote.push(settings, expected, sent)
            } catch (rejected: SyncRejected) {
                if (!current()) return
                val backup = teamStorage?.preserve(settings, state) ?: true
                if (backup) {
                    // Retain independent edits that arrived while the rejected request was in flight.
                    state = runCatching { mergeTeamSnapshots(sent, state, anchor) }
                        .getOrElse { anchor.withLocalView(state) }
                    history = emptyList()
                    rejectedAt = expected
                    persistCurrent()
                    schedule()
                }
                teamStatus = TeamSyncStatus.Rejected(rejected.message.orEmpty())
                return
            }
            if (!current()) return
            anchor = sent.copy(revision = receipt.revision)
            acceptedRevision = receipt.revision
            rejectedAt = null
            state = state.copy(revision = maxOf(state.revision, receipt.revision))
            persistCurrent()
            teamStatus = TeamSyncStatus.Connected(receipt.revision, receipt.updatedAt, settings.actorName)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SyncConflict) {
            if (current()) teamStatus = TeamSyncStatus.Conflict("其他成员刚保存，正在重新拉取")
        } catch (conflict: MergeConflict) {
            if (current()) teamStatus = TeamSyncStatus.Conflict(conflict.record)
        } catch (rejected: SyncRejected) {
            if (current()) teamStatus = TeamSyncStatus.Rejected(rejected.message.orEmpty())
        } catch (_: Exception) {
            if (current()) teamStatus = TeamSyncStatus.Offline(state.sharedContent() != anchor.sharedContent())
        } finally {
            if (current()) syncActive = false
        }
    }

    init {
        if (teamSettings.configured) loadCloud(state)
        // An interrupted HTTP request can have reached Feishu before the process exited.
        update(recordUndo = false) { current ->
            current.copy(receipts = current.receipts.map {
                if (it.status == DeliveryStatus.SENDING) it.copy(status = DeliveryStatus.UNKNOWN, message = "上次发送中断，请核对飞书群。") else it
            })
        }
        schedule()
        startSync()
    }

    private fun id() = UUID.randomUUID().toString()

    private fun update(
        recordUndo: Boolean = true, persist: Boolean = true, action: TeamAction? = null,
        nodeId: String? = null, transform: (WorkspaceState) -> WorkspaceState
    ) {
        if (action != null && !requirePermission(action, state.nodes.firstOrNull { it.id == nodeId })) return
        val next = transform(state)
        if (next == state) return
        val hasSharedEdit = next.sharedContent() != state.sharedContent()
        val updated = if (persist && teamRole == TeamRole.OWNER && hasSharedEdit) WorkspaceReview.expire(next) else next
        if (recordUndo) history = (history + (state to updated)).takeLast(20)
        val sharedChanged = teamSettings.configured && hasSharedEdit
        state = updated
        if (persist && persistCurrent() && sharedChanged) syncNow()
    }

    fun save(): Boolean = persistCurrent().also { if (it && teamSettings.configured) syncNow() }

    private fun persistCurrent(): Boolean {
        if (!teamSettings.configured && readFailed) return false
        val saved = runCatching {
            if (teamSettings.configured) teamStorage?.save(teamSettings, TeamCache(state, anchor, acceptedRevision)) ?: repository.save(state)
            else repository.save(state)
        }.getOrDefault(false)
        persistenceMessage = if (saved) "已保存在本机" else "本机保存失败，请重试"
        return saved
    }

    fun returnToProjectList() { returnRequest++ }
    fun prepareProject(agent: Boolean) { workbenchStartTab = if (agent) 1 else 0 }
    fun select(id: String) = update(recordUndo = false) { WorkspaceOperations.select(it, id) }
    fun locate(id: String) {
        if (state.nodes.none { it.id == id }) return
        select(id)
        canvasFocus = id to canvasFocus.second + 1
    }
    fun openEvidence(id: String = "") { evidenceFocus = id to evidenceFocus.second + 1 }
    fun locateReview(id: String) { reviewFocus = id to reviewFocus.second + 1 }
    fun addIdea(title: String, body: String) = update(action = TeamAction.CREATE) {
        WorkspaceOperations.addIdea(it, id(), title, body, author = teamSettings.actorName, createdBy = teamSettings.actorName)
    }
    val campusDemoNodeCount: Int
        get() = state.nodes.count { it.id.startsWith("demo-campus-") }

    fun loadCampusDemo() {
        val rootId = "demo-campus-guide"
        val rows = listOf(
            Triple("demo-campus-interview", "新生访谈摘录", "模拟访谈：第一次来校找不到报到点，到达后才发现忘带材料。希望引导页标明补领位置。"),
            Triple("demo-campus-notice", "报到地点", "模拟教务通知：普通新生统一在体育馆报到。"),
            Triple("demo-campus-volunteer", "报到地点", "模拟志愿者旧手册：普通新生统一在学生活动中心报到。"),
            Triple("demo-campus-access", "无台阶路线待核实", "南门至体育馆直达线路经过台阶。待实测东侧坡道坡度、入口宽度和开放时间。"),
            Triple("demo-campus-materials", "材料补领指引", "在报到页突出身份证、录取通知书和材料补领处。志愿者需确认体育馆服务台开放时间。"),
            Triple("demo-campus-pilot", "现场试点验收", "周五由 3 名志愿者试走。验收：5 分钟内找到报到点，所有人都能说出材料补领位置。"),
            Triple("demo-campus-delivery", "交付清单", "产品组更新路线卡片，志愿者组核验入口，现场负责人确认决议后发到飞书群。")
        )
        update(action = TeamAction.CREATE) { current ->
            val actor = teamSettings.actorName
            val root = WorkspaceOperations.addIdea(current, rootId, "新生报到路线",
                "演示资料。目标：从南门找到报到点、材料补领处和宿舍服务台。首版提供步行路线和无台阶备选路线。",
                sourceId = null, author = actor, createdBy = actor)
            val withNodes = rows.fold(root) { workspace, (nodeId, title, body) ->
                val parentId = when (nodeId) {
                    "demo-campus-materials" -> "demo-campus-interview"
                    "demo-campus-pilot" -> "demo-campus-access"
                    "demo-campus-delivery" -> "demo-campus-pilot"
                    else -> rootId
                }
                WorkspaceOperations.addIdea(workspace, nodeId, title, body, sourceId = parentId,
                    author = actor, createdBy = actor)
            }
            if (!can(TeamAction.EVIDENCE)) return@update withNodes
            val evidence = listOf(
                Evidence("demo-campus-evidence-interview", "模拟新生访谈纪要",
                    "受访者 A：报到前不知道要带什么。受访者 B：绕了两圈才找到服务台。", nodeIds = listOf(rootId, "demo-campus-interview", "demo-campus-materials")),
                Evidence("demo-campus-evidence-notice", "模拟教务通知 · 本学期",
                    "本学期普通新生统一前往体育馆报到。演示时以这份资料为准。", nodeIds = listOf("demo-campus-notice")),
                Evidence("demo-campus-evidence-volunteer", "模拟志愿者手册 · 上学期",
                    "旧手册列出的报到点为学生活动中心，待更新后再发给志愿者。", nodeIds = listOf("demo-campus-volunteer")),
                Evidence("demo-campus-evidence-pilot", "试点验收表",
                    "记录到达用时、是否找到材料补领处、是否遇到台阶，以及下一步负责人。", nodeIds = listOf("demo-campus-pilot", "demo-campus-delivery"))
            ).filter { sample -> withNodes.evidence.none { it.id == sample.id } }
            val withEvidence = if (evidence.isEmpty()) withNodes else withNodes.copy(
                revision = withNodes.revision + 1, evidence = withNodes.evidence + evidence)
            val outlineId = "demo-campus-outline"
            if (!can(TeamAction.ARTIFACT) || withEvidence.artifacts.any { it.id == outlineId }) return@update withEvidence
            val outline = WorkspaceArtifact(outlineId, "校园导览 · 试点执行大纲", """
                # 校园导览试点
                ## 目标
                从南门到报到点，沿途给出材料补领、无台阶入口和求助信息。
                ## 首版范围
                1. 南门至体育馆的步行指引。
                2. 东侧坡道的无台阶备选路线。
                3. 体育馆服务台、材料清单和补领位置。
                ## 待确认
                旧志愿者手册与本学期教务通知的报到地点冲突。先核对来源，再更新路线。
                ## 分工
                产品组更新路线卡，志愿者实测入口，现场负责人确认并发飞书。
                ## 验收
                三名志愿者从南门出发，五分钟内找到报到点，并能指出材料补领处。
            """.trimIndent(), rootId, now())
            withEvidence.copy(revision = withEvidence.revision + 1, artifacts = withEvidence.artifacts + outline)
        }
        if (state.nodes.any { it.id == rootId }) locate(rootId)
    }

    fun addChildIdea(parentId: String, title: String, body: String) = update(action = TeamAction.CREATE) { current ->
        if (current.nodes.none { it.id == parentId && !it.pending }) return@update current
        WorkspaceOperations.addIdea(current, id(), title, body, sourceId = parentId,
            author = teamSettings.actorName, createdBy = teamSettings.actorName)
    }
    fun edit(id: String, title: String, body: String) = update(action = TeamAction.EDIT, nodeId = id) { WorkspaceOperations.edit(it, id, title, body) }
    fun comment(nodeId: String, text: String) = update { WorkspaceOperations.comment(it, nodeId, id(), text, now(), teamSettings.actorName) }
    fun editPinNote(id: String, note: String) = update(action = TeamAction.EDIT, nodeId = id) { current ->
        val node = current.nodes.firstOrNull { it.id == id } ?: return@update current
        val value = note.take(12000)
        if (node.note == value) current else current.copy(revision = current.revision + 1,
            nodes = current.nodes.map { if (it.id == id) it.copy(note = value) else it })
    }
    fun makeTask(id: String) = update(action = TeamAction.TASK) { WorkspaceOperations.makeTask(it, id) }
    fun toggleTask(id: String) = update(action = TeamAction.EDIT, nodeId = id) { WorkspaceOperations.toggleTask(it, id) }
    fun move(id: String, x: Float, y: Float, maxY: Float) =
        update(action = TeamAction.EDIT, nodeId = id) { WorkspaceOperations.move(it, id, x, y, maxY) }

    fun addTask(decisionId: String, title: String) = update(action = TeamAction.TASK) { current ->
        val decision = current.nodes.firstOrNull { it.id == decisionId && it.kind == NodeKind.DECISION && !it.pending } ?: return@update current
        val taskId = id()
        val created = WorkspaceOperations.addIdea(current, taskId, title, "", decision.id, "", teamSettings.actorName)
        if (created == current) return@update current
        val (x, y) = WorkspaceOperations.freePosition(current.nodes.filter { it.kind == NodeKind.DECISION || it.kind == NodeKind.TASK })
        created.copy(nodes = created.nodes.map {
            if (it.id == taskId) it.copy(kind = NodeKind.TASK, x = x, y = y) else it
        })
    }
    fun saveArtifact(title: String, markdown: String, sourceId: String) = update(action = TeamAction.ARTIFACT) {
        WorkspaceOperations.saveArtifact(it, id(), title, markdown, sourceId, now())
    }

    fun editDeliveryDetails(id: String, owner: String, due: String) = update(action = TeamAction.EDIT, nodeId = id) { current ->
        if (due.isNotBlank() && runCatching { java.time.LocalDate.parse(due) }.isFailure) return@update current
        val node = current.nodes.firstOrNull { it.id == id && !it.pending && it.kind in setOf(NodeKind.TASK, NodeKind.DECISION) } ?: return@update current
        val edited = node.copy(author = owner.trim().take(80), dueDate = due, createdBy = node.createdBy ?: node.author)
        if (edited == node) current else current.copy(revision = current.revision + 1,
            nodes = current.nodes.map { if (it.id == id) edited.copy(contentRevision = current.revision + 1) else it })
    }

    fun deleteIdea(id: String) = update(action = TeamAction.DELETE, nodeId = id) { current ->
        val node = current.nodes.firstOrNull { it.id == id } ?: return@update current
        if (current.nodes.size == 1 || current.artifacts.any { it.sourceNodeId == id }) return@update current
        if (teamRole != TeamRole.OWNER && (node.pending || node.kind == NodeKind.DECISION ||
            current.proposals.any { it.nodeId == id })) {
            permissionMessage = denial(TeamAction.REVIEW)
            return@update current
        }
        val nodes = current.nodes.filterNot { it.id == id }.map {
            if (it.parentId == id) it.copy(parentId = node.parentId?.takeUnless { parent -> parent == it.id }) else it
        }
        current.copy(revision = current.revision + 1, nodes = nodes,
            selectedId = if (current.selectedId == id) nodes.first().id else current.selectedId,
            pins = current.pins.filterValues { it != id },
            proposals = current.proposals.filterNot { it.nodeId == id },
            evidence = current.evidence.map { it.copy(nodeIds = it.nodeIds - id) })
    }

    fun addDraft(agent: String, text: String, source: WorkspaceNode?) = update(action = TeamAction.CREATE) { current ->
        val prompt = text.trim().take(4000)
        if (prompt.isBlank()) return@update current
        val title = prompt.lineSequence().first().take(120)
        val body = if (agent == "我") prompt else buildString {
            appendLine(prompt)
            source?.let {
                appendLine("\n画布上下文 · ${it.title} (${it.id})")
                appendLine(it.body.take(4000))
            }
            appendLine()
            append(if (agent == "海盐") "协作建议：确认参与方、分工和下一步交付物。"
                else "设计建议：列出目标用户、核心场景和可验证的原型。")
        }
        current.copy(revision = current.revision + 1,
            drafts = listOf(AgentDraft(id(), agent, title, body, source?.id)) + current.drafts)
    }

    fun askAgent(agent: String, text: String, source: WorkspaceNode?) {
        val prompt = text.trim().take(4000)
        if (prompt.isBlank() || !requirePermission(TeamAction.CREATE)) return
        val key = ecnuKey
        val appScope = scope
        if (key.isBlank() || appScope == null) {
            agentStatus = "本地规则 · ECNU 未配置"
            addDraft(agent, prompt, source)
            return
        }
        val roomGeneration = generation
        agentStatus = "ECNU 正在生成…"
        appScope.launch {
            val input = if (source == null) prompt else "$prompt\n画布参考：${source.title}\n${source.body.take(3000)}"
            val instructions = if (agent == "青柠") "你是设计助手青柠，给出可验证的设计建议。"
                else "你是协作助手海盐，给出简明的分工和交付建议。"
            val reply = EcnuClient.complete(key, "ecnu-plus", instructions, input)
            if (roomGeneration != generation) return@launch
            if (reply == null) {
                agentStatus = "ECNU 未返回结果，已使用本地规则"
                addDraft(agent, prompt, source)
            } else {
                agentStatus = "ECNU · ecnu-plus"
                update(action = TeamAction.CREATE) { current ->
                    val draft = AgentDraft(id(), agent, prompt.lineSequence().first().take(120), reply, source?.id)
                    current.copy(revision = current.revision + 1, drafts = listOf(draft) + current.drafts)
                }
            }
        }
    }

    fun adoptDraft(id: String) = update(action = TeamAction.CREATE) { current ->
        val draft = current.drafts.firstOrNull { it.id == id } ?: return@update current
        WorkspaceOperations.addIdea(current, this.id(), draft.title, draft.body, draft.sourceNodeId, draft.agent, teamSettings.actorName)
            .copy(drafts = current.drafts.filterNot { it.id == id })
    }

    fun saveEvidence(id: String?, title: String, body: String, url: String) =
        update(action = if (id == null) TeamAction.EVIDENCE else TeamAction.MANAGE_EVIDENCE) { current ->
        if (title.isBlank() || (url.isNotBlank() && !FeishuBridge.isWebLink(url))) return@update current
        val previous = current.evidence.firstOrNull { it.id == id }
        if (id != null && previous == null) return@update current
        val item = Evidence(previous?.id ?: this.id(), title.trim().take(120), body.trim().take(12000),
            url.trim().take(2048), previous?.nodeIds.orEmpty())
        if (previous == item) current else current.copy(revision = current.revision + 1,
            evidence = if (previous == null) listOf(item) + current.evidence else current.evidence.map { if (it.id == id) item else it })
    }

    fun deleteEvidence(id: String) = update(action = TeamAction.MANAGE_EVIDENCE) { current ->
        if (current.evidence.none { it.id == id }) current else current.copy(
            revision = current.revision + 1, evidence = current.evidence.filterNot { it.id == id })
    }

    fun linkEvidence(evidenceId: String, nodeId: String) = update(action = TeamAction.EVIDENCE) { current ->
        if (current.nodes.none { it.id == nodeId }) return@update current
        if (current.evidence.none { it.id == evidenceId && nodeId !in it.nodeIds }) return@update current
        current.copy(revision = current.revision + 1, evidence = current.evidence.map {
            if (it.id == evidenceId) it.copy(nodeIds = it.nodeIds + nodeId) else it
        })
    }

    fun review(id: String, accept: Boolean, rewrite: String? = null) =
        update(recordUndo = false, action = TeamAction.REVIEW) { WorkspaceReview.review(it, id, accept, rewrite) }

    fun setInterval(interval: InspectionInterval) {
        if (!requirePermission(TeamAction.INSPECT)) return
        if (state.interval == interval) return
        update(recordUndo = false) { it.copy(interval = interval) }
        schedule()
    }

    fun inspect() {
        if (!requirePermission(TeamAction.INSPECT)) return
        val changes = WorkspaceReview.diff(state)
        val key = ecnuKey
        val request = ++inspectionRequest
        val roomGeneration = generation
        inspectionSummary = ""
        update(recordUndo = false) { WorkspaceReview.inspect(it, now(), ::id) }
        if (changes.isNotEmpty() && key.isNotBlank()) {
            val input = changes.take(12).joinToString("\n") { change ->
                "${change.kind} ${change.before?.title.orEmpty()} → ${change.after?.title.orEmpty()}" +
                    "\n${change.before?.body.orEmpty().take(300)} → ${change.after?.body.orEmpty().take(300)}"
            }
            scope?.launch {
                val reply = EcnuClient.complete(key, "ecnu-max",
                    "用中文摘要变更，指出潜在冲突或漏项。仅根据给定证据，不宣布决议。", input)
                if (request == inspectionRequest && roomGeneration == generation) {
                    inspectionSummary = reply ?: "ECNU 未返回摘要，已保留本地巡检结果。"
                }
            }
        }
        schedule()
    }

    private fun schedule() {
        inspectionJob?.cancel()
        val period = if (can(TeamAction.INSPECT)) state.interval.minutes * 60_000L else 0L
        nextInspectionAt = if (period == 0L) null else now() + period
        if (period > 0) inspectionJob = scope?.launch {
            waitForInspection(period)
            inspect()
        }
    }

    fun setLayout(layout: SpaceLayout) = update(recordUndo = false) { it.copy(layout = layout) }

    fun pin(nodeId: String): Int? {
        if (!requirePermission(TeamAction.PIN)) return null
        if (state.nodes.none { it.id == nodeId }) return null
        state.pins.entries.firstOrNull { it.value == nodeId }?.let { return it.key }
        val slot = (1..3).firstOrNull { it !in state.pins } ?: return null
        update(recordUndo = false) { it.copy(pins = it.pins + (slot to nodeId)) }
        return slot
    }

    fun unpin(slot: Int) = update(recordUndo = false, action = TeamAction.PIN) { it.copy(pins = it.pins - slot) }

    fun deliver(nodeId: String, settings: FeishuSettings) {
        if (!requirePermission(TeamAction.DELIVER)) return
        if (!canDeliver) {
            permissionMessage = "🔒 请先连接云端核验管理员身份"
            return
        }
        val worker = scope ?: return
        val node = state.nodes.firstOrNull { it.id == nodeId && !it.pending && it.kind in setOf(NodeKind.TASK, NodeKind.DECISION) } ?: return
        val key = state.deliveryKey(node)
        if (state.receipts.firstOrNull { it.key == key }?.status in setOf(DeliveryStatus.SENDING, DeliveryStatus.SYNCED, DeliveryStatus.UNKNOWN)) return
        val receipt = DeliveryReceipt(key, node.title, DeliveryStatus.SENDING, now(), settings.docOrMeetingUrl)
        val previous = state
        state = state.copy(receipts = listOf(receipt) + state.receipts)
        if (!save()) {
            state = previous
            return
        }
        trackedDeliveries++
        worker.launch {
            val result = try {
                sendCard(settings, node, key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                FeishuPushResult(false, "发送响应不明确，请核实飞书群", uncertain = true)
            } finally {
                trackedDeliveries--
            }
            val outcome = when {
                result.success -> DeliveryStatus.SYNCED
                result.uncertain -> DeliveryStatus.UNKNOWN
                else -> DeliveryStatus.FAILED
            }
            update(recordUndo = false) { current ->
                current.copy(receipts = current.receipts.map {
                    if (it.key == key && it.at == receipt.at && it.status == DeliveryStatus.SENDING) {
                        it.copy(status = outcome, at = now(), message = result.message)
                    } else it
                })
            }
        }
    }

    fun resolveDelivery(key: String, delivered: Boolean) {
        if (!requirePermission(TeamAction.DELIVER)) return
        val receipt = state.receipts.firstOrNull { it.key == key && it.status == DeliveryStatus.UNKNOWN } ?: return
        update(recordUndo = false) { current ->
            current.copy(receipts = current.receipts.map {
                if (it.key == key && it.at == receipt.at && it.status == DeliveryStatus.UNKNOWN) it.copy(status = if (delivered) DeliveryStatus.SYNCED else DeliveryStatus.FAILED,
                    message = if (delivered) "已人工核实飞书群消息" else "已人工核实，允许重试") else it
            })
        }
    }

    fun undo() {
        if (!requirePermission(TeamAction.UNDO)) return
        val (before, after) = history.lastOrNull() ?: return
        history = history.dropLast(1)
        update(recordUndo = false) { current ->
            val revision = current.revision + 1
            val nodes = undoRecords(before.nodes, after.nodes, current.nodes, WorkspaceNode::id) { left, right ->
                left?.copy(contentRevision = 0) == right?.copy(contentRevision = 0)
            }
            val ids = nodes.mapTo(hashSetOf(), WorkspaceNode::id)
            current.copy(revision = revision, nodes = nodes.map { node ->
                val parent = node.parentId?.takeIf { it in ids }
                val existing = current.nodes.firstOrNull { it.id == node.id }
                val deliveryChanged = existing == null || node.title != existing.title || node.body != existing.body ||
                    node.author != existing.author || node.dueDate != existing.dueDate || node.kind != existing.kind
                val contentRevision = if (deliveryChanged) revision else existing?.contentRevision ?: revision
                node.copy(parentId = parent, contentRevision = contentRevision)
            }, selectedId = before.selectedId.takeIf { it in ids } ?: nodes.first().id,
                evidence = undoRecords(before.evidence, after.evidence, current.evidence, Evidence::id)
                    .map { it.copy(nodeIds = it.nodeIds.filter { id -> id in ids }) },
                drafts = undoRecords(before.drafts, after.drafts, current.drafts, AgentDraft::id),
                artifacts = undoRecords(before.artifacts, after.artifacts, current.artifacts, WorkspaceArtifact::id)
                    .filter { it.sourceNodeId in ids },
                pins = current.pins.filterValues { it in ids })
        }
    }

    private fun <T> undoRecords(before: List<T>, after: List<T>, current: List<T>, key: (T) -> String,
                                matches: (T?, T?) -> Boolean = { left, right -> left == right }): List<T> {
        val old = before.associateBy(key)
        val changed = after.associateBy(key)
        val active = current.associateBy(key).toMutableMap()
        (old.keys + changed.keys).forEach { id ->
            if (old[id] != changed[id] && matches(active[id], changed[id])) {
                val value = old[id]
                if (value == null) active.remove(id) else active[id] = value
            }
        }
        return active.values.toList()
    }

    companion object {
        @Volatile private var instance: WorkspaceStore? = null
        fun get(context: Context): WorkspaceStore = instance ?: synchronized(this) {
            instance ?: WorkspaceStore(LocalWorkspaceRepository(context), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                teamStorage = LocalTeamStorage(context),
                ecnuPreferences = context.getSharedPreferences("colab_ecnu", Context.MODE_PRIVATE))
                .also { instance = it }
        }
    }
}
