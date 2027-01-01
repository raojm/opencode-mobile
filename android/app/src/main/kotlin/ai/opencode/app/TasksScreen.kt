package ai.opencode.app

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * ByteWorld 手机端「任务」页：复用桌面统一任务网关（[TasksGatewayClient]）。
 * - 列表：手机端统一任务线程（标题、最新状态、执行 Agent · 模型）
 * - 新建：执行 Agent 下拉（桌面 catalog）+ 该 Agent 模型清单（显示 cost；opencode 类走手填模型）
 * - 详情：顶部 执行 Agent · 模型 · 状态；时间线按 events.kind 渲染（status/thinking/text/tool/error…）+ 结果/错误；追问（可切 Agent/模型）+ 取消
 */
@Composable
fun ByteWorldTasksScreen(onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var catalog by remember { mutableStateOf<List<GatewayExecutor>>(emptyList()) }
    var threads by remember { mutableStateOf<List<TaskThread>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var openThreadId by remember { mutableStateOf<String?>(null) }

    val gatewayReady = ByteWorldGateway.isReady
    LaunchedEffect(Unit) {
        while (true) {
            val list = TasksGatewayClient.threads()
            if (list != null) {
                threads = list.sortedByDescending { it.updatedAt }
                error = null
            } else if (ByteWorldGateway.isReady) {
                error = "无法连接桌面任务网关：" + (TasksGatewayClient.lastError ?: "网络异常")
            }
            if (catalog.isEmpty()) TasksGatewayClient.catalog()?.let { catalog = it }
            loading = false
            delay(2000)
        }
    }
    // 刚配对成功（6 位码 / 配对链接）：立刻清掉旧提示并拉一次列表+目录，不等下一轮 2s 轮询，避免闪现「尚未配对」空态。
    LaunchedEffect(gatewayReady) {
        if (!gatewayReady) return@LaunchedEffect
        error = null
        val list = TasksGatewayClient.threads()
        if (list != null) threads = list.sortedByDescending { it.updatedAt }
        if (catalog.isEmpty()) TasksGatewayClient.catalog()?.let { catalog = it }
        loading = false
    }

    val bg = Color(0xFFF7F7F8)
    val card = Color.White
    val fg = Color(0xFF1A1A1A)
    val muted = Color(0xFF6B6B6B)
    val accent = Color(0xFF111111)

    // 吸收空白区域点击：任务页是叠加在原会话页上方的全屏层，若不拦截，点空白处会穿透触发下层聊天页的按钮（附件/发送）。
    Column(Modifier.fillMaxSize().background(bg).clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) { }) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (openThreadId != null) {
                Text("‹ 返回", fontSize = 15.sp, color = muted, modifier = Modifier.clickable { openThreadId = null }.padding(end = 12.dp))
            }
            Text("任务", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = fg, modifier = Modifier.weight(1f))
            Text("关闭", fontSize = 14.sp, color = muted, modifier = Modifier.clickable { onClose() })
        }
        if (!ByteWorldGateway.isReady) {
            GatewayManualForm()
        } else when {
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp)) }
            else -> {
                val open = openThreadId?.let { id -> threads.firstOrNull { it.remoteId == id || it.id == id } }
                if (open != null) {
                    TaskDetail(open, catalog, scope) { id, title, exec, model, prompt, done ->
                        scope.launch {
                            val ok = TasksGatewayClient.dispatch(threadId = id, title = title, executor = exec, model = model, prompt = prompt)
                            done(ok)
                        }
                    }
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
            Text(error, color = Color(0xFFB3261E), fontSize = 13.sp, modifier = Modifier.padding(8.dp))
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
            DispatchComposer(
                catalog = catalog, initialExec = "opencode", initialModel = "magpie/auto/auto",
                submitLabel = "派发", onCancel = { creating = false },
                onSubmit = { exec, model, prompt, done ->
                    scope.launch {
                        val ok = TasksGatewayClient.dispatch(null, prompt.take(30), exec, model, prompt)
                        done(ok)
                        if (ok) creating = false
                    }
                },
            )
        }
        if (threads.isEmpty() && !creating) item {
            Text("还没有任务。点「＋ 新建任务」选择执行 Agent 和模型派发第一条任务。", color = muted, fontSize = 14.sp, modifier = Modifier.padding(16.dp))
        }
        items(threads, key = { it.id }) { th ->
            val last = th.turns.lastOrNull()
            Column(
                Modifier.fillMaxWidth().background(Color.White, RoundedCornerShape(12.dp))
                    .clickable { onOpen(th) }.padding(14.dp),
            ) {
                Text(th.title.ifBlank { th.turns.firstOrNull()?.prompt?.take(30) ?: th.id }, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(statusBadge(last?.status), fontSize = 12.sp, color = statusColor(last?.status))
                    Spacer(Modifier.size(8.dp))
                    Text("${last?.executorLabel ?: ""} · ${last?.modelLabel ?: ""}", fontSize = 12.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (last != null && last.turnsLine().isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(last.turnsLine(), fontSize = 12.sp, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
    var input by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val last = thread.turns.lastOrNull()
    var exec by remember { mutableStateOf(last?.executor ?: "opencode") }
    var model by remember { mutableStateOf(last?.modelLabel ?: "magpie/auto/auto") }

    val scrollState = rememberScrollState()
    // 打开线程或新 turn / 新事件到达时自动滚到底部，优先展示最新一轮（避免停在最早的历史）。
    LaunchedEffect(thread.turns.size, thread.turns.lastOrNull()?.events?.size ?: 0) {
        kotlinx.coroutines.delay(120)
        scrollState.animateScrollTo(scrollState.maxValue)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scrollState).padding(vertical = 4.dp)) {
            for (turn in thread.turns) {
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).background(Color.White, RoundedCornerShape(12.dp)).padding(14.dp)) {
                    // 顶部：执行的 Agent · 模型 · 状态
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("执行：${turn.executorLabel} · ${turn.modelLabel}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = fg, modifier = Modifier.weight(1f))
                        Text(statusBadge(turn.status), fontSize = 12.sp, color = statusColor(turn.status))
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("我：${turn.prompt}", fontSize = 13.sp, color = muted)
                    Spacer(Modifier.height(8.dp))
                    // 过程时间线：按 events.kind 渲染（与电脑端同粒度）
                    for (ev in turn.events) {
                        EventRow(ev)
                    }
                    if (!turn.error.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text("错误：${turn.error}", fontSize = 13.sp, color = Color(0xFFB3261E))
                    } else if (!turn.resultText.isNullOrBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Text("结果：", fontSize = 12.sp, color = muted, fontWeight = FontWeight.SemiBold)
                        Text(turn.resultText, fontSize = 14.sp, color = fg)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text("执行 Agent：${turn.executorLabel} · 模型：${turn.modelLabel}", fontSize = 11.sp, color = muted)
                    if (turn.busy) {
                        Spacer(Modifier.height(8.dp))
                        Text("取消任务", fontSize = 13.sp, color = Color(0xFFB3261E), modifier = Modifier.clickable {
                            scope.launch { TasksGatewayClient.cancel(turn.id) }
                        })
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
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun EventRow(ev: TaskEvent) {
    val fg = Color(0xFF1A1A1A)
    val muted = Color(0xFF6B6B6B)
    when (ev.kind) {
        "thinking" -> Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Text("思考", fontSize = 11.sp, color = muted)
            Text(ev.text, fontSize = 12.sp, color = muted, maxLines = 8, overflow = TextOverflow.Ellipsis)
        }
        "text" -> Text(ev.text, fontSize = 14.sp, color = fg, modifier = Modifier.padding(vertical = 2.dp))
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
        "info", "system" -> Text(ev.text, fontSize = 12.sp, color = muted, modifier = Modifier.padding(vertical = 2.dp))
        else -> Text(ev.text, fontSize = 12.sp, color = muted, modifier = Modifier.padding(vertical = 2.dp))
    }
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
    val executors = catalog.ifEmpty { listOf(GatewayExecutor("opencode", "OpenCode", "", false, emptyList())) }
    val currentExec = executors.firstOrNull { it.id == exec } ?: executors.first()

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
                            val first = e.models.firstOrNull()
                            model = when {
                                e.defaultOnly -> ""
                                first != null -> listOf(first.provider, first.id).filter { it.isNotBlank() }.joinToString("/").let { if (first.provider.isBlank()) first.id else it }
                                else -> "magpie/auto/auto"
                            }
                            onExecModelChanged?.invoke(exec to model)
                        })
                    }
                }
            }
            Spacer(Modifier.size(8.dp))
            // 该 Agent 的模型清单（带 cost）
            Box {
                Text(
                    if (model.isBlank() || currentExec.defaultOnly || model == currentExec.label + "/") "默认模型" else model,
                    fontSize = 13.sp, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.background(Color(0xFFF1F1F3), RoundedCornerShape(14.dp)).clickable {
                        modelMenu = !currentExec.defaultOnly && (currentExec.models.isNotEmpty() || currentExec.source == "desktop")
                    }.padding(horizontal = 10.dp, vertical = 5.dp),
                )
                DropdownMenu(expanded = modelMenu, onDismissRequest = { modelMenu = false }) {
                    for (m in currentExec.models) {
                        val mid = if (m.provider.isBlank() || m.id.startsWith(m.provider + "/")) m.id else "${m.provider}/${m.id}"
                        val label = buildString {
                            append(m.name.ifBlank { m.id })
                            if (m.provider.isNotBlank()) append("  · ${m.provider}")
                            if (m.cost.isNotBlank()) append("  · ${m.cost}")
                        }
                        DropdownMenuItem(text = { Text(label + if (mid == model) "  ✓" else "", fontSize = 13.sp) }, onClick = {
                            modelMenu = false
                            model = mid
                            onExecModelChanged?.invoke(exec to model)
                        })
                    }
                }
            }
        }
        if (currentExec.source != "opencode-catalog" && !currentExec.defaultOnly && currentExec.models.isEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text("（该 Agent 暂无模型清单，用默认模型）", fontSize = 11.sp, color = muted)
        }
        if (currentExec.id == "opencode" && exec == "opencode" && currentExec.source == "opencode-catalog") {
            // OpenCode 目录在手机现有 OpenCode 连接里；这里允许直接手填模型名（如 magpie/auto/auto）
            Spacer(Modifier.height(6.dp))
            BasicTextField(
                value = model, onValueChange = { model = it; onExecModelChanged?.invoke(exec to model) },
                singleLine = true, textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp, color = fg),
                modifier = Modifier.fillMaxWidth().background(Color(0xFFF1F1F3), RoundedCornerShape(8.dp)).padding(10.dp),
                decorationBox = { inner -> Box { if (model.isEmpty()) Text("模型（provider/id），如 magpie/auto/auto", fontSize = 13.sp, color = muted); inner() } },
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
                            if (!ok && promptValue == null) Unit
                        }
                    }
                    .padding(horizontal = 16.dp, vertical = 7.dp),
            )
        }
    }
}


