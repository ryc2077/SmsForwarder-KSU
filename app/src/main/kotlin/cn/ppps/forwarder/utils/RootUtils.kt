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
    fun runSuCommand(command: String, timeoutSec: Long = 15, quiet: Boolean = false): String? {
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
                if (!quiet) Log.e(TAG, "su command timeout")
                return null
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) {
                if (!quiet) Log.e(TAG, "su command exit=${process.exitValue()} output=$output")
                return null
            }
            output
        } catch (e: Exception) {
            if (!quiet) Log.e(TAG, "su command failed: ${e.message}")
            null
        }
    }

    /** 以 stdin 管道给 su 命令喂数据（写文件用，不拼进 shell，避免注入/转义问题）；返回 exit code，失败返回 null */
    fun runSuCommandWithInput(command: String, input: ByteArray, timeoutSec: Long = 60): Int? {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            // 另起线程排空输出，防止管道堵死
            val drain = Thread {
                try {
                    process.inputStream.bufferedReader().use { it.readText() }
                } catch (_: Exception) {
                }
            }
            drain.start()
            process.outputStream.use { it.write(input); it.flush() }
            val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                try {
                    process.destroyForcibly()
                } catch (_: Exception) {
                }
                Log.e(TAG, "su input command timeout")
                return null
            }
            drain.join(5000)
            val code = process.exitValue()
            if (code != 0) Log.e(TAG, "su input command exit=$code cmd=$command")
            code
        } catch (e: Exception) {
            Log.e(TAG, "su input command failed: ${e.message}")
            null
        }
    }

    // App 与守护进程共用的 last_id：谁转过谁认领，对方不再重复发
    const val SHARED_STATE_DIR = "/data/adb/smsforwarder-ksu"
    const val SHARED_LAST_ID_FILE = "$SHARED_STATE_DIR/last_id"

    /** 读共用的 last_id（文件不存在返回 0；静默，缺文件是正常情况） */
    fun readSharedLastId(): Long {
        return runSuCommand("cat $SHARED_LAST_ID_FILE 2>/dev/null", quiet = true)
            ?.trim()?.toLongOrNull() ?: 0L
    }

    /** 写共用的 last_id（只写数字） */
    fun writeSharedLastId(id: Long) {
        runSuCommand("mkdir -p $SHARED_STATE_DIR && echo $id > $SHARED_LAST_ID_FILE", quiet = true)
    }

    /**
     * 短信库当前最大 _id（安装守护进程时做种子，防止首次启动把整库历史全转一遍）。
     * 流式只读第一行就停，不把全库输出读完。
     */
    fun getMaxSmsId(): Long {
        return try {
            val process = ProcessBuilder(
                "su", "-c",
                "content query --uri content://sms/inbox --projection _id --sort \"date DESC\""
            ).redirectErrorStream(true).start()
            var result = 0L
            process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val m = Regex("_id=(\\d+)").find(line)
                    if (m != null) {
                        result = m.groupValues[1].toLongOrNull() ?: 0L
                        break
                    }
                }
            }
            try {
                process.destroyForcibly()
            } catch (_: Exception) {
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "getMaxSmsId failed: ${e.message}")
            0L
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
