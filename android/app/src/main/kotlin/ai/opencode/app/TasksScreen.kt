package ai.opencode.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ByteWorld 手机端「任务」页：复用桌面统一任务网关（[TasksGatewayClient]）。
 * - 列表：手机端统一任务线程（标题、最新状态、执行 Agent · 模型）
 * - 新建：执行 Agent 下拉（桌面 catalog）+ 该 Agent 模型清单（显示 cost；opencode 类走手填模型）
 * - 详情：顶部 执行 Agent · 模型 · 状态；时间线按 events.kind 渲染（status/thinking/text/tool/error…）+ 结果/错误；追问（可切 Agent/模型）+ 取消
 *
 * 交互约定（2027-01-01 UI 走查后定稿）：
 * - 根容器统一吃 statusBar / navigationBar / IME insets（App 是 edge-to-edge，不处理会压在系统状态栏下、被键盘挡住输入区）；
 * - 所有网关网络调用都放 `Dispatchers.IO`（客户端内部阻塞等待，放主线程会卡死 Compose 并吞掉触摸）；
 * - 系统返回键：详情 → 回列表；列表/配对表单 → 关闭任务页（不退出 App）。
 */
private fun TaskThread.displayTitle(): String =
    title.ifBlank { turns.firstOrNull()?.prompt?.take(30) ?: "" }.ifBlank { id }

/** 模型展示名：defaultOnly 执行器（豆包工作 / dsh）桌面回传空模型，统一显示「默认模型」而不是留空。 */
private fun TaskTurn.modelText(): String = modelLabel.ifBlank { "默认模型" }

@Composable
fun ByteWorldTasksScreen(onClose: () -> Unit, startWithCodeForm: Boolean = false) {
    val scope = rememberCoroutineScope()
    var catalog by remember { mutableStateOf<List<GatewayExecutor>>(emptyList()) }
    var threads by remember { mutableStateOf<List<TaskThread>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var openThreadId by remember { mutableStateOf<String?>(null) }
    // 从配对页「输入 6 位配对码」进入时强制先显示配对表单（即使本地已保存过网关信息）。
    var forceCodeForm by remember { mutableStateOf(startWithCodeForm) }

    // 系统返回键：详情 → 回列表；列表 / 配对表单 → 关闭任务页回到原页面（而不是把 App 退到桌面）。
    BackHandler { if (openThreadId != null) openThreadId = null else if (forceCodeForm && ByteWorldGateway.isReady) forceCodeForm = false else onClose() }

    val gatewayReady = ByteWorldGateway.isReady
    LaunchedEffect(Unit) {
        var failCount = 0
        while (true) {
            val list = withContext(Dispatchers.IO) { TasksGatewayClient.threads() }
            if (list != null) {
                failCount = 0
                threads = list.sortedByDescending { it.updatedAt }
                error = null
            } else if (ByteWorldGateway.isReady) {
                // 公共隧道偶发抖动（单次失败很常见）：连续失败 3 次（约 6s）才提示，避免错误横幅一闪一闪。
                failCount += 1
                if (failCount >= 3) error = "暂时连不上电脑端（正在自动重试）：" + (TasksGatewayClient.lastError ?: "网络异常")
            }
            if (catalog.isEmpty()) withContext(Dispatchers.IO) { TasksGatewayClient.catalog() }?.let { catalog = it }
            loading = false
            delay(2000)
        }
    }
    // 刚配对成功（6 位码 / 配对链接）：立刻清掉旧提示并拉一次列表+目录，不等下一轮 2s 轮询，避免闪现空态。
    LaunchedEffect(gatewayReady) {
        if (!gatewayReady) return@LaunchedEffect
        loading = true
        error = null
        val list = withContext(Dispatchers.IO) { TasksGatewayClient.threads() }
        if (list != null) threads = list.sortedByDescending { it.updatedAt }
        if (catalog.isEmpty()) withContext(Dispatchers.IO) { TasksGatewayClient.catalog() }?.let { catalog = it }
        loading = false
    }

    val bg = Color(0xFFF7F7F8)
    val card = Color.White
    val fg = Color(0xFF1A1A1A)
    val muted = Color(0xFF6B6B6B)
    val accent = Color(0xFF111111)
    val openThread = openThreadId?.let { id -> threads.firstOrNull { it.remoteId == id || it.id == id } }

    // 吸收空白区域点击：任务页是叠加在原会话页上方的全屏层，若不拦截，点空白处会穿透触发下层聊天页的按钮（附件/发送）。
    Column(
        Modifier.fillMaxSize().background(bg)
            .statusBarsPadding().navigationBarsPadding().imePadding()
            .clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) { },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (openThreadId != null) {
                Text("‹ 返回", fontSize = 15.sp, color = muted, modifier = Modifier.clickable { openThreadId = null }.padding(end = 10.dp))
            }
            Text(
                openThread?.displayTitle() ?: "任务",
                fontSize = if (openThreadId != null) 17.sp else 20.sp, fontWeight = FontWeight.Bold, color = fg,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            Text("关闭", fontSize = 14.sp, color = muted, modifier = Modifier.clickable { onClose() }.padding(start = 10.dp))
        }
        if (!ByteWorldGateway.isReady || forceCodeForm) {
            GatewayManualForm(
                canSkip = ByteWorldGateway.isReady,
                onSkip = { forceCodeForm = false },
                onPaired = { forceCodeForm = false },
            )
        } else when {
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp)) }
            else -> {
                if (openThread != null) {
                    TaskDetail(openThread, catalog, scope) { id, title, exec, model, prompt, done ->
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { TasksGatewayClient.dispatch(threadId = id, title = title, executor = exec, model = model, prompt = prompt) } != null
                            done(ok)
                        }
                    }
                } else if (openThreadId != null) {
                    // 刚派发：线程远程 id 已知、快照还没回来（≤2s 轮询）——显示加载占位，不闪一下列表。
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp)) }
                } else {
                    TaskList(threads, error, catalog, scope, onOpen = { openThreadId = it.remoteId.ifBlank { it.id } }, dispatchDone = { openThreadId = it })
                }
            }
        }
    }
}

