package com.colab.spatial.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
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
    private val waitForInspection: suspend (Long) -> Unit = { delay(it) }
) {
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

    init {
        // An interrupted HTTP request can have reached Feishu before the process exited.
        update(recordUndo = false) { current ->
            current.copy(receipts = current.receipts.map {
                if (it.status == DeliveryStatus.SENDING) it.copy(status = DeliveryStatus.UNKNOWN, message = "上次发送中断，请核对飞书群。") else it
            })
        }
        schedule()
    }

    private fun id() = UUID.randomUUID().toString()

    fun update(recordUndo: Boolean = true, persist: Boolean = true, transform: (WorkspaceState) -> WorkspaceState) {
        val next = transform(state)
        if (next == state) return
        val updated = if (persist) WorkspaceReview.expire(next) else next
        if (recordUndo) history = (history + (state to updated)).takeLast(20)
        state = updated
        if (persist) save()
    }

    fun save(): Boolean {
        if (readFailed) return false
        val saved = runCatching { repository.save(state) }.getOrDefault(false)
        persistenceMessage = if (saved) "已保存在本机 · 单人模式" else "本机保存失败，请重试"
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
    fun addIdea(title: String, body: String) = update { WorkspaceOperations.addIdea(it, id(), title, body) }
    fun edit(id: String, title: String, body: String) = update { WorkspaceOperations.edit(it, id, title, body) }
    fun comment(nodeId: String, text: String) = update { WorkspaceOperations.comment(it, nodeId, id(), text, now()) }
    fun editPinNote(id: String, note: String) = update { current ->
        val node = current.nodes.firstOrNull { it.id == id } ?: return@update current
        val value = note.take(12000)
        if (node.note == value) current else current.copy(revision = current.revision + 1,
            nodes = current.nodes.map { if (it.id == id) it.copy(note = value) else it })
    }
    fun makeTask(id: String) = update { WorkspaceOperations.makeTask(it, id) }
    fun toggleTask(id: String) = update { WorkspaceOperations.toggleTask(it, id) }
    fun move(id: String, x: Float, y: Float, maxY: Float) =
        update { WorkspaceOperations.move(it, id, x, y, maxY) }

    fun addTask(decisionId: String, title: String) = update { current ->
        val decision = current.nodes.firstOrNull { it.id == decisionId && it.kind == NodeKind.DECISION && !it.pending } ?: return@update current
        val taskId = id()
        val created = WorkspaceOperations.addIdea(current, taskId, title, "", decision.id, "")
        if (created == current) return@update current
        val (x, y) = WorkspaceOperations.freePosition(current.nodes.filter { it.kind == NodeKind.DECISION || it.kind == NodeKind.TASK })
        created.copy(nodes = created.nodes.map {
            if (it.id == taskId) it.copy(kind = NodeKind.TASK, x = x, y = y) else it
        })
    }
    fun saveArtifact(title: String, markdown: String, sourceId: String) = update {
        WorkspaceOperations.saveArtifact(it, id(), title, markdown, sourceId, now())
    }

    fun editDeliveryDetails(id: String, owner: String, due: String) = update { current ->
        if (due.isNotBlank() && runCatching { java.time.LocalDate.parse(due) }.isFailure) return@update current
        val node = current.nodes.firstOrNull { it.id == id && !it.pending && it.kind in setOf(NodeKind.TASK, NodeKind.DECISION) } ?: return@update current
        val edited = node.copy(author = owner.trim().take(80), dueDate = due)
        if (edited == node) current else current.copy(revision = current.revision + 1,
            nodes = current.nodes.map { if (it.id == id) edited.copy(contentRevision = current.revision + 1) else it })
    }

    fun deleteIdea(id: String) = update { current ->
        val node = current.nodes.firstOrNull { it.id == id } ?: return@update current
        if (current.nodes.size == 1 || node.pending || node.kind !in setOf(NodeKind.IDEA, NodeKind.DISCUSSION) ||
            current.proposals.any { it.nodeId == id } || current.artifacts.any { it.sourceNodeId == id }) return@update current
        val nodes = current.nodes.filterNot { it.id == id }.map {
            if (it.parentId == id) it.copy(parentId = node.parentId?.takeUnless { parent -> parent == it.id }) else it
        }
        current.copy(revision = current.revision + 1, nodes = nodes,
            selectedId = if (current.selectedId == id) nodes.first().id else current.selectedId,
            pins = current.pins.filterValues { it != id },
            evidence = current.evidence.map { it.copy(nodeIds = it.nodeIds - id) })
    }

    fun addDraft(agent: String, text: String, source: WorkspaceNode?) = update { current ->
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

    fun adoptDraft(id: String) = update { current ->
        val draft = current.drafts.firstOrNull { it.id == id } ?: return@update current
        WorkspaceOperations.addIdea(current, this.id(), draft.title, draft.body, draft.sourceNodeId, draft.agent)
            .copy(drafts = current.drafts.filterNot { it.id == id })
    }

    fun saveEvidence(id: String?, title: String, body: String, url: String) = update { current ->
        if (title.isBlank() || (url.isNotBlank() && !FeishuBridge.isWebLink(url))) return@update current
        val previous = current.evidence.firstOrNull { it.id == id }
        if (id != null && previous == null) return@update current
        val item = Evidence(previous?.id ?: this.id(), title.trim().take(120), body.trim().take(12000),
            url.trim().take(2048), previous?.nodeIds.orEmpty())
        if (previous == item) current else current.copy(revision = current.revision + 1,
            evidence = if (previous == null) listOf(item) + current.evidence else current.evidence.map { if (it.id == id) item else it })
    }

    fun deleteEvidence(id: String) = update { current ->
        if (current.evidence.none { it.id == id }) current else current.copy(
            revision = current.revision + 1, evidence = current.evidence.filterNot { it.id == id })
    }

    fun linkEvidence(evidenceId: String, nodeId: String) = update { current ->
        if (current.nodes.none { it.id == nodeId }) return@update current
        if (current.evidence.none { it.id == evidenceId && nodeId !in it.nodeIds }) return@update current
        current.copy(revision = current.revision + 1, evidence = current.evidence.map {
            if (it.id == evidenceId) it.copy(nodeIds = it.nodeIds + nodeId) else it
        })
    }

    fun review(id: String, accept: Boolean, rewrite: String? = null) =
        update(recordUndo = false) { WorkspaceReview.review(it, id, accept, rewrite) }

    fun setInterval(interval: InspectionInterval) {
        if (state.interval == interval) return
        update(recordUndo = false) { it.copy(interval = interval) }
        schedule()
    }

    fun inspect() {
        update(recordUndo = false) { WorkspaceReview.inspect(it, now(), ::id) }
        schedule()
    }

    private fun schedule() {
        inspectionJob?.cancel()
        val period = state.interval.minutes * 60_000L
        nextInspectionAt = if (period == 0L) null else now() + period
        if (period > 0) inspectionJob = scope?.launch {
            waitForInspection(period)
            inspect()
        }
    }

    fun setLayout(layout: SpaceLayout) = update(recordUndo = false) { it.copy(layout = layout) }

    fun pin(nodeId: String): Int? {
        if (state.nodes.none { it.id == nodeId }) return null
        state.pins.entries.firstOrNull { it.value == nodeId }?.let { return it.key }
        val slot = (1..3).firstOrNull { it !in state.pins } ?: return null
        update(recordUndo = false) { it.copy(pins = it.pins + (slot to nodeId)) }
        return slot
    }

    fun unpin(slot: Int) = update(recordUndo = false) { it.copy(pins = it.pins - slot) }

    fun deliver(nodeId: String, settings: FeishuSettings) {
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
        worker.launch {
            val result = sendCard(settings, node, key)
            val outcome = when {
                result.success -> DeliveryStatus.SYNCED
                result.uncertain -> DeliveryStatus.UNKNOWN
                else -> DeliveryStatus.FAILED
            }
            update(recordUndo = false) { current ->
                current.copy(receipts = current.receipts.map {
                    if (it === receipt) it.copy(status = outcome, at = now(), message = result.message) else it
                })
            }
        }
    }

    fun resolveDelivery(key: String, delivered: Boolean) {
        val receipt = state.receipts.firstOrNull { it.key == key && it.status == DeliveryStatus.UNKNOWN } ?: return
        update(recordUndo = false) { current ->
            current.copy(receipts = current.receipts.map {
                if (it === receipt) it.copy(status = if (delivered) DeliveryStatus.SYNCED else DeliveryStatus.FAILED,
                    message = if (delivered) "已人工核实飞书群消息" else "已人工核实，允许重试") else it
            })
        }
    }

    fun undo() {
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
            instance ?: WorkspaceStore(LocalWorkspaceRepository(context), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
                .also { instance = it }
        }
    }
}
