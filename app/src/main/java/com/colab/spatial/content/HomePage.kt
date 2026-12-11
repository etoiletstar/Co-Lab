package com.colab.spatial.content

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.colab.spatial.R
import com.colab.spatial.data.TeamAction
import com.colab.spatial.data.TeamSettings
import com.colab.spatial.data.WorkspaceStore
import com.colab.spatial.ui.components.BrandIcon

private data class HomeProject(
    val status: String,
    val title: String,
    val summary: String,
    val idea: String,
    val proposal: String,
    val decision: String
)

private val homeProjects = listOf(
    HomeProject("推进中", "AI 校园导览助手", "为新生提供校园路线与办事指引。",
        "新生常找不到报到点和宿舍服务台。",
        "先做从校门到报到点的步行指引，标出补领材料的位置。",
        "首版覆盖三个报到点，由志愿者实地走查。"),
    HomeProject("待评审", "校园二手交换站", "让闲置教材和宿舍用品在校内流通。",
        "毕业季闲置物品集中出现，但约线下交接很费时间。",
        "按教材、生活用品、电子设备分类，统一使用校内交接点。",
        "首轮只开放教材交换，收集一周的成交和取消记录。"),
    HomeProject("试点中", "社区无障碍地图", "记录哪些路线适合轮椅和婴儿车通行。",
        "地图有道路信息，但缺少坡道、台阶和可用入口的细节。",
        "为入口记录坡度、门槛和现场照片，注明测量日期。",
        "先验证社区中心到地铁站的两条路线。")
)

private const val SCREEN_WELCOME = 0
private const val SCREEN_HOME = 1
private const val SCREEN_GUIDED = 2
private const val SCREEN_LOGIN = 3
private const val SCREEN_ROOM = 4

