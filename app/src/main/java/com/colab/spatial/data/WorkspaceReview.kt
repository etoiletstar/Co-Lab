package com.colab.spatial.data

enum class ChangeKind(val label: String) { ADDED("新增"), MODIFIED("修改"), DELETED("删除") }
enum class ReviewKind(val label: String) { SUMMARY("摘要"), CONFLICT("疑似冲突"), OMISSION("遗漏检查") }
enum class ReviewStatus(val label: String) { PENDING("待审"), CONFIRMED("已确认"), RETURNED("已退回"), EXPIRED("已过期") }
enum class InspectionInterval(val minutes: Int, val label: String) {
    FIVE(5, "5 分钟"), TEN(10, "10 分钟"), PAUSED(0, "暂停")
}
enum class SpaceLayout(val label: String) {
    FOCUS("专注"), COLLABORATION("协作"), DELIVERY("交付")
}

data class Evidence(
    val id: String, val title: String, val body: String, val url: String = "",
    val nodeIds: List<String> = emptyList()
)

data class AgentDraft(
    val id: String, val agent: String, val title: String, val body: String, val sourceNodeId: String?
)

data class SourceSnapshot(val title: String, val body: String, val revision: Int = 0)
data class SourceDiff(val key: String, val before: SourceSnapshot?, val after: SourceSnapshot?) {
    val kind: ChangeKind get() = when {
        before == null -> ChangeKind.ADDED
        after == null -> ChangeKind.DELETED
        else -> ChangeKind.MODIFIED
    }
}
data class ReviewProposal(
    val nodeId: String, val kind: ReviewKind, val diffs: List<SourceDiff>,
    val status: ReviewStatus = ReviewStatus.PENDING
)
data class InspectionRun(val at: Long, val added: Int, val modified: Int, val deleted: Int, val proposals: Int)

enum class DeliveryStatus(val label: String) {
    SENDING("发送中"), SYNCED("已同步"), FAILED("失败可重试"), UNKNOWN("结果待核对")
}
data class DeliveryReceipt(
    val key: String, val title: String, val status: DeliveryStatus, val at: Long,
    val link: String, val message: String = ""
)

fun WorkspaceState.deliveryKey(node: WorkspaceNode): String {
    val ancestors = mutableSetOf<String>()
    val decision = generateSequence(node) { item -> nodes.firstOrNull { it.id == item.parentId } }
        .takeWhile { ancestors.add(it.id) }
        .firstOrNull { it.kind == NodeKind.DECISION && !it.pending }
    val revision = maxOf(decision?.contentRevision ?: 0, node.contentRevision)
    val decisionRevision = "${decision?.id ?: "standalone"}:$revision"
    return "$decisionRevision+${node.id}"
}

object WorkspaceReview {
    fun snapshot(state: WorkspaceState): Map<String, SourceSnapshot> = buildMap {
        val reviewNodes = state.proposals.mapTo(hashSetOf()) { it.nodeId }
        state.nodes.filter { it.id !in reviewNodes && it.kind in setOf(NodeKind.IDEA, NodeKind.DISCUSSION) }.forEach { node ->
            val content = listOf(node.body, node.note) + node.comments.map { "${it.author}：${it.text}" }
            put("node:${node.id}", SourceSnapshot(node.title, content.filter { it.isNotBlank() }.joinToString("\n"), node.contentRevision))
        }
        state.evidence.forEach { entry ->
            put("evidence:${entry.id}", SourceSnapshot(entry.title,
                listOf(entry.body, entry.url, entry.nodeIds.joinToString("、")).filter { it.isNotBlank() }.joinToString("\n")))
        }
    }

    fun diff(state: WorkspaceState): List<SourceDiff> {
        val current = snapshot(state)
        return (state.inspected.keys + current.keys).mapNotNull { key ->
            val before = state.inspected[key]
            val after = current[key]
            if (before == after) null else SourceDiff(key, before, after)
        }
    }

    fun proposalStatus(proposal: ReviewProposal, sources: Map<String, SourceSnapshot>): ReviewStatus =
        if (proposal.status == ReviewStatus.PENDING && proposal.diffs.any { sources[it.key] != it.after })
            ReviewStatus.EXPIRED else proposal.status

    fun expire(state: WorkspaceState): WorkspaceState {
        if (state.proposals.none { it.status == ReviewStatus.PENDING }) return state
        val sources = snapshot(state)
        return state.copy(proposals = state.proposals.map { it.copy(status = proposalStatus(it, sources)) })
    }

