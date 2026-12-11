package com.colab.spatial.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

enum class TeamRole(val actor: String, val label: String) {
    OWNER("陈默", "👑 管理员"), EDITOR("周野", "🛠️ 协作成员"), VIEWER("林访客", "👀 访客")
}

enum class TeamAction(val denial: String) {
    CREATE("访客仅可补充讨论"),
    EDIT("协作成员仅可编辑自己创建的节点"),
    DELETE("协作成员仅可删除自己创建的节点"),
    EVIDENCE("访客仅可浏览证据和补充讨论"),
    MANAGE_EVIDENCE("仅项目管理员可编辑或删除证据"),
    ARTIFACT("仅项目管理员可保存产物"),
    PIN("访客仅可查看便笺"),
    REVIEW("仅项目管理员可确认或退回评审提案"),
    INSPECT("仅项目管理员可发起巡检或调整巡检频率"),
    DELIVER("仅项目管理员可推送飞书交付或处理回执"),
    TASK("仅项目管理员可创建或转换任务"),
    UNDO("仅项目管理员可撤销项目变更")
}

data class TeamSettings(
    val serverUrl: String = "",
    val roomId: String = "colab-demo",
    val actorName: String = TeamRole.OWNER.actor,
    val role: TeamRole = TeamRole.OWNER,
    val token: String = "",
    val accountName: String = ""
) {
    val configured: Boolean get() = serverUrl.isNotBlank()
    internal val roomKey: String get() = "$serverUrl\n$roomId"
    internal val profile: String get() = "$roomKey\n$actorName\n${role.name}"

    companion object {
        const val PUBLIC_SERVER = "https://124.71.227.168/colab"

        fun validServer(value: String): Boolean = runCatching {
            val uri = URI(value.trim())
            uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                uri.rawPath.orEmpty().trimEnd('/') in setOf("", "/colab") &&
                (uri.port == -1 || uri.port in 1..65535)
        }.getOrDefault(false)

        fun validRoom(value: String): Boolean = value.matches(Regex("[A-Za-z0-9_-]{1,64}"))

        fun validLoginServer(value: String): Boolean {
            if (!validServer(value)) return false
            val uri = URI(value.trim())
            return uri.scheme == "https" || uri.host in setOf("127.0.0.1", "localhost", "[::1]")
        }
    }
}

sealed class TeamSyncStatus(val label: String) {
    data object Local : TeamSyncStatus("本机模式")
    data object Connecting : TeamSyncStatus("正在连接云端…")
    data class Connected(val revision: Int, val updatedAt: Long, val updatedBy: String) :
        TeamSyncStatus("已连接云端 rev=$revision")
    data class Offline(val pending: Boolean) :
        TeamSyncStatus(if (pending) "本机离线 · 更改已保存在本机" else "本机离线")
    data class Rejected(val reason: String) : TeamSyncStatus("云端拒绝：$reason")
    data class Conflict(val record: String) :
        TeamSyncStatus("同步冲突：$record · 本地更改已保留")
}

data class CloudSnapshot(val revision: Int, val snapshot: WorkspaceState, val updatedAt: Long, val updatedBy: String)
data class RoomAdmission(val settings: TeamSettings, val cloud: CloudSnapshot)
data class SyncReceipt(val revision: Int, val updatedAt: Long)
class SyncRejected(message: String) : Exception(message)
class SyncConflict : Exception()

interface TeamRemote {
    suspend fun pull(settings: TeamSettings): CloudSnapshot?
    suspend fun push(settings: TeamSettings, expectedRevision: Int, snapshot: WorkspaceState): SyncReceipt
    suspend fun login(server: String, username: String, password: String): TeamSettings = error("登录服务不可用")
    suspend fun register(server: String, username: String, password: String, inviteCode: String): TeamSettings =
        error("注册服务不可用")
    suspend fun logout(settings: TeamSettings) = Unit
    suspend fun joinRoom(settings: TeamSettings, room: String): RoomAdmission {
        val target = settings.copy(roomId = room)
        return RoomAdmission(target, pull(target) ?: throw SyncRejected("房间不存在，请核对房间号"))
    }
    suspend fun createRoom(settings: TeamSettings, requestId: String): RoomAdmission = error("房间服务不可用")
}

