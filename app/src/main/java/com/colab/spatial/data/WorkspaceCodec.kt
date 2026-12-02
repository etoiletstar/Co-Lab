package com.colab.spatial.data

import org.json.JSONArray
import org.json.JSONObject

/** Optional fields extend the original schema without moving or replacing the on-device snapshot. */
object WorkspaceCodec {
    fun encode(state: WorkspaceState): String = JSONObject().apply {
        put("schema", 1)
        put("revision", state.revision)
        put("selectedId", state.selectedId)
        put("nodes", records(state.nodes) { node ->
            put("id", node.id); put("kind", node.kind.name); put("title", node.title)
            put("body", node.body); put("author", node.author); put("x", node.x); put("y", node.y)
            put("parentId", node.parentId ?: JSONObject.NULL)
            put("pending", node.pending); put("completed", node.completed)
            put("contentRevision", node.contentRevision); put("dueDate", node.dueDate); put("note", node.note)
            node.createdBy?.let { put("createdBy", it) }
            put("comments", records(node.comments) { comment ->
                put("id", comment.id); put("author", comment.author); put("text", comment.text); put("createdAt", comment.createdAt)
            })
        })
        put("artifacts", records(state.artifacts) { artifact ->
            put("id", artifact.id); put("title", artifact.title); put("markdown", artifact.markdown)
            put("sourceNodeId", artifact.sourceNodeId); put("createdAt", artifact.createdAt)
        })
        put("activity", JSONArray(state.activity))
        put("evidence", records(state.evidence) {
            put("id", it.id); put("title", it.title); put("body", it.body); put("url", it.url); put("nodes", JSONArray(it.nodeIds))
        })
        put("drafts", records(state.drafts) {
            put("id", it.id); put("agent", it.agent); put("title", it.title); put("body", it.body)
            put("source", it.sourceNodeId ?: JSONObject.NULL)
        })
        put("proposals", records(state.proposals) { proposal ->
            put("node", proposal.nodeId); put("kind", proposal.kind.name); put("status", proposal.status.name)
            put("diffs", records(proposal.diffs) {
                put("key", it.key); put("before", it.before?.json() ?: JSONObject.NULL); put("after", it.after?.json() ?: JSONObject.NULL)
            })
        })
        put("inspected", JSONObject().apply { state.inspected.forEach { (key, value) -> put(key, value.json()) } })
        put("runs", records(state.runs) {
            put("at", it.at); put("added", it.added); put("modified", it.modified); put("deleted", it.deleted); put("proposals", it.proposals)
        })
        put("interval", state.interval.name)
        put("layout", state.layout.name)
        put("pins", JSONObject().apply { state.pins.forEach { (slot, id) -> put(slot.toString(), id) } })
        put("receipts", records(state.receipts) {
            put("key", it.key); put("title", it.title); put("status", it.status.name)
            put("at", it.at); put("link", it.link); put("message", it.message)
        })
    }.toString()

    fun decode(raw: String): WorkspaceState {
        val root = JSONObject(raw)
        require(root.getInt("schema") == 1) { "不支持的本地数据版本" }
        val nodes = root.getJSONArray("nodes").mapObjects { item -> WorkspaceNode(
            id = item.getString("id"), kind = NodeKind.valueOf(item.getString("kind")),
            title = item.getString("title"), body = item.getString("body"), author = item.getString("author"),
            x = item.getDouble("x").toFloat(), y = item.getDouble("y").toFloat(),
            parentId = item.optionalString("parentId"),
            comments = item.getJSONArray("comments").mapObjects { comment -> NodeComment(
                comment.getString("id"), comment.getString("author"), comment.getString("text"), comment.getLong("createdAt")
            ) }, pending = item.optBoolean("pending"), completed = item.optBoolean("completed"),
            contentRevision = item.optInt("contentRevision"), dueDate = item.optString("dueDate"), note = item.optString("note"), createdBy = item.optionalString("createdBy")
        ) }
        val ids = nodes.map { it.id }.toSet()
        require(nodes.isNotEmpty() && ids.size == nodes.size)
        require(nodes.all { it.id.isNotBlank() && it.title.isNotBlank() && it.x.isFinite() && it.y.isFinite() })
        require(nodes.all { it.parentId == null || it.parentId in ids })
        val artifacts = root.getJSONArray("artifacts").mapObjects { WorkspaceArtifact(
            it.getString("id"), it.getString("title"), it.getString("markdown"),
            it.getString("sourceNodeId"), it.getLong("createdAt")
        ) }
        require(artifacts.all { it.sourceNodeId in ids })
        val inspected = root.optJSONObject("inspected") ?: JSONObject()
        val pins = root.optJSONObject("pins") ?: JSONObject()
        return WorkspaceState(
            revision = root.getInt("revision"),
            selectedId = root.getString("selectedId").takeIf { it in ids } ?: nodes.first().id,
            nodes = nodes, artifacts = artifacts, activity = root.getJSONArray("activity").strings(),
            evidence = root.objects("evidence") {
                Evidence(it.getString("id"), it.getString("title"), it.getString("body"),
                    it.optString("url"), it.getJSONArray("nodes").strings().filter { id -> id in ids })
            },
            drafts = root.objects("drafts") {
                AgentDraft(it.getString("id"), it.getString("agent"), it.getString("title"), it.getString("body"), it.optionalString("source"))
            },
            proposals = root.objects("proposals") {
                ReviewProposal(it.getString("node"), ReviewKind.valueOf(it.getString("kind")), it.objects("diffs") { diff ->
                    SourceDiff(diff.getString("key"), diff.optJSONObject("before")?.source(), diff.optJSONObject("after")?.source())
                }, ReviewStatus.valueOf(it.getString("status")))
            },
            inspected = inspected.keys().asSequence().associateWith { inspected.getJSONObject(it).source() },
            runs = root.objects("runs") {
                InspectionRun(it.getLong("at"), it.getInt("added"), it.getInt("modified"), it.getInt("deleted"), it.getInt("proposals"))
            },
            interval = InspectionInterval.valueOf(root.optString("interval", InspectionInterval.FIVE.name)),
            layout = SpaceLayout.valueOf(root.optString("layout", SpaceLayout.COLLABORATION.name)),
            pins = (1..3).mapNotNull { slot -> pins.optionalString(slot.toString())?.takeIf { it in ids }?.let { slot to it } }.toMap(),
            receipts = root.objects("receipts") {
                DeliveryReceipt(it.getString("key"), it.getString("title"), DeliveryStatus.valueOf(it.getString("status")),
                    it.getLong("at"), it.getString("link"), it.optString("message"))
            }
        )
    }

    private fun SourceSnapshot.json() = JSONObject().put("title", title).put("body", body).put("rev", revision)
    private fun JSONObject.source() = SourceSnapshot(getString("title"), getString("body"), optInt("rev"))
    private fun JSONObject.optionalString(key: String) = if (isNull(key)) null else getString(key)
    private fun JSONArray.strings() = List(length()) { getString(it) }
    private fun <T> JSONObject.objects(key: String, transform: (JSONObject) -> T): List<T> =
        optJSONArray(key)?.mapObjects(transform).orEmpty()
    private fun <T> JSONArray.mapObjects(transform: (JSONObject) -> T): List<T> =
        List(length()) { transform(getJSONObject(it)) }
    private fun <T> records(items: List<T>, encode: JSONObject.(T) -> Unit) =
        JSONArray().apply { items.forEach { item -> put(JSONObject().apply { encode(item) }) } }
}