    fun inspect(state: WorkspaceState, now: Long, newId: () -> String): WorkspaceState {
        val changes = diff(state)
        val sources = snapshot(state)
        val nodes = mutableListOf<WorkspaceNode>()
        val sourceNodeIds = state.nodes.mapTo(hashSetOf(), WorkspaceNode::id)
        val proposals = mutableListOf<ReviewProposal>()

        fun propose(kind: ReviewKind, title: String, body: String, diffs: List<SourceDiff>) {
            val id = newId()
            val sourceId = diffs.firstNotNullOfOrNull { change ->
                change.key.removePrefix("node:").takeIf { change.key.startsWith("node:") && it in sourceNodeIds }
            }
            val (x, y) = WorkspaceOperations.freePosition(state.nodes.filter { it.pending } + nodes)
            nodes += WorkspaceNode(id, NodeKind.DISCUSSION, title.take(120), body.take(12000), "巡检 Agent",
                x, y, sourceId, pending = true)
            proposals += ReviewProposal(id, kind, diffs)
        }

        val added = changes.count { it.kind == ChangeKind.ADDED }
        val modified = changes.count { it.kind == ChangeKind.MODIFIED }
        val deleted = changes.count { it.kind == ChangeKind.DELETED }
        if (changes.isNotEmpty()) {
            propose(ReviewKind.SUMMARY, "项目变更摘要",
                "新增 $added 项、修改 $modified 项、删除 $deleted 项。\n" + changes.joinToString("\n") {
                    "- ${it.kind.label} · ${(it.after ?: it.before)?.title}"
                }, changes)
        }
        // ponytail: flag divergent content under one title. Semantic contradictions need a configured model.
        val changedKeys = changes.mapTo(hashSetOf()) { it.key }
        sources.entries.groupBy { it.value.title.trim().lowercase() }.values.forEach { group ->
            if (group.any { it.key in changedKeys } && group.map { it.value.body.trim() }.distinct().size > 1) {
                propose(ReviewKind.CONFLICT, "核对同名内容 · ${group.first().value.title}",
                    "同名记录的内容不同。请核对来源后确认适用版本。",
                    group.map { SourceDiff(it.key, state.inspected[it.key], it.value) })
            }
        }
        changes.filter { change ->
            change.key.startsWith("node:") && change.after != null &&
                (change.after.body.isBlank() || state.evidence.none { change.key.removePrefix("node:") in it.nodeIds })
        }.forEach { change ->
            val missingBody = change.after?.body.isNullOrBlank()
            propose(ReviewKind.OMISSION, "补全依据 · ${change.after?.title}",
                if (missingBody) "该观点缺少正文，请补充问题、目标和证据。" else "该观点缺少关联证据，请检查访谈或调研材料。",
                listOf(change))
        }
        val run = InspectionRun(now, added, modified, deleted, proposals.size)
        return expire(state.copy(
            revision = state.revision + 1, inspected = sources, runs = listOf(run) + state.runs,
            nodes = state.nodes + nodes, proposals = state.proposals + proposals
        ))
    }

    fun review(state: WorkspaceState, id: String, accept: Boolean, rewrite: String? = null): WorkspaceState {
        val node = state.nodes.firstOrNull { it.id == id && it.pending } ?: return state
        val proposal = state.proposals.firstOrNull { it.nodeId == id }
        if (proposal != null && proposalStatus(proposal, snapshot(state)) != ReviewStatus.PENDING) return state
        if (rewrite != null && rewrite.isBlank()) return state
        val edited = if (rewrite == null) state else WorkspaceOperations.edit(state, id, node.title, rewrite)
        val next = if (accept) WorkspaceOperations.confirmDecision(edited, id) else edited.copy(
            revision = edited.revision + 1,
            nodes = edited.nodes.map { if (it.id == id) it.copy(pending = false) else it }
        )
        val status = if (accept) ReviewStatus.CONFIRMED else ReviewStatus.RETURNED
        val record = proposal ?: ReviewProposal(id, ReviewKind.SUMMARY, emptyList())
        val reviewedNodes = if (accept) {
            val (x, y) = WorkspaceOperations.freePosition(state.nodes.filter { it.kind == NodeKind.DECISION || it.kind == NodeKind.TASK })
            next.nodes.map { if (it.id == id) it.copy(x = x, y = y) else it }
        } else next.nodes
        return next.copy(nodes = reviewedNodes,
            proposals = next.proposals.filterNot { it.nodeId == id } + record.copy(status = status))
    }
}