@Composable
private fun TaskList(
    threads: List<TaskThread>, error: String?, catalog: List<GatewayExecutor>,
    scope: kotlinx.coroutines.CoroutineScope,
    onOpen: (TaskThread) -> Unit, dispatchDone: (String) -> Unit,
) {
    var creating by remember { mutableStateOf(false) }
    val fg = Color(0xFF1A1A1A)
    val muted = Color(0xFF6B6B6B)

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (error != null) item {
            Text(
                error, color = Color(0xFFB3261E), fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp).background(Color(0x14B3261E), RoundedCornerShape(8.dp)).padding(10.dp),
            )
        }
        item {
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.End) {
                Text(
                    if (creating) "收起" else "＋ 新建任务",
                    color = Color.White, fontSize = 14.sp,
                    modifier = Modifier.background(Color(0xFF111111), RoundedCornerShape(16.dp))
                        .clickable { creating = !creating }.padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
        if (creating) item {
            // 白色卡片容器，与详情页底部追问 composer 视觉一致。
            Column(Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(12.dp)).padding(10.dp)) {
                DispatchComposer(
                    catalog = catalog, initialExec = "opencode", initialModel = "magpie/auto/auto",
                    submitLabel = "派发", onCancel = { creating = false },
                    onSubmit = { exec, model, prompt, done ->
                        scope.launch {
                            val tid = withContext(Dispatchers.IO) { TasksGatewayClient.dispatch(null, prompt.take(30), exec, model, prompt) }
                            done(tid != null)
                            if (tid != null) {
                                creating = false
                                // 派发成功自动进入新线程详情，立刻能看到运行过程（而不是停在列表等下一次 2s 轮询）。
                                if (tid.isNotBlank()) dispatchDone(tid)
                            }
                        }
                    },
                )
            }
        }
        if (threads.isEmpty() && !creating && error == null) item {
            Text("还没有任务。点「＋ 新建任务」选择执行 Agent 和模型派发第一条任务。", color = muted, fontSize = 14.sp, modifier = Modifier.padding(16.dp))
        }
        items(threads, key = { it.id }) { th ->
            val last = th.turns.lastOrNull()
            Column(
                Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(12.dp))
                    .clickable { onOpen(th) }.padding(14.dp),
            ) {
                Text(th.displayTitle(), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(statusBadge(last?.status), fontSize = 12.sp, color = statusColor(last?.status))
                    Spacer(Modifier.size(8.dp))
                    Text(if (last == null) "" else "${last.executorLabel} · ${last.modelText()}", fontSize = 12.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (last != null && last.turnsLine().isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(last.turnsLine(), fontSize = 12.sp, color = muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

private fun TaskTurn.turnsLine(): String = when {
    !error.isNullOrBlank() -> error
    !resultText.isNullOrBlank() -> resultText
    events.isNotEmpty() -> events.last().text
    else -> prompt
}

private fun statusBadge(status: String?): String = when (status) {
    "running" -> "运行中"
    "queued" -> "排队中"
    "succeeded" -> "成功"
    "failed" -> "失败"
    "cancelled" -> "已取消"
    "timeout" -> "超时"
    null, "" -> "—"
    else -> status!!
}

private fun statusColor(status: String?): Color = when (status) {
    "succeeded" -> Color(0xFF1B7F3B)
    "failed", "timeout" -> Color(0xFFB3261E)
    "running", "queued" -> Color(0xFF1F5FBF)
    else -> Color(0xFF6B6B6B)
}

@Composable
private fun TaskDetail(
    thread: TaskThread, catalog: List<GatewayExecutor>,
    scope: kotlinx.coroutines.CoroutineScope,
    dispatch: (String?, String, String, String, String, (Boolean) -> Unit) -> Unit,
) {
    val fg = Color(0xFF1A1A1A)
    val muted = Color(0xFF6B6B6B)
    var input by remember(thread.id) { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val last = thread.turns.lastOrNull()
    // 追问 composer 的初值取自本线程最后一轮（切线程时重置，避免带上一个线程的 Agent/模型）。
    var exec by remember(thread.id) { mutableStateOf(last?.executor ?: "opencode") }
    var model by remember(thread.id) { mutableStateOf(last?.modelLabel ?: "magpie/auto/auto") }

    val scrollState = rememberScrollState()
    // 内容签名：新 turn / 新事件 / 流式文本变长（同一事件 text 增长）/ 结果或错误到达都会变化。
    val lastTurn = thread.turns.lastOrNull()
    val contentSig = lastTurn?.let { t ->
        listOf(
            t.id, t.status, t.progress, t.events.size.toString(),
            (t.events.lastOrNull()?.text?.length ?: 0).toString(), t.resultText.length.toString(), t.error.length.toString(),
        ).joinToString("|")
    } ?: ""
    // 自动跟随最新进展：仅当用户本来贴在底部时才滚动（向上翻历史时不会被新事件拽回底部）；打开线程时总是先滚到底。
    // 滚动协程挂在页面 scope 上：流式文本连续增长会让 LaunchedEffect 重启，若动画在 effect 里会被取消在中间位置，
    // 下一次判断就会把它误当成「用户离开了底部」而停止跟随（曾导致新追问的 running 卡片不进入视口）。
    var prevMax by remember(thread.id) { mutableStateOf(0) }
    LaunchedEffect(thread.id, thread.turns.size, contentSig) {
        kotlinx.coroutines.delay(120)
        val follow = prevMax == 0 || scrollState.value >= prevMax - 240
        prevMax = scrollState.maxValue
        if (follow) scope.launch { scrollState.animateScrollTo(scrollState.maxValue) }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scrollState).padding(vertical = 4.dp)) {
            for (turn in thread.turns) {
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).background(Color.White, RoundedCornerShape(12.dp)).padding(14.dp)) {
                    // 顶部：执行的 Agent · 模型 · 状态
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "执行：${turn.executorLabel} · ${turn.modelText()}",
                            fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = fg,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(statusBadge(turn.status), fontSize = 12.sp, color = statusColor(turn.status))
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("我：${turn.prompt}", fontSize = 13.sp, color = muted)
                    Spacer(Modifier.height(8.dp))
                    // 过程时间线：按 events.kind 渲染（与电脑端同粒度）
                    for (ev in visibleEvents(turn)) {
                        EventRow(ev)
                    }
                    if (!turn.error.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Column(Modifier.fillMaxWidth().background(Color(0x14B3261E), RoundedCornerShape(8.dp)).padding(10.dp)) {
                            Text("错误", fontSize = 11.sp, color = Color(0xFFB3261E), fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(2.dp))
                            Text(turn.error, fontSize = 13.sp, color = Color(0xFFB3261E))
                        }
                    } else if (!turn.resultText.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Column(Modifier.fillMaxWidth().background(Color(0xFFF3F7F1), RoundedCornerShape(8.dp)).padding(10.dp)) {
                            Text("结果", fontSize = 11.sp, color = Color(0xFF1B7F3B), fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(2.dp))
                            Text(turn.resultText, fontSize = 14.sp, color = fg)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "执行 Agent：${turn.executorLabel} · 模型：${turn.modelText()}",
                            fontSize = 11.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (turn.busy) {
                            Spacer(Modifier.size(8.dp))
                            Text("取消任务", fontSize = 12.sp, color = Color(0xFFB3261E),
                                modifier = Modifier.background(Color(0x14B3261E), RoundedCornerShape(14.dp))
                                    .clickable { scope.launch { withContext(Dispatchers.IO) { TasksGatewayClient.cancel(turn.id) } } }
                                    .padding(horizontal = 12.dp, vertical = 6.dp))
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        // 追问：同一线程继续派发，可切 Agent / 模型
        Column(Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(12.dp)).padding(10.dp)) {
            DispatchComposer(
                catalog = catalog, initialExec = exec, initialModel = model, compact = true,
                submitLabel = if (sending) "发送中…" else "追问", onCancel = null,
                onExecModelChanged = { exec = it.first; model = it.second },
                onSubmit = { e, m, prompt, done ->
                    if (sending) return@DispatchComposer
                    sending = true
                    dispatch(thread.remoteId.ifBlank { thread.id }, "", e, m, prompt) { ok ->
                        sending = false
                        done(ok)
                        if (ok) input = ""
                    }
                },
                promptValue = input, onPromptChange = { input = it },
            )
        }
        Spacer(Modifier.height(10.dp))
    }
}

/**
 * 时间线里实际展示的事件。桌面快照除了逐条 `text` 事件，还会带一条 `result` 事件 + `result_text`；
 * 部分执行器（WorkBuddy/豆包）同一条回复会以相同文本出现 2~3 次。这里过滤：
 * ① `result` 事件交给「结果」块展示（仅当 result_text 非空时跳过）；
 * ② 与 result_text 完全相同的 `text` 事件（否则同一段回复会出现 3 次）；
 * ③ 连续重复的 `text` 事件。
 */
private fun visibleEvents(turn: TaskTurn): List<TaskEvent> {
    val result = turn.resultText.trim()
    val out = ArrayList<TaskEvent>(turn.events.size)
    for (ev in turn.events) {
        if (ev.kind == "result" && turn.resultText.isNotBlank()) continue
        val text = ev.text.trim()
        if (ev.kind == "text" || ev.kind == "result") {
            if (result.isNotEmpty() && text == result) continue
            if (out.isNotEmpty() && (out.last().kind == "text" || out.last().kind == "result") && out.last().text.trim() == text) continue
        }
        out.add(ev)
    }
    return out
}

@Composable
private fun EventRow(ev: TaskEvent) {
    val fg = Color(0xFF1A1A1A)
    val muted = Color(0xFF6B6B6B)
    when (ev.kind) {
        "thinking", "reasoning" -> Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Text("思考", fontSize = 11.sp, color = muted)
            Text(ev.text, fontSize = 12.sp, color = muted, maxLines = 8, overflow = TextOverflow.Ellipsis)
        }
        "text", "result" -> Text(ev.text, fontSize = 14.sp, color = fg, modifier = Modifier.padding(vertical = 2.dp))
        "tool" -> Column(
            Modifier.fillMaxWidth().padding(vertical = 3.dp).background(Color(0xFFF1F3F6), RoundedCornerShape(8.dp)).padding(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("工具 ${ev.name.ifBlank { "tool" }}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = fg)
                if (ev.title.isNotBlank()) {
                    Spacer(Modifier.size(6.dp))
                    Text(ev.title, fontSize = 12.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (ev.text.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(ev.text, fontSize = 12.sp, color = fg, maxLines = 10, overflow = TextOverflow.Ellipsis)
            }
        }
        "tool_result" -> Text("工具结果：${ev.text}", fontSize = 12.sp, color = muted, modifier = Modifier.padding(vertical = 2.dp))
        "tool_error", "error" -> Text(ev.text, fontSize = 13.sp, color = Color(0xFFB3261E), modifier = Modifier.padding(vertical = 2.dp))
        "info", "system" -> Text(ev.text, fontSize = 12.sp, color = Color(0xFF8A8A8A), modifier = Modifier.padding(vertical = 1.dp))
        "status" -> Text(ev.text, fontSize = 12.sp, color = Color(0xFF8A8A8A), modifier = Modifier.padding(vertical = 1.dp))
        else -> Text(ev.text, fontSize = 12.sp, color = muted, modifier = Modifier.padding(vertical = 2.dp))
    }
}

/** 模型全名：provider/id（id 已带 provider 前缀时不再重复拼）。 */
private fun GatewayModel.fullId(): String = if (provider.isBlank() || id.startsWith("$provider/")) id else "$provider/$id"

/**
 * 切到某个 Agent 时的默认模型：
 * - 优先 0.00x 免费模型，其次带订阅倍率（`0.22x` 这类 `…x`）的模型里的第一个
 *   （桌面已把豆包工作账号默认模型排在最前；TRAE CN 账号内置模型也带倍率）；
 * - 只有按量计费模型（如 dsh 的 `$0.15/$0.60`）时不替用户自动选，回空串=「默认模型」；
 * - defaultOnly 执行器传空串走桌面默认模型；opencode 走手填默认 magpie/auto/auto。
 */
private fun GatewayExecutor.defaultModelId(): String {
    if (defaultOnly) return ""
    val free = models.firstOrNull { it.cost.isNotBlank() && it.cost.trim().startsWith("0.00") }
    val rated = models.firstOrNull { it.cost.trim().endsWith("x") }
    (free ?: rated)?.let { return it.fullId() }
    if (models.isNotEmpty()) return ""
    return "magpie/auto/auto"
}

@Composable
private fun DispatchComposer(
    catalog: List<GatewayExecutor>,
    initialExec: String,
    initialModel: String,
    submitLabel: String,
    onCancel: (() -> Unit)?,
    onSubmit: (String, String, String, (Boolean) -> Unit) -> Unit,
    compact: Boolean = false,
    onExecModelChanged: ((Pair<String, String>) -> Unit)? = null,
    promptValue: String? = null,
    onPromptChange: ((String) -> Unit)? = null,
) {
    val fg = Color(0xFF1A1A1A)
    val muted = Color(0xFF6B6B6B)
    var exec by remember { mutableStateOf(initialExec) }
    var model by remember { mutableStateOf(initialModel) }
    var localPrompt by remember { mutableStateOf("") }
    val prompt = promptValue ?: localPrompt
    val setPrompt: (String) -> Unit = { if (promptValue == null) localPrompt = it else onPromptChange?.invoke(it) }
    var execMenu by remember { mutableStateOf(false) }
    var modelMenu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val executors = catalog.ifEmpty { listOf(GatewayExecutor("opencode", "OpenCode", "opencode-catalog", false, emptyList())) }
    val currentExec = executors.firstOrNull { it.id == exec } ?: executors.first()
    val manualModel = currentExec.source == "opencode-catalog" // opencode：模型手填（下方输入框），不再重复显示模型 chip

    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            // 执行 Agent 下拉
            Box {
                Text(
                    currentExec.label,
                    fontSize = 13.sp, color = fg,
                    modifier = Modifier.background(Color(0xFFF1F1F3), RoundedCornerShape(14.dp)).clickable { execMenu = true }.padding(horizontal = 10.dp, vertical = 5.dp),
                )
                DropdownMenu(expanded = execMenu, onDismissRequest = { execMenu = false }) {
                    for (e in executors) {
                        DropdownMenuItem(text = { Text(e.label + if (e.id == exec) "  ✓" else "", fontSize = 14.sp) }, onClick = {
                            execMenu = false
                            exec = e.id
                            // 切 Agent 自动改选该 Agent 的默认模型（优先免费 0.00x）；defaultOnly 执行器传空串走桌面默认模型。
                            model = e.defaultModelId()
                            onExecModelChanged?.invoke(exec to model)
                        })
                    }
                }
            }
            if (!manualModel) {
                Spacer(Modifier.size(8.dp))
                // 该 Agent 的模型清单（带 cost）；chip 显示可读的模型名而不是原始 id
                // 注意：桌面回传的 model_label 可能是不带 provider 的模型 id（如 hy4.1-flash）→ 两种形态都要能匹配到目录项。
                fun matches(m: GatewayModel, value: String): Boolean =
                    m.fullId() == value || m.id == value || (value.contains('/') && m.id == value.substringAfter('/'))
                val selectedModel = currentExec.models.firstOrNull { matches(it, model) }
                val chipText = when {
                    currentExec.defaultOnly || model.isBlank() || model == currentExec.label + "/" -> "默认模型"
                    selectedModel != null -> selectedModel.name.ifBlank { selectedModel.id } + (if (selectedModel.cost.isNotBlank()) " · ${selectedModel.cost}" else "")
                    else -> model
                }
                Box {
                    Text(
                        chipText,
                        fontSize = 13.sp, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.background(Color(0xFFF1F1F3), RoundedCornerShape(14.dp)).clickable {
                            modelMenu = !currentExec.defaultOnly && (currentExec.models.isNotEmpty() || currentExec.source == "desktop")
                        }.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                    DropdownMenu(expanded = modelMenu, onDismissRequest = { modelMenu = false }, modifier = Modifier.heightIn(max = 420.dp)) {
                        // 桌面侧每个 Agent 都有「默认模型」（模型留空 = 由该 Agent 用当前账号/配置的默认模型启动），
                        // 放在清单最上方，选了具体模型后也能切回默认。
                        if (currentExec.source == "desktop") {
                            DropdownMenuItem(text = { Text("默认模型" + if (model.isBlank()) "  ✓" else "", fontSize = 13.sp) }, onClick = {
                                modelMenu = false
                                model = ""
                                onExecModelChanged?.invoke(exec to model)
                            })
                        }
                        for (m in currentExec.models) {
                            val mid = m.fullId()
                            val label = buildString {
                                append(m.name.ifBlank { m.id })
                                if (m.provider.isNotBlank()) append("  · ${m.provider}")
                                if (m.cost.isNotBlank()) append("  · ${m.cost}")
                            }
                            DropdownMenuItem(text = { Text(label + if (matches(m, model)) "  ✓" else "", fontSize = 13.sp) }, onClick = {
                                modelMenu = false
                                model = mid
                                onExecModelChanged?.invoke(exec to model)
                            })
                        }
                    }
                }
            }
        }
        if (currentExec.source != "opencode-catalog" && !currentExec.defaultOnly && currentExec.models.isEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text("（该 Agent 暂无模型清单，用默认模型）", fontSize = 11.sp, color = muted)
        }
        if (manualModel && exec == "opencode") {
            // OpenCode 目录在手机现有 OpenCode 连接里；这里允许直接手填模型名（如 magpie/auto/auto）
            Spacer(Modifier.height(6.dp))
            Text("模型（provider/id，可手改）", fontSize = 11.sp, color = muted, modifier = Modifier.padding(bottom = 3.dp))
            BasicTextField(
                value = model, onValueChange = { model = it; onExecModelChanged?.invoke(exec to model) },
                singleLine = true, textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp, color = fg),
                modifier = Modifier.fillMaxWidth().background(Color(0xFFF1F1F3), RoundedCornerShape(8.dp)).padding(10.dp),
                decorationBox = { inner -> Box { if (model.isEmpty()) Text("provider/id，如 magpie/auto/auto", fontSize = 13.sp, color = muted); inner() } },
            )
        }
        Spacer(Modifier.height(8.dp))
        // 任务描述
        BasicTextField(
            value = prompt, onValueChange = setPrompt,
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp, color = fg),
            modifier = Modifier.fillMaxWidth().height(if (compact) 56.dp else 72.dp).background(Color(0xFFF7F7F8), RoundedCornerShape(8.dp)).padding(10.dp),
            decorationBox = { inner -> Box { if (prompt.isEmpty()) Text("描述要让 ${currentExec.label} 做什么…", fontSize = 14.sp, color = muted); inner() } },
        )
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            if (onCancel != null) {
                Text("取消", fontSize = 14.sp, color = muted, modifier = Modifier.clickable { onCancel() }.padding(horizontal = 10.dp))
            }
            Text(
                submitLabel,
                fontSize = 14.sp, color = Color.White,
                modifier = Modifier.background(if (prompt.isBlank() || busy) Color(0xFF9A9A9A) else Color(0xFF111111), RoundedCornerShape(16.dp))
                    .clickable(enabled = prompt.isNotBlank() && !busy) {
                        busy = true
                        onSubmit(exec, if (currentExec.defaultOnly) "" else model, prompt.trim()) { ok ->
                            busy = false
                        }
                    }
                    .padding(horizontal = 16.dp, vertical = 7.dp),
            )
        }
    }
}


@Composable
private fun GatewayManualForm(canSkip: Boolean = false, onSkip: (() -> Unit)? = null, onPaired: (() -> Unit)? = null) {
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val fg = Color(0xFF1A1A1A)
    val muted = Color(0xFF6B6B6B)
    Column(Modifier.fillMaxWidth().padding(16.dp)) {
        Text("输入电脑端「手机端配对」显示的 6 位数字配对码（同一 Wi-Fi 或外网均可；首次打开 App 也能直接配）：", fontSize = 13.sp, color = muted)
        Spacer(Modifier.height(10.dp))
        BasicTextField(code, { v -> code = v.filter { it.isDigit() }.take(6); err = null }, singleLine = true, enabled = !busy,
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 22.sp, color = fg),
            modifier = Modifier.fillMaxWidth().background(Color(0xFFF1F1F3), RoundedCornerShape(8.dp)).padding(10.dp),
            decorationBox = { inner -> Box { if (code.isEmpty()) Text("6 位配对码", fontSize = 16.sp, color = muted); inner() } })
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            val canPair = code.length == 6 && !busy
            Text("配对", fontSize = 14.sp, color = Color.White,
                modifier = Modifier.background(if (canPair) Color(0xFF111111) else Color(0xFF9A9A9A), RoundedCornerShape(16.dp))
                    .clickable(enabled = canPair) {
                        busy = true
                        err = null
                        // 发现 + 公网会合 + 兑换都要走网络（UDP 等 1.8s + 公网 HTTPS），放 IO 线程避免卡住 Compose 主线程。
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { TasksGatewayClient.discoverAndClaim(code) }
                            busy = false
                            if (ok) onPaired?.invoke() else err = TasksGatewayClient.lastError ?: "配对失败，请重试"
                        }
                    }
                    .padding(horizontal = 18.dp, vertical = 8.dp))
            if (busy) {
                Spacer(Modifier.size(8.dp))
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(6.dp))
                Text("正在配对…", fontSize = 12.sp, color = muted)
            } else {
                val e = err
                if (e != null) { Spacer(Modifier.size(8.dp)); Text(e, fontSize = 12.sp, color = Color(0xFFB3261E)) }
            }
        }
        if (canSkip && onSkip != null) {
            Spacer(Modifier.height(12.dp))
            Text("已配对过？直接进入任务列表 ›", fontSize = 13.sp, color = muted, modifier = Modifier.clickable { onSkip() }.padding(vertical = 4.dp))
        }    }
}
