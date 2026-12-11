package com.colab.spatial

import com.colab.spatial.data.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WorkspaceReviewTest {
    @Test fun campusDemoLoadsOnceAndConflictBecomesDeliverableDecision() = runBlocking {
        val repo = MemoryRepository()
        val delivered = CompletableDeferred<WorkspaceNode>()
        val store = WorkspaceStore(repo, scope = this, sendCard = { _, node, _ ->
            delivered.complete(node)
            FeishuPushResult(true, "测试回执")
        })
        try {
            store.loadCampusDemo()
            val count = store.state.nodes.size
            store.loadCampusDemo()
            assertEquals(count, store.state.nodes.size)
            assertEquals(4, store.state.evidence.count { it.id.startsWith("demo-campus-") })
            store.inspect()
            val conflict = store.state.proposals.single { candidate ->
                candidate.kind == ReviewKind.CONFLICT && candidate.diffs.any { it.key == "node:demo-campus-notice" }
            }
            assertEquals(2, conflict.diffs.size)
            store.review(conflict.nodeId, accept = true, rewrite = "以本学期通知为准：体育馆报到。")
            val decision = store.state.nodes.single { it.id == conflict.nodeId }
            assertEquals(NodeKind.DECISION, decision.kind)
            assertTrue(store.state.artifacts.any { it.id == "demo-campus-outline" })
            store.deliver(decision.id, FeishuSettings())
            assertEquals(decision, withTimeout(1000) { delivered.await() })
            yield()
            assertTrue(store.state.receipts.any { it.status == DeliveryStatus.SYNCED })
        } finally {
            coroutineContext.cancelChildren()
        }
    }

    @Test fun legacySnapshotMigratesWithoutChangingExistingRecords() {
        val legacy = WorkspaceSeed.create()
        val json = JSONObject(WorkspaceCodec.encode(legacy))
        listOf("evidence", "drafts", "proposals", "inspected", "runs", "interval", "layout", "pins", "receipts")
            .forEach { json.remove(it) }
        val nodes = json.getJSONArray("nodes")
        for (i in 0 until nodes.length()) {
            nodes.getJSONObject(i).apply { remove("contentRevision"); remove("dueDate"); remove("note") }
        }
        assertEquals(legacy, WorkspaceCodec.decode(json.toString()))
    }

    @Test fun inspectionUsesLastSnapshotAndGeneratesOnlyRealChanges() {
        val store = WorkspaceStore(MemoryRepository())
        store.inspect()
        assertTrue(WorkspaceReview.diff(store.state).isEmpty())
        val firstCount = store.state.proposals.size
        assertTrue(firstCount > 0)

        store.addIdea("新想法", "")
        store.edit("idea-root", "修订根观点", "补充依据")
        store.deleteIdea("disc-needs")
        store.saveEvidence(null, "访谈", "原始记录", "https://example.com/interview")
        val diff = WorkspaceReview.diff(store.state)
        assertEquals(2, diff.count { it.kind == ChangeKind.ADDED })
        assertEquals(1, diff.count { it.kind == ChangeKind.MODIFIED })
        assertEquals(1, diff.count { it.kind == ChangeKind.DELETED })
        store.inspect()
        assertTrue(store.state.proposals.size > firstCount)
        val run = store.state.runs.first()
        assertEquals(listOf(2, 1, 1), listOf(run.added, run.modified, run.deleted))
        assertTrue(WorkspaceReview.diff(store.state).isEmpty())
        store.inspect()
        assertEquals(0, store.state.runs.first().proposals)
    }

    @Test fun humanReviewRejectsStaleSourcesAndPersistsRewrite() {
        val repo = MemoryRepository()
        val store = WorkspaceStore(repo)
        store.addIdea("与访谈相互矛盾", "同名 A")
        store.saveEvidence(null, "与访谈相互矛盾", "同名 B", "")
        val source = store.state.selectedId
        store.inspect()
        val conflict = store.state.proposals.first { it.kind == ReviewKind.CONFLICT }
        assertEquals(2, conflict.diffs.size)

        store.edit(source, "与访谈相互矛盾", "观点改写")
        val stale = store.state
        assertEquals(ReviewStatus.EXPIRED, stale.proposals.first { it.nodeId == conflict.nodeId }.status)
        store.review(conflict.nodeId, accept = true)
        assertEquals(stale, store.state)

        store.inspect()
        val fresh = store.state.proposals.last { it.kind == ReviewKind.CONFLICT }
        store.review(fresh.nodeId, accept = true, rewrite = "人工确认正文")
        val reloaded = WorkspaceStore(repo).state
        assertEquals(ReviewStatus.CONFIRMED, reloaded.proposals.first { it.nodeId == fresh.nodeId }.status)
        assertEquals("人工确认正文", reloaded.nodes.first { it.id == fresh.nodeId }.body)
        assertEquals(NodeKind.DECISION, reloaded.nodes.first { it.id == fresh.nodeId }.kind)
        assertEquals(store.state, reloaded)
    }

    @Test fun undoPreservesInspectionLedgerAndDoesNotReopenExpiredReview() {
        val store = WorkspaceStore(MemoryRepository())
        val id = store.state.selectedId
        val originalTitle = store.state.selected!!.title
        store.inspect()
        store.edit(id, "第一次编辑", "A")
        store.edit(id, "第二次编辑", "B")
        store.undo()
        assertEquals("第一次编辑", store.state.selected!!.title)
        store.undo()
        assertEquals(originalTitle, store.state.selected!!.title)
        assertEquals(1, store.state.runs.size)
        assertTrue(store.state.proposals.any { it.status == ReviewStatus.EXPIRED })
    }

    @Test fun scheduleCanPauseAndManualInspectionResetsTheSameDeadline() {
        var now = 1000L
        val repo = MemoryRepository()
        val store = WorkspaceStore(repo, now = { now })
        assertEquals(301000L, store.nextInspectionAt)
        store.setInterval(InspectionInterval.TEN)
        assertEquals(601000L, store.nextInspectionAt)
        now = 3000L
        store.inspect()
        assertEquals(603000L, store.nextInspectionAt)
        assertEquals(3000L, store.state.runs.single().at)
        store.setInterval(InspectionInterval.PAUSED)
        assertNull(store.nextInspectionAt)
        store.inspect()
        assertEquals(2, store.state.runs.size)
        assertNull(WorkspaceStore(repo).nextInspectionAt)
    }

    @Test fun timerAndManualRunUseTheSameInspectionPipeline() = runBlocking {
        val waits = Channel<Pair<Long, CompletableDeferred<Unit>>>(Channel.UNLIMITED)
        try {
            val store = WorkspaceStore(MemoryRepository(), scope = this, waitForInspection = { period ->
                val tick = CompletableDeferred<Unit>()
                waits.send(period to tick)
                tick.await()
            })
            val (fiveMinutes, tick) = withTimeout(1000) { waits.receive() }
            assertEquals(300_000L, fiveMinutes)
            store.addIdea("定时变更", "巡检内容")
            tick.complete(Unit)
            val (scheduledAgain, _) = withTimeout(1000) { waits.receive() }
            assertEquals(fiveMinutes, scheduledAgain)
            assertTrue(store.state.runs.single().proposals > 0)
            store.inspect()
            assertEquals(0, store.state.runs.first().proposals)
            assertTrue(WorkspaceReview.diff(store.state).isEmpty())
            store.setInterval(InspectionInterval.PAUSED)
            assertNull(store.nextInspectionAt)
        } finally {
            coroutineContext.cancelChildren()
        }
    }

    @Test fun canvasMovePersistsAndUndoRestoresTheOriginalPoint() {
        val repository = MemoryRepository()
        val store = WorkspaceStore(repository)
        val node = store.state.selected!!
        store.move(node.id, 690f, 360f, 900f)
        assertEquals(690f, WorkspaceStore(repository).state.selected!!.x, 0f)
        assertEquals(360f, WorkspaceStore(repository).state.selected!!.y, 0f)
        store.undo()
        assertEquals(node, WorkspaceStore(repository).state.selected)
    }

    @Test fun draftsAndPinsShareSourceAcrossSelectionAndRestart() {
        val repo = MemoryRepository()
        val store = WorkspaceStore(repo)
        val source = store.state.selected!!
        store.addDraft("海盐", "请检查协作", source)
        val draft = store.state.drafts.single()
        assertTrue(draft.body.contains(source.title))
        assertEquals(source.id, draft.sourceNodeId)
        store.select("task-prototype")
        store.adoptDraft(draft.id)
        assertEquals(source.id, store.state.selected!!.parentId)

        val task = "task-prototype"
        assertEquals(1, store.pin(task))
        assertEquals(1, store.pin(task))
        assertEquals(2, store.pin(source.id))
        assertEquals(3, store.pin("disc-needs"))
        assertNull(store.pin("disc-agent"))
        store.editPinNote(task, "桌角便笺")
        store.toggleTask(task)
        store.locate(task)
        val restored = WorkspaceStore(repo)
        assertEquals(task, restored.state.pins[1])
        assertTrue(restored.state.selected!!.completed)
        assertEquals("桌角便笺", restored.state.selected!!.note)
    }

    @Test fun deliveryPreventsDuplicateSendBeforeAndAfterAcknowledgement() = runBlocking {
        val repo = MemoryRepository()
        val accepted = CompletableDeferred<FeishuPushResult>()
        var calls = 0
        try {
            val store = WorkspaceStore(repo, scope = this, sendCard = { _, _, _ -> calls++; accepted.await() })
            val settings = FeishuSettings()
            val id = "task-prototype"
            store.deliver(id, settings)
            store.deliver(id, settings)
            yield()
            assertEquals(1, calls)
            assertEquals(DeliveryStatus.SENDING, store.state.receipts.single().status)
            val interrupted = WorkspaceStore(MemoryRepository(WorkspaceCodec.encode(store.state)))
            assertEquals(DeliveryStatus.UNKNOWN, interrupted.state.receipts.single().status)
            accepted.complete(FeishuPushResult(true, "收到"))
            yield()
            assertEquals(DeliveryStatus.SYNCED, store.state.receipts.single().status)
            val restored = WorkspaceStore(repo, scope = this, sendCard = { _, _, _ -> error("duplicate send") })
            restored.deliver(id, settings)
            assertEquals(1, restored.state.receipts.size)
        } finally {
            coroutineContext.cancelChildren()
        }
    }

    @Test fun deliveryRevisionChangesOnlyWithDeliveryContent() {
        val store = WorkspaceStore(MemoryRepository())
        val id = "task-prototype"
        fun key() = store.state.deliveryKey(store.state.nodes.first { it.id == id })
        val original = key()
        store.inspect()
        store.editPinNote(id, "内部备注")
        store.toggleTask(id)
        assertEquals(original, key())
        store.editDeliveryDetails(id, "林知夏", "2026-12-15")
        assertNotEquals(original, key())
    }

    @Test fun webhookRequiresPositiveBusinessAcknowledgement() {
        assertTrue(FeishuBridge.webhookResult(200, "{\"code\":0}").success)
        assertFalse(FeishuBridge.webhookResult(200, "{\"code\":9499,\"StatusCode\":0}").success)
        assertFalse(FeishuBridge.webhookResult(429, "{}").uncertain)
        assertTrue(FeishuBridge.webhookResult(200, "<html>").uncertain)
        assertTrue(FeishuBridge.webhookResult(503, "{}").uncertain)
    }

    private class MemoryRepository(private var raw: String? = null) : WorkspaceRepository {
        override fun load(): WorkspaceState? = raw?.let(WorkspaceCodec::decode)
        override fun save(state: WorkspaceState): Boolean {
            raw = WorkspaceCodec.encode(state)
            return true
        }
    }
}