/** Root of the main window: welcome/login -> home -> My Flow guided questions. */
@Composable
fun HomePage(onEnterExample: (Int) -> Unit, onEnterProject: (String) -> Unit) {
    var screen by rememberSaveable { mutableIntStateOf(SCREEN_WELCOME) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var pendingIdea by rememberSaveable { mutableStateOf("") }
    val store = WorkspaceStore.get(LocalContext.current)
    val openProject = { onEnterProject(Windows.Workbench) }
    val signedIn = store.teamSettings.accountName.isNotBlank()
    val pendingSession = store.pendingTeamSession
    LaunchedEffect(screen, signedIn, pendingSession != null) {
        if (screen == SCREEN_LOGIN) {
            if (pendingSession != null) screen = SCREEN_ROOM
            else if (signedIn) screen = SCREEN_HOME
        }
        if (screen == SCREEN_ROOM && pendingSession == null) {
            screen = if (signedIn) SCREEN_HOME else SCREEN_LOGIN
            if (signedIn) onEnterProject(Windows.Canvas)
        }
    }
    DesignStage {
        when (screen) {
            SCREEN_WELCOME -> WelcomeScreen(
                onTeamLogin     = { screen = if (signedIn) SCREEN_HOME else SCREEN_LOGIN },
                onPersonalLogin = { screen = if (signedIn) SCREEN_HOME else SCREEN_LOGIN }
            )
            SCREEN_LOGIN -> LoginScreen(store) {
                if (store.configureTeam(TeamSettings())) screen = SCREEN_HOME
            }
            SCREEN_ROOM -> if (pendingSession != null) GlassPanel(660, 350, 600, 375, 32) {
                Column(Modifier.at(702, 388, 516, 295), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    DText("加入协作房间", 24, bold = true)
                    Caption(pendingSession.actorName)
                    TeamRoomFields(store, pendingSession.roomId)
                    WorkspaceAction("切换账号", enabled = !store.authBusy, secondary = true) { store.signOut() }
                }
            }
            SCREEN_GUIDED -> GuidedQuestionsScreen(onBack = { screen = SCREEN_HOME }, onFinish = {
                if (pendingIdea.isNotBlank()) store.addIdea(pendingIdea, "")
                pendingIdea = ""; screen = SCREEN_HOME; openProject()
            })
            else -> HomeScreen(tab, { tab = it }, openProject, onEnterExample,
                onExplore = { text -> pendingIdea = text; screen = SCREEN_GUIDED },
                onAgent = { onEnterProject(Windows.Assistant) },
                onSendIdea = { text -> store.addDraft("我", text, store.state.selected); openProject() },
                onFeishu = { onEnterProject(Windows.Feishu) },
                onCanvas = { onEnterProject(Windows.Canvas) })
        }
    }
}

@Composable
fun ProjectWorkspaceChrome(
    onReturnHome: () -> Unit,
    onSendIdea: (String) -> Unit,
    onOpenFeishu: () -> Unit,
    onOpenCanvas: () -> Unit,
    exampleIndex: Int = -1
) {
    DesignStage {
        AdminPill(Modifier.at(243, 86, 150, 62))
        HomeTabs(selected = 1, onSelect = { idx -> if (idx == 0) onReturnHome() }, modifier = Modifier.at(740, 86, 439, 62))
        TeamPill(Modifier.at(1463, 86, 214, 62), onOpenCanvas)
        ChatWorkspaceScreen(onSendIdea = onSendIdea, onOpenFeishu = onOpenFeishu, onOpenCanvas = onOpenCanvas)
        homeProjects.getOrNull(exampleIndex)?.let { project ->
            Column(Modifier.at(1200, 225, 440, 450).glass(22, CardFill).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                DText(project.title, 24, bold = true)
                DText(project.summary, 16)
                DText("原始 Idea", 16, bold = true)
                DText(project.idea, 15)
                DText("待审提案", 16, bold = true)
                DText(project.proposal, 15)
                DText("示例决议", 16, bold = true)
                DText(project.decision, 15)
                if (exampleIndex == 0) {
                    val store = workspaceStore()
                    Caption("路演顺序 · 录入路线 → 双端协作 → 巡检冲突 → 确认决议 → 飞书交付")
                    if (store.campusDemoNodeCount > 0) {
                        Caption("当前房间已载入 ${store.campusDemoNodeCount} 个校园导览节点")
                        WorkspaceAction("打开校园导览画布", onClick = onOpenCanvas)
                    } else {
                        val denied = store.lock(TeamAction.CREATE)
                        if (denied != null) Caption(denied)
                        WorkspaceAction("载入路演画布", denied = denied) {
                            store.loadCampusDemo()
                            if (store.campusDemoNodeCount > 0) onOpenCanvas()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeScreen(tab: Int, onTab: (Int) -> Unit, openProject: () -> Unit, onEnterExample: (Int) -> Unit, onExplore: (String) -> Unit, onAgent: () -> Unit,
                       onSendIdea: (String) -> Unit, onFeishu: () -> Unit, onCanvas: () -> Unit) {
    AdminPill(Modifier.at(243, 86, 150, 62))
    HomeTabs(tab, onTab, Modifier.at(740, 86, 439, 62))
    TeamPill(Modifier.at(1463, 86, 214, 62), openProject)
    if (tab == 1) {
        ChatWorkspaceScreen(onSendIdea, onFeishu, onCanvas)
        return
    }
    GlassPanel(243, 162, 1434, 757, 57) {
    Image(painterResource(R.drawable.home_create_with), "Create With 说出你的想法，让它逐渐成形",
        Modifier.at(713, 197, 494, 142), contentScale = ContentScale.Fit)
    IdeaBar(Modifier.at(328, 373, 981, 85), onExplore)
    InspiredPill(Modifier.at(1325, 373, 267, 85)) { onExplore("") }
    DText("正在跟进的项目", 24, bold = true, modifier = Modifier.offset(303.dp, 493.dp))
    DText("3 个示例项目", 16, alpha = 0.62f, modifier = Modifier.offset(303.dp, 526.dp))
    NewProjectCard(Modifier.at(302, 563, 112, 171), openProject)
    homeProjects.forEachIndexed { index, project ->
        ProjectCard(project, Modifier.at(429 + index * 403, 563, 382, 171)) { onEnterExample(index) }
    }
    }
    AgentPill(Modifier.at(243, 943, 298, 86), onAgent)
}

@Composable
fun AdminPill(modifier: Modifier) {
    val role = workspaceStore().teamRole.label.substringAfter(' ')
    Row(modifier.glass(31, material = true), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.width(12.dp))
        Box(Modifier.size(40.dp).clip(CircleShape).background(AvatarBlue), contentAlignment = Alignment.Center) {
            DText(role.take(1), 13, bold = true)
        }
        Spacer(Modifier.width(10.dp))
        DText("· $role", 18, bold = true)
    }
}

@Composable
private fun TeamPill(modifier: Modifier, onClick: () -> Unit) {
    Row(modifier.glass(31, material = true).clickable(onClick = onClick).testTag("进入团队协作空间"), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.width(21.dp))
        AvatarStack(28)
        Spacer(Modifier.width(12.dp))
        Column {
            DText("进入团队协作空间", 14, bold = true)
            DText("在线 2", 11, alpha = 0.62f)
        }
    }
}

@Composable
private fun HomeTabs(selected: Int, onSelect: (Int) -> Unit, modifier: Modifier) {
    Box(modifier.glass(31, material = true)) {
        listOf("Creative Hub", "WorkSpace").forEachIndexed { index, label ->
            val on = index == selected
            Box(Modifier.offset((6 + index * 214).dp, 5.dp).size(214.dp, 53.dp).clip(RoundedCornerShape(27.dp))
                .background(if (on) DarkButton else Color.Transparent)
                .clickable { onSelect(index) }.testTag(label), contentAlignment = Alignment.Center) {
                DText(label, 19, bold = on)
            }
        }
    }
}

@Composable
private fun IdeaBar(modifier: Modifier, onExplore: (String) -> Unit) {
    var idea by rememberSaveable { mutableStateOf("") }
    Box(modifier.glass(43)) {
        Box(Modifier.offset(49.dp, 20.dp).size(780.dp, 30.dp)) {
            if (idea.isEmpty()) DText("在此处键入你的想法，让创意发生", 20)
            BasicTextField(idea, { idea = it.take(120) }, Modifier.fillMaxSize().testTag("首页想法输入"),
                singleLine = true, cursorBrush = SolidColor(Color.White),
                textStyle = TextStyle(color = Color.White, fontSize = 20.sp))
        }
        DText("ECNU · 本地规则回退", 14, alpha = 0.5f, modifier = Modifier.offset(49.dp, 49.dp))
        Row(Modifier.offset(836.dp, 22.dp).size(123.dp, 42.dp).clip(RoundedCornerShape(21.dp)).background(DarkButton)
            .clickable { onExplore(idea); idea = "" }.testTag("开始探索"),
            verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(18.dp))
            BrandIcon("arrow-right.svg", Modifier.size(20.dp), tint = Color.White)
            Spacer(Modifier.width(8.dp))
            DText("开始探索", 14, bold = true)
        }
    }
}

/** Glass "Inspired by My Flow" pill; rebuilt natively because the supplied artwork is a flat blue pill. */
@Composable
private fun InspiredPill(modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.glass(43).clickable(onClick = onClick).testTag("My Flow")) {
        DText("Inspired by", 20, modifier = Modifier.offset(26.dp, 15.dp))
        DText("My Flow", 24, bold = true, modifier = Modifier.offset(26.dp, 40.dp))
        Image(painterResource(R.drawable.agent_duo), null, Modifier.offset(160.dp, 12.dp).size(88.dp, 62.dp),
            contentScale = ContentScale.Fit)
    }
}

@Composable
private fun NewProjectCard(modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.glass(22, CardFill).clickable(onClick = onClick).testTag("新建项目")) {
        Image(painterResource(R.drawable.agent_duo), null, Modifier.offset(16.dp, 22.dp).size(80.dp, 64.dp),
            contentScale = ContentScale.Fit)
        DText("Create", 16, bold = true, lineHeight = 1f, modifier = Modifier.offset(17.dp, 120.dp))
        DText("New Project", 16, lineHeight = 1f, modifier = Modifier.offset(17.dp, 136.dp))
    }
}

@Composable
private fun ProjectCard(project: HomeProject, modifier: Modifier, onEnter: () -> Unit) {
    Box(modifier.glass(22, CardFill)) {
        DText("· ${project.status}", 16, bold = true, modifier = Modifier.offset(25.dp, 17.dp))
        DText(project.title, 24, bold = true, modifier = Modifier.offset(25.dp, 42.dp))
        DText(project.summary, 12, alpha = 0.62f, maxLines = 2, lineHeight = 1.5f,
            modifier = Modifier.offset(25.dp, 80.dp).width(334.dp))
        Box(Modifier.offset(25.dp, 124.dp)) { AvatarStack(28) }
        DText("示例项目", 12, bold = true, modifier = Modifier.offset(97.dp, 130.dp))
        Box(Modifier.offset(276.dp, 120.dp).size(96.dp, 39.dp).clip(RoundedCornerShape(10.dp)).background(DarkButton)
            .clickable(onClick = onEnter).testTag("进入项目"), contentAlignment = Alignment.Center) {
            DText("进入项目", 14, bold = true, color = LinkBlue)
        }
    }
}

@Composable
private fun AgentPill(modifier: Modifier, onClick: () -> Unit) {
    Row(modifier.glass(43, material = true).clickable(onClick = onClick).testTag("海盐助手"), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.width(36.dp))
        Image(painterResource(R.drawable.spatial_agent), "海盐助手", Modifier.size(47.dp, 58.dp), contentScale = ContentScale.Fit)
        Spacer(Modifier.width(14.dp))
        Column {
            DText("试着问问海盐...", 20, bold = true)
            DText("YOUR AGENT", 12, alpha = 0.62f)
        }
    }
}