class RemoteSyncClient : TeamRemote {
    override suspend fun login(server: String, username: String, password: String): TeamSettings =
        authenticate(server, username, password, inviteCode = null)

    override suspend fun register(server: String, username: String, password: String, inviteCode: String): TeamSettings =
        authenticate(server, username, password, inviteCode)

    private suspend fun authenticate(server: String, username: String, password: String, inviteCode: String?): TeamSettings {
        require(TeamSettings.validLoginServer(server))
        val payload = JSONObject().put("username", username).put("password", password)
        if (inviteCode != null) payload.put("inviteCode", inviteCode)
        val path = if (inviteCode == null) "/api/auth/login" else "/api/auth/register"
        val value = request(TeamSettings(server), path, payload) ?: error("账号服务不可用")
        val room = value.getString("roomId")
        val token = value.getString("token")
        require((room.isEmpty() || TeamSettings.validRoom(room)) && token.isNotBlank())
        return TeamSettings(server, room, value.getString("actor"), TeamRole.valueOf(value.getString("role")), token, username)
    }

    override suspend fun joinRoom(settings: TeamSettings, room: String): RoomAdmission =
        enterRoom(settings, "/api/rooms/$room/join", JSONObject())

    override suspend fun createRoom(settings: TeamSettings, requestId: String): RoomAdmission =
        enterRoom(settings, "/api/rooms/create", JSONObject().put("requestId", requestId))

    private suspend fun enterRoom(settings: TeamSettings, path: String, payload: JSONObject): RoomAdmission {
        val value = request(settings, path, payload) ?: error("房间服务不可用")
        val target = settings.copy(roomId = value.getString("roomId"), role = TeamRole.valueOf(value.getString("role")))
        require(TeamSettings.validRoom(target.roomId))
        return RoomAdmission(target, readSnapshot(value))
    }

    override suspend fun logout(settings: TeamSettings) {
        request(settings, "/api/auth/logout", JSONObject())
    }

    override suspend fun pull(settings: TeamSettings): CloudSnapshot? {
        val value = request(settings, "/api/rooms/${settings.roomId}") ?: return null
        return readSnapshot(value)
    }

    private fun readSnapshot(value: JSONObject): CloudSnapshot {
        val revision = value.getInt("revision")
        return CloudSnapshot(revision, WorkspaceCodec.decode(value.getString("snapshot")).copy(revision = revision),
            value.getLong("updatedAt"), value.getString("updatedBy"))
    }

    override suspend fun push(settings: TeamSettings, expectedRevision: Int, snapshot: WorkspaceState): SyncReceipt {
        val value = request(settings, "/api/rooms/${settings.roomId}/sync", JSONObject()
            .put("snapshot", WorkspaceCodec.encode(snapshot))
            .put("revision", snapshot.revision)
            .put("actor", settings.actorName)
            .put("role", settings.role.name), expectedRevision) ?: error("同步接口不存在")
        val revision = value.getInt("revision")
        require(revision > expectedRevision)
        return SyncReceipt(revision, value.optLong("updatedAt"))
    }

    private suspend fun request(settings: TeamSettings, path: String, payload: JSONObject? = null, expectedRevision: Int? = null): JSONObject? =
        withContext(Dispatchers.IO) {
            require(TeamSettings.validServer(settings.serverUrl) && (settings.roomId.isEmpty() || TeamSettings.validRoom(settings.roomId)))
            require(settings.accountName.isBlank() || TeamSettings.validLoginServer(settings.serverUrl))
            val url = settings.serverUrl + path
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 5000
                instanceFollowRedirects = false
                if (settings.token.isNotBlank()) setRequestProperty("Authorization", "Bearer ${settings.token}")
                setRequestProperty("X-Colab-Role", settings.role.name)
                setRequestProperty("X-Colab-Actor", java.net.URLEncoder.encode(settings.actorName, "UTF-8").replace("+", "%20"))
                if (payload != null) {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    if (expectedRevision != null) setRequestProperty("If-Match", expectedRevision.toString())
                }
            }
            try {
                if (payload != null) connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val response = stream?.use {
                    val bytes = it.readNBytes(8 * 1024 * 1024 + 1)
                    require(bytes.size <= 8 * 1024 * 1024) { "快照超出大小限制" }
                    String(bytes, Charsets.UTF_8)
                }.orEmpty()
                val json = runCatching { JSONObject(response) }.getOrNull()
                when {
                    status == 404 && payload == null && json?.optString("message") == "room_not_found" -> null
                    status == 404 && path.endsWith("/join") ->
                        throw SyncRejected(json?.optString("message") ?: "房间不存在，请核对房间号")
                    status == 401 && path == "/api/auth/login" ->
                        throw SyncRejected("账号或密码错误，请核对后重试。")
                    status == 401 || status == 403 -> throw SyncRejected(json?.optString("message")?.takeIf { it.isNotBlank() } ?: "权限不足")
                    status == 429 -> throw SyncRejected("操作过于频繁，请稍后重试")
                    status == 404 && path == "/api/auth/login" -> throw SyncRejected("当前服务器未启用账号登录")
                    status == 404 && path == "/api/auth/register" -> throw SyncRejected("当前服务器未启用注册")
                    path == "/api/auth/register" && status in setOf(400, 409) ->
                        throw SyncRejected(json?.optString("message") ?: "注册资料无效")
                    status == 409 -> throw SyncConflict()
                    status in 200..299 && json?.optBoolean("ok") == true -> json
                    else -> error("云端返回 HTTP $status")
                }
            } finally {
                connection.disconnect()
            }
        }
}

