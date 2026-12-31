package ai.opencode.feature.composer.modelpicker

import ai.opencode.server.model.OpenCodeModel
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * ByteWorld: 桌面「统一任务」的 5 个执行 Agent（派发器）分类。
 *
 * 手机端不新增任何通讯链路：模型仍然来自现有 OpenCode 服务（OpenTunnel + `/api/model`），
 * 这里只在模型弹窗列表顶部加一行「执行 Agent 分类」chips，切换分类时按 provider 过滤模型列表。
 */
data class ExecutorOption(val id: String, val label: String)

/** 与桌面 btweditor-opencode `unified.rs` 的执行器 id 对齐：opencode / workbuddy / trae / doubao / dsh。 */
val ExecutorOptions: List<ExecutorOption> = listOf(
    ExecutorOption("opencode", "OpenCode"),
    ExecutorOption("workbuddy", "WorkBuddy"),
    ExecutorOption("trae", "TRAE CN"),
    ExecutorOption("doubao", "豆包工作"),
    ExecutorOption("dsh", "dsh"),
)

/** 只用「默认模型」、在 OpenCode 目录里没有独立模型清单的执行器（豆包工作 / dsh）。 */
fun executorUsesDefaultModel(executorID: String?): Boolean = executorID == "doubao" || executorID == "dsh"

/**
 * 该执行器支持的模型（全部取自现有 OpenCode 模型目录，按 provider 归类，对应桌面 `picker_choices_for`）：
 * - opencode：整个 OpenCode 目录（桌面 opencode 分支用的就是 `catalog.models`）
 * - workbuddy / trae：magpie 网关模型（桌面 trae 只留 `provider == "magpie"`；workbuddy 的 CLI 内置模型不在该目录里）
 * - doubao / dsh：无独立清单，走默认模型
 */
fun executorModels(executorID: String?, models: List<OpenCodeModel>): List<OpenCodeModel> = when (executorID) {
    "workbuddy", "trae" -> models.filter { it.providerID == "magpie" }
    "doubao", "dsh" -> emptyList()
    else -> models
}

/** 当前选中的执行 Agent 分类：进程内共享，切一次分类所有会话的模型弹窗都跟着用。 */
object ExecutorFilter {
    var executorID: String by mutableStateOf("opencode")

    /** 每个执行器上次选的模型（OpenCodeModel.id）：切回该执行器时恢复它，而不是又回到第一个。 */
    val lastModelByExecutor: MutableMap<String, String> = mutableMapOf()
}
