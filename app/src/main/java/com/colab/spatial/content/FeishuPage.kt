package com.colab.spatial.content

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.colab.spatial.data.*
import com.colab.spatial.ui.components.KindBadge
import com.colab.spatial.ui.theme.CoLabPalette as Brand

@Composable
fun FeishuPage() {
    val context = LocalContext.current
    val store = workspaceStore()
    val state = store.state
    val saved = remember { FeishuBridge.loadSettings(context) }
    var webhook by rememberSaveable { mutableStateOf(saved.webhookUrl) }
    var groupLink by rememberSaveable { mutableStateOf(saved.docOrMeetingUrl) }
    var configuring by rememberSaveable { mutableStateOf(saved.webhookUrl.isBlank()) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf("") }
    val settings = FeishuSettings(webhook.trim(), groupLink.trim().ifBlank { saved.docOrMeetingUrl })
    val validLink = FeishuBridge.isWebLink(settings.docOrMeetingUrl)
    val deliveryDenied = store.lock(TeamAction.DELIVER)
        ?: if (!store.canDeliver) "🔒 请先连接云端核验管理员身份" else null
    val canSend = validLink && FeishuBridge.isWebhook(webhook)
    val latestReceipts = state.receipts.distinctBy { it.key }.associateBy { it.key }

    val readyCount = state.nodes.count { !it.pending && it.kind in setOf(NodeKind.DECISION, NodeKind.TASK) }
    val syncedCount = latestReceipts.values.count { it.status == DeliveryStatus.SYNCED }

    WorkspacePage("飞书交付台", "chat.svg") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WorkspaceStatTile("$readyCount", "可交付共识", Brand.brandBlue, Modifier.weight(1f))
            WorkspaceStatTile("$syncedCount", "已同步飞书", Brand.decisionInk, Modifier.weight(1f))
            WorkspaceStatTile(if (canSend) "已连接" else "待配置", "Webhook", Brand.artifactInk, Modifier.weight(1f))
        }
        ActionRow {
            WorkspaceAction("同屏打开飞书", icon = "arrow-expand.svg") {
                notice = FeishuBridge.launchFeishuWindow(context, settings.docOrMeetingUrl)
            }
            WorkspaceAction("外部浏览器", secondary = true) {
                notice = FeishuBridge.openExternalBrowser(context, settings.docOrMeetingUrl)
            }
        }
        ActionRow {
            WorkspaceAction("☁️ 登录华为云", secondary = true) {
                notice = FeishuBridge.openExternalBrowser(context, "https://console.huaweicloud.com/")
            }
            WorkspaceAction("🌐 网页协作端", enabled = store.teamSettings.configured, secondary = true) {
                val team = store.teamSettings
                notice = FeishuBridge.openExternalBrowser(context, "${team.serverUrl}/?room=${team.roomId}")
            }
        }
        if (deliveryDenied != null) Caption(deliveryDenied)
        if (notice.isNotBlank()) Caption(notice)
        WorkspaceTabs(listOf("待发送", "回执"), tab) { tab = it }
        if (store.persistenceMessage.contains("失败")) Caption(store.persistenceMessage)
        ScrollBody(Modifier.weight(1f)) {
            if (tab == 0) {
                WorkspaceAction(if (configuring) "收起交付设置" else "交付设置", secondary = true, denied = store.lock(TeamAction.DELIVER)) {
                    configuring = !configuring
                }
                if (configuring && store.can(TeamAction.DELIVER)) {
                    WorkspaceCard {
                        EditField("群机器人 Webhook", webhook, 2048, secret = true) { webhook = it }
                        EditField("飞书群或记录链接", groupLink, 2048) { groupLink = it }
                        WorkspaceAction("保存交付设置", canSend, secondary = true) {
                            FeishuBridge.saveSettings(context, settings)
                            configuring = false
                        }
                        if (!canSend) Caption("填入有效的飞书群机器人 Webhook 和 HTTP(S) 群链接。")
                    }
                }
                WorkspaceTabs(listOf("全部", "决议", "任务"), filter) { filter = it }
                val queue = state.nodes.filter { node ->
                    !node.pending && node.kind in setOf(NodeKind.DECISION, NodeKind.TASK) &&
                        (filter == 0 || node.kind == if (filter == 1) NodeKind.DECISION else NodeKind.TASK) &&
                        latestReceipts[state.deliveryKey(node)]?.status !in
                        setOf(DeliveryStatus.SENDING, DeliveryStatus.SYNCED, DeliveryStatus.UNKNOWN)
                }
                if (queue.isEmpty()) Caption("暂无符合筛选的待发送条目")
                queue.forEach { node ->
                    WorkspaceCard {
                        KindBadge(node.kind)
                        DText(node.title, 20, bold = true)
                        FeishuBridge.deliveryFields(node).forEach { (name, value) -> Caption("$name · $value") }
                        val first = latestReceipts[state.deliveryKey(node)]
                        ActionRow {
                            WorkspaceAction(if (first?.status == DeliveryStatus.FAILED) "重试发送" else "推送到飞书群",
                                enabled = canSend, icon = "check.svg", denied = deliveryDenied) {
                                FeishuBridge.saveSettings(context, settings)
                                store.deliver(node.id, settings)
                                if (store.state.receipts.firstOrNull { it.key == state.deliveryKey(node) } != first) tab = 1
                            }
                            WorkspaceAction("回到画布", secondary = true) { store.locate(node.id) }
                        }
                    }
                }
            } else {
                ActionRow {
                    WorkspaceAction("打开飞书 App", secondary = true) { notice = FeishuBridge.launchFeishuWindow(context, settings.docOrMeetingUrl) }
                    WorkspaceAction("在外部浏览器打开", validLink, secondary = true) {
                        notice = FeishuBridge.openExternalBrowser(context, settings.docOrMeetingUrl)
                    }
                }
                if (notice.isNotBlank()) Caption(notice)
                if (state.receipts.isEmpty()) Caption("暂无交付回执")
                state.receipts.forEach { receipt ->
                    WorkspaceCard {
                        DText(receipt.title, 20, bold = true)
                        Caption("${receipt.status.label} · ${formatTime(receipt.at)}")
                        Caption("交付编号 · ${receipt.key}")
                        if (receipt.message.isNotBlank()) Caption(receipt.message)
                        val current = latestReceipts[receipt.key] === receipt
                        ActionRow {
                            if (FeishuBridge.isWebLink(receipt.link)) WorkspaceAction("打开飞书群／记录", secondary = true) {
                                notice = FeishuBridge.openExternalBrowser(context, receipt.link)
                            }
                            if (current && receipt.status == DeliveryStatus.FAILED) WorkspaceAction("查看待重试条目", secondary = true) {
                                filter = 0
                                tab = 0
                            }
                        }
                        if (current && receipt.status == DeliveryStatus.UNKNOWN) {
                            Caption("请先核对群内是否已有该交付编号。")
                            ActionRow {
                                WorkspaceAction("群内已收到", secondary = true, denied = store.lock(TeamAction.DELIVER)) { store.resolveDelivery(receipt.key, true) }
                                WorkspaceAction("核实未收到，允许重试", secondary = true, denied = store.lock(TeamAction.DELIVER)) { store.resolveDelivery(receipt.key, false) }
                            }
                        }
                    }
                }
            }
        }
    }
}