data class TeamCache(val working: WorkspaceState, val anchor: WorkspaceState, val acceptedRevision: Int?)

interface TeamStorage {
    fun loadSettings(): TeamSettings
    fun saveSettings(settings: TeamSettings)
    fun tokenFor(settings: TeamSettings): String = ""
    fun clearSession(settings: TeamSettings) = Unit
    fun load(settings: TeamSettings): TeamCache?
    fun save(settings: TeamSettings, cache: TeamCache): Boolean
    fun preserve(settings: TeamSettings, state: WorkspaceState): Boolean
}

class LocalTeamStorage(context: Context) : TeamStorage {
    private val prefs = context.applicationContext.getSharedPreferences("colab_team_sync", Context.MODE_PRIVATE)
    private val sessions = context.applicationContext.getSharedPreferences("colab_login_session", Context.MODE_PRIVATE)
    override fun loadSettings(): TeamSettings = runCatching {
        val json = JSONObject(prefs.getString("settings", "{}") ?: "{}")
        TeamSettings(json.optString("serverUrl"), json.optString("roomId", "colab-demo"),
            json.optString("actorName", TeamRole.OWNER.actor), TeamRole.valueOf(json.optString("role", "OWNER")),
            accountName = json.optString("accountName"))
            .let { it.copy(token = tokenFor(it)) }
            .let { if (it.accountName.isNotBlank() && it.token.isBlank()) TeamSettings(roomId = it.roomId) else it }
    }.getOrDefault(TeamSettings())

    override fun saveSettings(settings: TeamSettings) {
        val json = JSONObject().put("serverUrl", settings.serverUrl).put("roomId", settings.roomId)
            .put("actorName", settings.actorName).put("role", settings.role.name).put("accountName", settings.accountName)
        if (settings.accountName.isNotBlank()) sessions.edit().putString(settings.profile, settings.token).apply()
        val editor = prefs.edit().putString("settings", json.toString())
        if (settings.accountName.isBlank()) editor.putString("token:${settings.profile}", settings.token)
        editor.apply()
    }

    override fun tokenFor(settings: TeamSettings): String = if (settings.accountName.isNotBlank()) {
        sessions.getString(settings.profile, "").orEmpty()
    } else prefs.getString("token:${settings.profile}", "").orEmpty()

    override fun clearSession(settings: TeamSettings) {
        sessions.edit().clear().apply()
    }

    override fun load(settings: TeamSettings): TeamCache? = runCatching {
        val json = JSONObject(prefs.getString("cache:${settings.profile}", null) ?: return null)
        TeamCache(WorkspaceCodec.decode(json.getString("working")), WorkspaceCodec.decode(json.getString("anchor")),
            if (json.isNull("acceptedRevision")) null else json.getInt("acceptedRevision"))
    }.getOrNull()

    override fun save(settings: TeamSettings, cache: TeamCache): Boolean = prefs.edit()
        .putString("cache:${settings.profile}", JSONObject()
            .put("working", WorkspaceCodec.encode(cache.working))
            .put("anchor", WorkspaceCodec.encode(cache.anchor))
            .put("acceptedRevision", cache.acceptedRevision ?: JSONObject.NULL).toString()).commit()

