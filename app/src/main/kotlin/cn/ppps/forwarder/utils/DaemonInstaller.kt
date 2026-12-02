package cn.ppps.forwarder.utils

import android.content.Context
import android.util.Base64
import com.google.gson.Gson
import cn.ppps.forwarder.core.Core
import cn.ppps.forwarder.entity.setting.WebhookSetting
import cn.ppps.forwarder.service.RootSmsService
import kotlin.math.maxOf

/**
 * Root 守护进程（KSU 模块）安装器。
 *
 * 守护进程是一个独立的 Java 程序（daemon.dex），由 KSU 模块在开机时拉起，
 * 以 Root 身份运行，不属于 App 进程——App 被划掉后台、甚至在设置里“强行停止”后，
 * 它仍在后台读短信库、向 Webhook 转发。
 *
 * 安装流程（全部经 su 在手机上完成，配置不进仓库）：
 * 1. 从当前启用的 Webhook 发送通道取地址（webServer/method/webParams）；
 * 2. 把 APK assets 里的模块文件（module.prop / service.sh / daemon.dex）
 *    拷到 /data/adb/modules/smsforwarder-daemon/，并按大小校验；
 * 3. 把 Webhook 地址写到 /data/adb/smsforwarder-ksu/daemon.conf（仅 Root 可读）；
 * 4. 用共享 last_id 做种子（防止首次启动把整库历史全转一遍），立即拉起守护进程。
 *
 * 去重：守护进程与 App 的 RootSmsService 共用 /data/adb/smsforwarder-ksu/last_id，
 * 谁转过谁认领；守护进程扫描前还会等 3 秒，让还活着的 App 先认领。
 */
@Suppress("PrivatePropertyName")
object DaemonInstaller {

    private val TAG = DaemonInstaller::class.java.simpleName

    const val MODULE_DIR = "/data/adb/modules/smsforwarder-daemon"
    const val STATE_DIR = "/data/adb/smsforwarder-ksu"
    const val CONF_FILE = "$STATE_DIR/daemon.conf"
    const val PID_FILE = "$STATE_DIR/daemon.pid"
    const val LOG_FILE = "$STATE_DIR/daemon.log"

    private val ASSET_FILES = arrayOf("module.prop", "service.sh", "daemon.dex")

    /** 当前启用的 Webhook 通道（没有则返回 null） */
    fun findWebhookSetting(): WebhookSetting? {
        return try {
            val senders = Core.sender.getAllNonCache()
            for (sender in senders) {
                if (sender.type != TYPE_WEBHOOK || sender.status == STATUS_OFF) continue
                val setting = Gson().fromJson(sender.jsonSetting, WebhookSetting::class.java)
                if (!setting.webServer.isNullOrBlank()) return setting
            }
            null
        } catch (e: Exception) {
            Log.e(TAG, "findWebhookSetting failed: ${e.message}")
            null
        }
    }

