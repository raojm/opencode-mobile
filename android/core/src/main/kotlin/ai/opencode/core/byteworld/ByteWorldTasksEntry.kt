package ai.opencode.core.byteworld

/**
 * ByteWorld：手机端统一任务页入口钩子（6 位配对码配对桌面网关）。
 * app 模块在组合根注册 `onOpen`；设置/配对引导页放显眼入口按钮调用 [open]。
 */
object ByteWorldTasksEntry {
    @Volatile
    var onOpen: (() -> Unit)? = null

    /** 请求打开 ByteWorld 任务页；返回是否已注册处理方。 */
    fun open(): Boolean {
        val h = onOpen ?: return false
        h()
        return true
    }
}