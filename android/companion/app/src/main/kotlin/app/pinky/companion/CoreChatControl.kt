package app.pinky.companion

import android.content.Context
import org.json.JSONObject

/**
 * Sends a natural-language voice/text instruction into Pinky's existing
 * on-device core. Depending on the core state it steers a running task,
 * continues a finished continuable task, or starts a fresh phone-control
 * task. The callback runs on a background thread.
 */
object CoreChatControl {
    data class Result(
        val ok: Boolean,
        val text: String,
        val command: String,
        val state: JSONObject? = null,
    )

    fun submit(context: Context, text: String, callback: (Result) -> Unit) {
        val instruction = text.trim()
        if (instruction.isEmpty()) {
            callback(Result(false, "控制指令为空", "error"))
            return
        }
        val app = context.applicationContext
        CoreClient.background {
            try {
                SystemSetup.ensureCore(app)
                val state = callWithRetry(app) { CoreClient.call(CoreClient.cmd("state")).optJSONObject("state") }
                val agent = state?.optJSONObject("agent")
                val running = agent?.optBoolean("running") == true
                val continuable = Steering.continuable(agent)
                val result = when {
                    running -> {
                        val reply = callWithRetry(app) { CoreClient.call(CoreClient.cmd("steer", "text" to instruction)) }
                        val id = reply.optString("id")
                        Result(
                            true,
                            if (id.isNotEmpty()) "已发送控制指令（steer，消息 $id）" else "已发送控制指令（steer）",
                            "steer",
                            state,
                        )
                    }
                    continuable -> {
                        val settings = TaskSettings(app)
                        val name = agent?.optString("key_name").orEmpty().ifEmpty { settings.keyName(settings.service) }
                        val key = Secrets(app).load(name).orEmpty()
                        val reply = callWithRetry(app) {
                            CoreClient.call(CoreClient.cmd("continue", "text" to instruction, "key" to key))
                        }
                        Result(
                            true,
                            "已继续控制任务（continue）",
                            "continue",
                            reply.optJSONObject("state") ?: state,
                        )
                    }
                    else -> {
                        val settings = TaskSettings(app)
                        val id = settings.service
                        val key = Secrets(app).load(settings.keyName(id)).orEmpty()
                        val reply = callWithRetry(app) { CoreClient.call(settings.startRequest(instruction, key, id)) }
                        Result(
                            true,
                            "已交给手机控制核心执行（start）",
                            "start",
                            reply.optJSONObject("state") ?: state,
                        )
                    }
                }
                callback(result)
            } catch (e: CoreClient.Refused) {
                callback(Result(false, friendlyRefusal(e.code, e.message), "error"))
            } catch (e: Exception) {
                callback(Result(false, "手机控制核心未连接：${e.message ?: e.javaClass.simpleName}", "error"))
            }
        }
    }

    /**
     * The core may still be loading its native library in another process
     * when the first conversation turn arrives. Retry briefly before
     * reporting a connection failure.
     */
    private inline fun <T> callWithRetry(app: Context, block: () -> T): T {
        var last: Exception? = null
        repeat(4) { attempt ->
            try {
                return block()
            } catch (e: CoreClient.Refused) {
                throw e
            } catch (e: Exception) {
                last = e
                if (attempt < 3) {
                    SystemSetup.ensureCore(app)
                    Thread.sleep(250L * (attempt + 1))
                }
            }
        }
        throw last ?: IllegalStateException("control core unavailable")
    }

    private fun friendlyRefusal(code: String, message: String?): String = when (code) {
        "no_key" -> "手机控制需要先在设置中配置模型 API 密钥"
        "no_model" -> "手机控制需要先在设置中选择模型"
        "no_device" -> "无障碍服务尚未开启，请到设置完成系统配置"
        "busy" -> "控制核心正忙，请稍后再试"
        "computer" -> "电脑上的小乖正在使用这台手机"
        "no_task" -> "控制指令为空"
        "empty" -> "控制指令为空"
        else -> "控制核心拒绝：${code.ifEmpty { message ?: "请求失败" }}"
    }
}