    /** 安装并立即启动守护进程（调用方需在后台线程执行） */
    fun install(context: Context): String {
        if (!RootUtils.checkRoot()) {
            return "Root 不可用：请在 KernelSU 管理器里给本 App 授权 Root 后重试"
        }
        val webhook = findWebhookSetting()
            ?: return "请先在发送通道里配置并启用 Webhook 通道，再安装守护进程"
        try {
            // 1. 拷模块文件（经 stdin 管道写，不拼进 shell）
            RootUtils.runSuCommand("mkdir -p $MODULE_DIR $STATE_DIR && chmod 700 $STATE_DIR")
            for (name in ASSET_FILES) {
                val bytes = try {
                    context.assets.open("ksu-daemon/$name").use { it.readBytes() }
                } catch (e: Exception) {
                    return "APK 里缺少守护进程文件（$name），请用 Actions 编出的完整包重装"
                }
                val exit = RootUtils.runSuCommandWithInput("cat > $MODULE_DIR/$name", bytes)
                if (exit != 0) return "写模块文件失败（$name），请重试"
                val size = RootUtils.runSuCommand("stat -c %s $MODULE_DIR/$name")?.trim()?.toLongOrNull()
                if (size == null || size != bytes.size.toLong()) {
                    return "写模块文件校验失败（$name），请重试"
                }
            }
            RootUtils.runSuCommand("chmod 755 $MODULE_DIR/service.sh && chmod 644 $MODULE_DIR/module.prop $MODULE_DIR/daemon.dex")
            // 2. 写配置（经 stdin 管道写，不拼进 shell；webParams 用 base64 防换行）
            val conf = buildString {
                append("webhook_url=").append(webhook.webServer.trim()).append("\n")
                append("method=").append(webhook.method.ifBlank { "POST" }).append("\n")
                append("device_mark=").append(SettingUtils.extraDeviceMark).append("\n")
                append("poll_sec=30\n")
                if (!webhook.webParams.isNullOrBlank()) {
                    val b64 = Base64.encodeToString(
                        webhook.webParams.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
                    )
                    append("web_params_b64=").append(b64).append("\n")
                }
            }
            val confExit = RootUtils.runSuCommandWithInput("cat > $CONF_FILE", conf.toByteArray(Charsets.UTF_8))
            if (confExit != 0) return "写守护进程配置失败，请重试"
            RootUtils.runSuCommand("chmod 600 $CONF_FILE")
            // 3. 共享 last_id 做种子：取 App 已见最大值与短信库当前最大值里较大的那个，
            //    防止守护进程首次启动把整库历史全转一遍
            val maxId = maxOf(RootSmsService.getLastId(context), RootUtils.getMaxSmsId())
            if (maxId > 0) RootUtils.writeSharedLastId(maxId)
            // 4. 立即拉起（首次不用重启；开机由模块 service.sh 拉起）
            RootUtils.runSuCommand("sh $MODULE_DIR/service.sh")
            Thread.sleep(2000)
            SettingUtils.enableRootDaemon = true
            return status()
        } catch (e: Exception) {
            Log.e(TAG, "install failed: ${e.message}")
            return "安装失败：${e.message}"
        }
    }

    /** 卸载守护进程（调用方需在后台线程执行；last_id 和日志保留，重装不重发历史） */
    fun uninstall(): String {
        if (!RootUtils.checkRoot()) {
            return "Root 不可用：请在 KernelSU 管理器里给本 App 授权 Root 后重试"
        }
        return try {
            RootUtils.runSuCommand(
                "PID=$(cat $PID_FILE 2>/dev/null); " +
                    "[ -n \"\$PID\" ] && kill \$PID 2>/dev/null; " +
                    "rm -rf $MODULE_DIR $CONF_FILE $PID_FILE"
            )
            SettingUtils.enableRootDaemon = false
            "守护进程已卸载（模块已删；如需彻底清理请重启手机）"
        } catch (e: Exception) {
            "卸载失败：${e.message}"
        }
    }

    /** 守护进程状态（调用方需在后台线程执行） */
    fun status(): String {
        if (!RootUtils.checkRoot()) {
            return "守护进程：Root 不可用"
        }
        val moduleGone = RootUtils.runSuCommand("ls -d $MODULE_DIR", quiet = true) == null
        if (moduleGone) return "守护进程：未安装"
        val pid = RootUtils.runSuCommand("cat $PID_FILE 2>/dev/null", quiet = true)?.trim()
        val pidNum = pid?.toLongOrNull()
        val running = pidNum != null &&
            RootUtils.runSuCommand("kill -0 $pidNum 2>/dev/null && echo alive", quiet = true)?.contains("alive") == true
        val lastLog = RootUtils.runSuCommand("tail -n 3 $LOG_FILE 2>/dev/null", quiet = true)
            ?.trim()?.lines()?.lastOrNull { it.isNotBlank() } ?: ""
        return if (running) {
            "守护进程：运行中（pid $pidNum）" + if (lastLog.isNotEmpty()) "\n$lastLog" else ""
        } else {
            "守护进程：未运行" + if (lastLog.isNotEmpty()) "，最近日志：$lastLog" else "（点“安装守护进程”拉起）"
        }
    }
}
