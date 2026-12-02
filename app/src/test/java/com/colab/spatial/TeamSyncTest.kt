package com.colab.spatial

import com.colab.spatial.data.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TeamSyncTest {
    private val settings = TeamSettings("http://127.0.0.1:8787")
    private val seed = WorkspaceSeed.create()

    @Test fun registrationRequiresStrongPasswordAndUsesTheInvitedRoom() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val remote = FakeRemote(seed)
            val store = WorkspaceStore(MemoryWorkspace(seed), scope, teamStorage = MemoryTeam(), teamRemote = remote)
            store.registerAccount(TeamSettings.PUBLIC_SERVER, "new-user", "short", "invite")
            assertTrue(store.authMessage.contains("12"))
            assertNull(store.pendingTeamSession)
            store.registerAccount(TeamSettings.PUBLIC_SERVER, "New-User", "strong test password", " invite ")
            yield()
            assertEquals("invite", remote.usedInvite)
            assertEquals("new-user", store.pendingTeamSession?.accountName)
            assertEquals("second-room", store.pendingTeamSession?.roomId)
            assertFalse(store.teamSettings.configured)
        } finally {
            scope.cancel()
        }
    }

    @Test fun registrationWithoutInviteCanCreateAnOwnedRoom() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val store = WorkspaceStore(MemoryWorkspace(seed), scope, teamStorage = MemoryTeam(), teamRemote = FakeRemote(seed))
            store.registerAccount(TeamSettings.PUBLIC_SERVER, "new-host", "strong test password")
            yield()
            assertEquals("", store.pendingTeamSession?.roomId)
            store.createRoom()
            yield()
            assertEquals("ABCDEF123456", store.teamSettings.roomId)
            assertEquals(TeamRole.OWNER, store.teamRole)
            assertNull(store.pendingTeamSession)
        } finally {
            scope.cancel()
        }
    }

    @Test fun passwordSessionUsesServerRoleAndDetachesOnSignOut() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val storage = MemoryTeam()
            val remote = FakeRemote(seed)
            val store = WorkspaceStore(MemoryWorkspace(seed), scope, teamStorage = storage, teamRemote = remote)
            store.signIn("http://192.0.2.8:8787", "editor", "test")
            assertTrue(store.authMessage.contains("HTTPS"))
            assertTrue(TeamSettings.validLoginServer(TeamSettings.PUBLIC_SERVER))
            store.signIn(TeamSettings.PUBLIC_SERVER, "EDITOR", "test")
            yield()
            assertEquals("editor", store.pendingTeamSession?.accountName)
            assertFalse(store.teamSettings.configured)
            remote.forbiddenRoom = "wrong-room"
            store.joinRoom("wrong-room")
            yield()
            assertTrue(store.authMessage.contains("核对房间号"))
            assertFalse(store.teamSettings.configured)
            store.joinRoom("colab-demo")
            yield()
            assertEquals(TeamRole.EDITOR, store.teamRole)
            assertEquals("editor", storage.loadSettings().accountName)
            store.switchRole(TeamRole.OWNER)
            assertFalse(store.configureTeam(settings))
            assertFalse(store.can(TeamAction.REVIEW))
            assertTrue(store.signOut())
            yield()
            assertFalse(store.teamSettings.configured)
            assertEquals("session", remote.revokedToken)
        } finally {
            scope.cancel()
        }
    }

    @Test fun administratorCanReviewEditAndInspect() {
        val store = WorkspaceStore(MemoryWorkspace(seed))
        assertEquals(TeamRole.OWNER, store.teamRole)
        assertTrue(store.can(TeamAction.DELIVER))
        store.edit("disc-needs", "管理员改写", "内容")
        store.review("idea-challenge", true)
        store.setInterval(InspectionInterval.TEN)
        assertEquals("管理员改写", store.state.nodes.first { it.id == "disc-needs" }.title)
        assertEquals(NodeKind.DECISION, store.state.nodes.first { it.id == "idea-challenge" }.kind)
        assertEquals(InspectionInterval.TEN, store.state.interval)
    }

    @Test fun editorSkipsOtherPeoplesNodesAndCanDeleteTheirOwn() {
        val store = WorkspaceStore(MemoryWorkspace(seed))
        store.switchRole(TeamRole.EDITOR)
        val before = store.state
        store.edit("disc-needs", "改写他人节点", "")
        assertEquals(before, store.state)
        store.deleteIdea("disc-needs")
        assertTrue(store.permissionMessage.contains("仅可删除自己"))
        store.review("idea-challenge", false)
        assertTrue(store.permissionMessage.contains("仅项目管理员"))
        store.inspect()
        store.setInterval(InspectionInterval.TEN)
        store.deliver("task-prototype", FeishuSettings())
        assertEquals(before, store.state)

        store.addIdea("成员的观点", "第一条")
        val idea = store.state.selected!!
        assertEquals("周野", idea.createdBy)
        store.edit(idea.id, "成员改写", "第二条")
        assertEquals("成员改写", store.state.selected!!.title)
        store.saveEvidence(null, "访谈", "证据", "")
        store.linkEvidence(store.state.evidence.single().id, idea.id)
        assertEquals(listOf(idea.id), store.state.evidence.single().nodeIds)
        assertEquals(1, store.pin(idea.id))
        store.deleteIdea(idea.id)
        assertFalse(store.state.nodes.any { it.id == idea.id })
        assertTrue(store.state.evidence.single().nodeIds.isEmpty())
    }

    @Test fun viewerMayAppendCommentsButNoSharedEdits() {
        val store = WorkspaceStore(MemoryWorkspace(seed))
        store.switchRole(TeamRole.VIEWER)
        val before = store.state
        store.addIdea("访客不能创建", "")
        store.edit(before.selectedId, "访客不能编辑", "")
        store.deleteIdea(before.selectedId)
        store.saveEvidence(null, "访客不能添加证据", "", "")
        store.review("idea-challenge", true)
        store.resolveDelivery("fake", true)
        assertNull(store.pin(before.selectedId))
        assertFalse(store.canDeliver)
        assertEquals(before, store.state)
        store.comment(before.selectedId, "访客可以补充讨论")
        assertEquals("林访客", store.state.selected!!.comments.last().author)
        assertEquals(before.selected!!.title, store.state.selected!!.title)
    }

    @Test fun newerCloudSnapshotPreservesLocalSelectionLayoutAndPins() = runBlocking {
        val repo = MemoryWorkspace(seed)
        val remote = FakeRemote(seed)
        val store = WorkspaceStore(repo, teamStorage = MemoryTeam(), teamRemote = remote)
        store.select("disc-needs")
        store.setLayout(SpaceLayout.FOCUS)
        store.pin("disc-needs")
        assertTrue(store.configureTeam(settings))
        store.syncOnce()
        remote.change { WorkspaceOperations.edit(it, "idea-root", "远端标题", "远端正文") }
        store.syncOnce()
        assertEquals("disc-needs", store.state.selectedId)
        assertEquals(mapOf(1 to "disc-needs"), store.state.pins)
        assertEquals(SpaceLayout.FOCUS, store.state.layout)
        assertEquals("远端标题", store.state.nodes.first { it.id == "idea-root" }.title)
        assertEquals(2, (store.teamStatus as TeamSyncStatus.Connected).revision)
        assertEquals(0, remote.pushes)
    }

    @Test fun disconnectedChangesSurviveRestartAndMergeWithRemoteComments() = runBlocking {
        val repo = MemoryWorkspace(seed)
        val storage = MemoryTeam()
        val remote = FakeRemote(seed)
        val first = WorkspaceStore(repo, teamStorage = storage, teamRemote = remote)
        first.configureTeam(settings.copy(role = TeamRole.EDITOR, actorName = TeamRole.EDITOR.actor))
        first.syncOnce()
        remote.offline = true
        first.addIdea("离线观点", "重启后保留")
        first.comment("idea-root", "离线评论")
        first.syncOnce()
        assertEquals(TeamSyncStatus.Offline(true), first.teamStatus)
        remote.change { WorkspaceOperations.comment(it, "idea-root", "web", "网页评论", 4, "林访客") }
        remote.offline = false
        val reopened = WorkspaceStore(repo, teamStorage = storage, teamRemote = remote)
        assertTrue(reopened.state.nodes.any { it.title == "离线观点" })
        reopened.syncOnce()
        val shared = remote.value!!.snapshot
        assertTrue(shared.nodes.any { it.title == "离线观点" })
        assertEquals(setOf("离线评论", "网页评论"), shared.nodes.first { it.id == "idea-root" }.comments
            .map { it.text }.filter { it in setOf("离线评论", "网页评论") }.toSet())
        assertTrue(reopened.teamStatus is TeamSyncStatus.Connected)
        assertEquals(seed, repo.load())
    }

    @Test fun sameNodeConflictPreservesBothVersionsAndDoesNotPush() = runBlocking {
        val remote = FakeRemote(seed)
        val store = WorkspaceStore(MemoryWorkspace(seed), teamStorage = MemoryTeam(), teamRemote = remote)
        store.configureTeam(settings)
        store.syncOnce()
        store.edit("idea-root", "本机版本", "")
        remote.change { WorkspaceOperations.edit(it, "idea-root", "云端版本", "") }
        store.syncOnce()
        assertTrue(store.teamStatus is TeamSyncStatus.Conflict)
        assertEquals("本机版本", store.state.selected!!.title)
        assertEquals("云端版本", remote.value!!.snapshot.selected!!.title)
        assertEquals(0, remote.pushes)
    }

    @Test fun staleWriteRetriesAgainstTheNewSnapshot() = runBlocking {
        val remote = FakeRemote(seed)
        val store = WorkspaceStore(MemoryWorkspace(seed), teamStorage = MemoryTeam(), teamRemote = remote)
        store.configureTeam(settings)
        store.syncOnce()
        store.addIdea("PICO 节点", "")
        remote.onPush = {
            remote.change { WorkspaceOperations.addIdea(it, "web", "Web 节点", "") }
            throw SyncConflict()
        }
        store.syncOnce()
        assertTrue(store.teamStatus is TeamSyncStatus.Conflict)
        remote.onPush = null
        store.syncOnce()
        assertTrue(remote.value!!.snapshot.nodes.any { it.title == "PICO 节点" })
        assertTrue(remote.value!!.snapshot.nodes.any { it.title == "Web 节点" })
        assertTrue(store.teamStatus is TeamSyncStatus.Connected)
    }

    @Test fun forbiddenPushRollsBackAndRetainsASeparateBackup() = runBlocking {
        val remote = FakeRemote(seed)
        val storage = MemoryTeam()
        val store = WorkspaceStore(MemoryWorkspace(seed), teamStorage = storage, teamRemote = remote)
        store.configureTeam(settings)
        store.syncOnce()
        store.edit("idea-root", "云端拒绝的改动", "")
        remote.onPush = { throw SyncRejected("角色校验失败") }
        store.syncOnce()
        assertEquals("角色校验失败", (store.teamStatus as TeamSyncStatus.Rejected).reason)
        assertEquals(seed.selected!!.title, store.state.selected!!.title)
        assertEquals("云端拒绝的改动", storage.backups.single().selected!!.title)
        store.syncOnce()
        assertTrue(store.teamStatus is TeamSyncStatus.Rejected)
    }

    @Test fun oldRoomResponseCannotReplaceTheNewProfile() = runBlocking {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val remote = object : TeamRemote {
            override suspend fun pull(settings: TeamSettings): CloudSnapshot {
                reached.complete(Unit)
                release.await()
                return CloudSnapshot(5, WorkspaceOperations.edit(seed, "idea-root", "旧房间", ""), 1, "陈默")
            }
            override suspend fun push(settings: TeamSettings, expectedRevision: Int, snapshot: WorkspaceState): SyncReceipt =
                error("Unexpected push")
        }
        val store = WorkspaceStore(MemoryWorkspace(seed), teamStorage = MemoryTeam(), teamRemote = remote)
        store.configureTeam(settings)
        val pull = launch { store.syncOnce() }
        reached.await()
        store.configureTeam(settings.copy(roomId = "other"))
        release.complete(Unit)
        pull.join()
        assertEquals("other", store.teamSettings.roomId)
        assertEquals(seed, store.state)
    }

    private class MemoryWorkspace(private var state: WorkspaceState) : WorkspaceRepository {
        override fun load() = state
        override fun save(state: WorkspaceState): Boolean {
            this.state = state
            return true
        }
    }

    private class MemoryTeam : TeamStorage {
        private var selected = TeamSettings()
        private val snapshots = mutableMapOf<String, TeamCache>()
        val backups = mutableListOf<WorkspaceState>()
        override fun loadSettings() = selected
        override fun saveSettings(settings: TeamSettings) { selected = settings }
        override fun load(settings: TeamSettings) = snapshots[settings.profile]
        override fun save(settings: TeamSettings, cache: TeamCache): Boolean {
            snapshots[settings.profile] = cache
            return true
        }
        override fun preserve(settings: TeamSettings, state: WorkspaceState) = backups.add(state)
    }

    private class FakeRemote(initial: WorkspaceState) : TeamRemote {
        var value: CloudSnapshot? = CloudSnapshot(initial.revision, initial, 1, "陈默")
        var offline = false
        var pushes = 0
        var onPush: (() -> Unit)? = null
        var revokedToken = ""
        var usedInvite = ""
        var forbiddenRoom = ""
        override suspend fun login(server: String, username: String, password: String) =
            TeamSettings(server, actorName = TeamRole.EDITOR.actor, role = TeamRole.EDITOR, token = "session", accountName = username)

        override suspend fun register(server: String, username: String, password: String, inviteCode: String): TeamSettings {
            usedInvite = inviteCode
            return TeamSettings(server, if (inviteCode.isBlank()) "" else "second-room", username, TeamRole.EDITOR, "session", username)
        }

        override suspend fun createRoom(settings: TeamSettings, requestId: String): RoomAdmission =
            RoomAdmission(settings.copy(roomId = "ABCDEF123456", role = TeamRole.OWNER), checkNotNull(value))

        override suspend fun logout(settings: TeamSettings) {
            revokedToken = settings.token
        }
        fun change(transform: (WorkspaceState) -> WorkspaceState) {
            val before = value!!
            val next = transform(before.snapshot).copy(revision = before.revision + 1)
            value = CloudSnapshot(next.revision, next, before.updatedAt + 1, "网页")
        }
        override suspend fun pull(settings: TeamSettings): CloudSnapshot? {
            if (offline) throw IOException("offline")
            if (settings.roomId == forbiddenRoom) throw SyncRejected("房间权限未通过验证，请核对房间号")
            return value
        }
        override suspend fun push(settings: TeamSettings, expectedRevision: Int, snapshot: WorkspaceState): SyncReceipt {
            pushes++
            onPush?.invoke()
            if (value?.revision != expectedRevision && (value != null || expectedRevision != 0)) throw SyncConflict()
            value = CloudSnapshot(snapshot.revision, snapshot, 5, settings.actorName)
            return SyncReceipt(snapshot.revision, 5)
        }
    }
}