    override fun preserve(settings: TeamSettings, state: WorkspaceState): Boolean = prefs.edit()
        .putString("backup:${settings.profile}:${java.util.UUID.randomUUID()}", WorkspaceCodec.encode(state)).commit()
}

/** Selection, layouts, spatial pin slots, activity notices and personal drafts belong to this device. */
internal fun WorkspaceState.sharedSnapshot() = copy(
    selectedId = nodes.first().id, layout = SpaceLayout.COLLABORATION,
    pins = emptyMap(), activity = emptyList(), drafts = emptyList()
)

internal fun WorkspaceState.sharedContent() = sharedSnapshot().copy(revision = 0)

internal fun WorkspaceState.withLocalView(local: WorkspaceState): WorkspaceState {
    val ids = nodes.mapTo(hashSetOf(), WorkspaceNode::id)
    return copy(selectedId = local.selectedId.takeIf { it in ids } ?: nodes.first().id,
        layout = local.layout, pins = local.pins.filterValues { it in ids }, activity = local.activity, drafts = local.drafts)
}

internal class MergeConflict(val record: String) : Exception(record)

/** Merge independent records and concurrent comment appends. Divergent edits to one record stay local until resolved. */
internal fun mergeTeamSnapshots(base: WorkspaceState, local: WorkspaceState, remote: WorkspaceState): WorkspaceState {
    fun <T> choose(before: T, ours: T, theirs: T, label: String): T = when {
        ours == before -> theirs
        theirs == before || ours == theirs -> ours
        else -> throw MergeConflict(label)
    }

    fun <T, K> merge(
        before: List<T>, ours: List<T>, theirs: List<T>, label: String, key: (T) -> K,
        combine: (T?, T?, T?, String) -> T? = { a, b, c, record -> choose(a, b, c, record) }
    ): List<T> {
        val previous = before.associateBy(key)
        val current = ours.associateBy(key)
        val incoming = theirs.associateBy(key)
        return (incoming.keys + current.keys + previous.keys).mapNotNull { id ->
            combine(previous[id], current[id], incoming[id], "$label $id")
        }
    }

    val nodes = merge(base.nodes, local.nodes, remote.nodes, "节点", WorkspaceNode::id) { before, ours, theirs, label ->
        if (before == null || ours == null || theirs == null) choose(before, ours, theirs, label)
        else {
            val text = "节点「${before.title}」"
            fun WorkspaceNode.fields() = copy(comments = emptyList(), contentRevision = 0)
            val chosen = choose(before.fields(), ours.fields(), theirs.fields(), text)
            val revision = if (chosen == theirs.fields()) theirs.contentRevision else ours.contentRevision
            chosen.copy(contentRevision = revision,
                comments = merge(before.comments, ours.comments, theirs.comments, "评论", NodeComment::id))
        }
    }
    if (nodes.isEmpty()) throw MergeConflict("项目至少需要一个节点")
    val ids = nodes.mapTo(hashSetOf(), WorkspaceNode::id)
    if (nodes.any { it.parentId != null && it.parentId !in ids }) throw MergeConflict("节点之间的来源关系")
    val artifacts = merge(base.artifacts, local.artifacts, remote.artifacts, "产物", WorkspaceArtifact::id)
    if (artifacts.any { it.sourceNodeId !in ids }) throw MergeConflict("产物来源节点")
    return remote.copy(
        revision = maxOf(local.revision, remote.revision), nodes = nodes, artifacts = artifacts,
        evidence = merge(base.evidence, local.evidence, remote.evidence, "证据", Evidence::id)
            .map { it.copy(nodeIds = it.nodeIds.filter { id -> id in ids }) },
        proposals = merge(base.proposals, local.proposals, remote.proposals, "提案", ReviewProposal::nodeId),
        inspected = choose(base.inspected, local.inspected, remote.inspected, "巡检快照"),
        runs = merge(base.runs, local.runs, remote.runs, "巡检记录", InspectionRun::at),
        interval = choose(base.interval, local.interval, remote.interval, "巡检设置"),
        receipts = merge(base.receipts, local.receipts, remote.receipts, "交付回执", { it.key to it.at })
    ).withLocalView(local)
}
