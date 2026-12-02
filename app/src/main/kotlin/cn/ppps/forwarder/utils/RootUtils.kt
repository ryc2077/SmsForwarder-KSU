package cn.ppps.forwarder.utils

import java.util.concurrent.TimeUnit

/**
 * KernelSU Root 工具：检测 Root、并以 Root 身份直接查询系统短信库。
 *
 * 背景：小米 HyperOS/MIUI 会把部分验证码短信归为“通知类短信”，不走普通短信广播，
 * SmsReceiver 永远收不到；MIUI 免费网络短信 / 5G 消息也不走短信广播。
 * 但这些短信最终都会落到系统短信库（content://sms），Root 身份可以直接查到。
 *
 * 安全注意：拼进 shell 命令的只有数字（lastId），短信内容绝不拼进命令，防止注入。
 */
@Suppress("PrivatePropertyName")
object RootUtils {

    private val TAG = RootUtils::class.java.simpleName

    data class RootSms(
        val id: Long,
        val address: String,
        val body: String,
        val date: Long,
        val type: Int,
        val subscriptionId: Int,
    )

    // content query 每行以 "Row: N " 开头；body 里可能含逗号、换行，先按行首切块再逐块解析
    private val ROW_SPLIT = Regex("(?m)^Row: \\d+ ")
    private val ROW_PATTERN = Regex(
        "^_id=(\\d+), address=([^,]*), body=(.*), date=(\\d+), type=(\\d+), subscription_id=(-?\\d+)\\s*$",
        RegexOption.DOT_MATCHES_ALL
    )

    /** 执行 su -c 命令，返回 stdout；超时/非 0 退出/异常返回 null */
    private fun runSuCommand(command: String, timeoutSec: Long = 15): String? {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                try {
                    process.destroyForcibly()
                } catch (_: Exception) {
                }
                Log.e(TAG, "su command timeout")
                return null
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                Log.e(TAG, "su command exit=${process.exitValue()} output=$output")
                return null
            }
            output
        } catch (e: Exception) {
            Log.e(TAG, "su command failed: ${e.message}")
            null
        }
    }

    /** 检测 Root 是否可用。KernelSU 首次调用会在管理器里弹授权，需用户放行。 */
    fun checkRoot(): Boolean {
        val output = runSuCommand("id") ?: return false
        val ok = output.contains("uid=0")
        Log.d(TAG, "checkRoot: $ok output=$output")
        return ok
    }

    /** 以 Root 身份查询收件箱里 _id 大于 lastId 的短信，按 date 升序返回。 */
    fun queryNewSms(lastId: Long): List<RootSms> {
        // lastId 是 Long，只拼数字，不会有注入
        val cmd = "content query --uri content://sms/inbox " +
            "--projection _id:address:body:date:type:subscription_id " +
            "--sort \"date ASC\" --where \"_id>$lastId\""
        val output = runSuCommand(cmd) ?: return emptyList()
        if (output.contains("No result found")) return emptyList()
        val list = mutableListOf<RootSms>()
        for (chunk in ROW_SPLIT.split(output)) {
            val text = chunk.trim()
            if (text.isEmpty()) continue
            val m = ROW_PATTERN.matchEntire(text) ?: continue
            try {
                list.add(
                    RootSms(
                        id = m.groupValues[1].toLong(),
                        address = m.groupValues[2],
                        body = m.groupValues[3],
                        date = m.groupValues[4].toLong(),
                        type = m.groupValues[5].toInt(),
                        subscriptionId = m.groupValues[6].toInt(),
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "parse row failed: ${e.message}")
            }
        }
        Log.d(TAG, "queryNewSms lastId=$lastId found=${list.size}")
        return list
    }
}