@Composable
private fun GatewayManualForm() {
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val fg = Color(0xFF1A1A1A)
    val muted = Color(0xFF6B6B6B)
    Column(Modifier.fillMaxWidth().padding(16.dp)) {
        Text("输入电脑端「手机端配对」显示的 6 位数字配对码（同一 Wi-Fi 或外网均可；首次打开 App 也能直接配）：", fontSize = 13.sp, color = muted)
        Spacer(Modifier.height(10.dp))
        BasicTextField(code, { v -> code = v.filter { it.isDigit() }.take(6) }, singleLine = true, textStyle = androidx.compose.ui.text.TextStyle(fontSize = 22.sp, color = fg),
            modifier = Modifier.fillMaxWidth().background(Color(0xFFF1F1F3), RoundedCornerShape(8.dp)).padding(10.dp),
            decorationBox = { inner -> Box { if (code.isEmpty()) Text("6 位配对码", fontSize = 16.sp, color = muted); inner() } })
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            val canPair = code.length == 6 && !busy
            Text("配对", fontSize = 14.sp, color = Color.White,
                modifier = Modifier.background(if (canPair) Color(0xFF111111) else Color(0xFF9A9A9A), RoundedCornerShape(16.dp))
                    .clickable(enabled = canPair) {
                        busy = true
                        // 发现 + 公网会合 + 兑换都要走网络（UDP 等 1.8s + 公网 HTTPS），放 IO 线程避免卡住 Compose 主线程。
                        scope.launch {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { TasksGatewayClient.discoverAndClaim(code) }
                            busy = false
                        }
                    }
                    .padding(horizontal = 18.dp, vertical = 8.dp))
            if (busy) {
                Spacer(Modifier.size(8.dp))
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(6.dp))
                Text("正在配对…", fontSize = 12.sp, color = muted)
            } else {
                val err = TasksGatewayClient.lastError
                if (err != null) { Spacer(Modifier.size(8.dp)); Text(err, fontSize = 12.sp, color = Color(0xFFB3261E)) }
            }
        }
    }
}
