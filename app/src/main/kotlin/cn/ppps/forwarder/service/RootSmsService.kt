package cn.ppps.forwarder.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.google.gson.Gson
import com.xuexiang.xutil.security.CipherUtils
import cn.ppps.forwarder.App
import cn.ppps.forwarder.R
import cn.ppps.forwarder.activity.MainActivity
import cn.ppps.forwarder.core.Core
import cn.ppps.forwarder.entity.MsgInfo
import cn.ppps.forwarder.utils.FRONT_CHANNEL_ID
import cn.ppps.forwarder.utils.Log
import cn.ppps.forwarder.utils.PhoneUtils
import cn.ppps.forwarder.utils.RootUtils
import cn.ppps.forwarder.utils.SettingUtils
import cn.ppps.forwarder.utils.Worker
import cn.ppps.forwarder.workers.SendWorker
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.maxOf

/**
 * Root 读取短信库服务（KSU，事件触发版）。
 *
 * 小米 HyperOS/MIUI 会把部分验证码短信归为“通知类短信”，不走普通短信广播，
 * SmsReceiver 永远收不到；MIUI 免费网络短信 / 5G 消息也不走短信广播。
 * 本服务监听系统短信库（content://sms）的变化：库里一有新短信就立即触发，
 * 以 Root 身份查库，把广播漏掉的短信补进与 SmsReceiver 完全相同的转发链路
 * （SendWorker → 转发规则 → 发送通道）。平时不轮询、不耗电。
 *
 * 兜底：服务启动时先补扫一次；另有一个慢速兜底轮询（默认 30 分钟一次），
 * 防止某次 observer 回调丢失。轮询只是兜底，主触发是短信库变化事件。
 *
 * 去重（三层，缺一不可）：
 * 1. 只处理 _id 大于已见最大 _id 的新行，处理过的行永不重读；
 * 2. 查本 App 转发记录（Msg 表）：广播路径已转发的短信跳过；
 * 3. 本地指纹集合（from + body + date 的 md5，最近 200 条）：防止重复入队。
 * 另与 Root 守护进程共用 /data/adb/smsforwarder-ksu/last_id：谁转过谁认领，
 * 对方不再重复发；进循环前再读一次共享 last_id，跳过守护进程刚认领的行。
 */
@Suppress("PrivatePropertyName")
class RootSmsService : Service() {

    private val TAG: String = RootSmsService::class.java.simpleName

    private var notificationManager: NotificationManager? = null
    private var observerThread: HandlerThread? = null
    private var observerHandler: Handler? = null
    private var smsObserver: ContentObserver? = null

    // 一条短信入库会触发多次 onChange（写入、标记已读等），800ms 防抖合并成一次扫描
    private val scanRunnable = Runnable { doScan() }
    private val fallbackRunnable = Runnable { doScan() }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        startForeground(ROOT_NOTIFY_ID, createNotification("Root 短信监听运行中…"))
        observerThread = HandlerThread("RootSmsObserver").apply { start() }
        observerHandler = Handler(observerThread!!.looper)
        smsObserver = object : ContentObserver(observerHandler) {
            override fun onChange(selfChange: Boolean) {
                triggerScan()
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                triggerScan()
            }
        }
        contentResolver.registerContentObserver(Uri.parse("content://sms"), true, smsObserver!!)
        // 启动时先补扫一次，防止服务停掉期间漏掉的短信
        observerHandler!!.post(scanRunnable)
        scheduleFallback()
        Log.d(TAG, "RootSmsService started (event-driven), fallback=${SettingUtils.rootSmsFallbackIntervalMin}min")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            smsObserver?.let { contentResolver.unregisterContentObserver(it) }
            smsObserver = null
            observerHandler?.removeCallbacks(scanRunnable)
            observerHandler?.removeCallbacks(fallbackRunnable)
            observerThread?.quitSafely()
        } catch (_: Exception) {
        }
        isRunning = false
        Log.d(TAG, "RootSmsService stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** observer 回调：防抖后扫一次库 */
    private fun triggerScan() {
        observerHandler?.removeCallbacks(scanRunnable)
        observerHandler?.postDelayed(scanRunnable, SCAN_DEBOUNCE_MS)
    }

    /** 兜底轮询：距上次扫描超过兜底间隔后还没有事件触发，就主动扫一次 */
    private fun scheduleFallback() {
        val intervalMs = (SettingUtils.rootSmsFallbackIntervalMin.coerceIn(5, 1440) * 60 * 1000).toLong()
        observerHandler?.removeCallbacks(fallbackRunnable)
        observerHandler?.postDelayed(fallbackRunnable, intervalMs)
    }

    /** 一次扫描：查库 → 去重 → 入队 SendWorker（与旧版 doPoll 同一套逻辑） */
    private fun doScan() {
        try {
            if (!SettingUtils.enableRootSms) {
                Log.d(TAG, "enableRootSms is off, stop self")
                stopSelf()
                return
            }
            val prefs = statusPrefs()
            // 与守护进程共用 last_id：取两者较大值，守护进程认领过的行不再重复发
            val lastId = maxOf(prefs.getLong(KEY_LAST_ID, 0), RootUtils.readSharedLastId())
            val rows = RootUtils.queryNewSms(lastId)
            var maxId = lastId
            var forwarded = 0
            if (rows.isNotEmpty()) {
                // 守护进程可能刚认领过：进循环前再读一次共享 last_id
                val claimedUpTo = RootUtils.readSharedLastId()
                val fingerprints = prefs.getStringSet(KEY_FINGERPRINTS, emptySet())!!.toMutableSet()
                // Msg.time 是 SendWorker 入库时间（收到短信后几秒内），10 分钟窗口足够覆盖广播路径
                val since = Date(System.currentTimeMillis() - 10 * 60 * 1000L)
                for (row in rows) {
                    if (row.id > maxId) maxId = row.id
                    if (row.type != 1) continue // 只要收件箱
                    if (row.id <= claimedUpTo) continue // 已被守护进程认领
                    val fp = CipherUtils.md5(row.address + "\n" + row.body + "\n" + row.date)
                    if (fingerprints.contains(fp)) continue
                    // 广播路径已转发的，本 App 转发记录（Msg 表）里会有，直接跳过
                    if (Core.msg.countByFromContentSince(row.address, row.body, since) > 0) {
                        fingerprints.add(fp)
                        continue
                    }
                    val (simSlot, subId, simInfo) = resolveSim(row.subscriptionId)
                    // 与 SmsReceiver 完全一致的组装方式，走同一条转发链路
                    val msgInfo = MsgInfo("sms", row.address, row.body, Date(row.date), simInfo, simSlot, subId)
                    val request = OneTimeWorkRequestBuilder<SendWorker>().setInputData(
                        workDataOf(
                            Worker.SEND_MSG_INFO to Gson().toJson(msgInfo)
                        )
                    ).build()
                    WorkManager.getInstance(this).enqueue(request)
                    fingerprints.add(fp)
                    forwarded++
                    Log.d(TAG, "root forward: $msgInfo")
                }
                while (fingerprints.size > 200) {
                    fingerprints.remove(fingerprints.first())
                }
                prefs.edit()
                    .putLong(KEY_LAST_ID, maxId)
                    .putStringSet(KEY_FINGERPRINTS, fingerprints)
                    .putInt(KEY_FORWARDED, prefs.getInt(KEY_FORWARDED, 0) + forwarded)
                    .apply()
                // 同步推进共享 last_id，让守护进程跳过本服务已认领的行
                if (maxId > lastId) RootUtils.writeSharedLastId(maxId)
            }
            prefs.edit()
                .putLong(KEY_LAST_POLL, System.currentTimeMillis())
                .putString(KEY_LAST_ERROR, "")
                .apply()
            if (forwarded > 0) Log.d(TAG, "doScan forwarded=$forwarded")
            updateNotification(statusText(this))
        } catch (e: Exception) {
            Log.e(TAG, "doScan failed: ${e.message}")
            statusPrefs().edit().putString(KEY_LAST_ERROR, e.message ?: "未知错误").apply()
        } finally {
            scheduleFallback()
        }
    }

    /** 与 SmsReceiver 相同的卡槽还原逻辑（subscription_id → simSlot/simInfo） */
    private fun resolveSim(subscriptionId: Int): Triple<Int, Int, String> {
        var simSlot = -1
        if (SettingUtils.subidSim1 > 0 || SettingUtils.subidSim2 > 0) {
            simSlot = if (subscriptionId == SettingUtils.subidSim1) 0 else 1
        } else {
            if (App.SimInfoList.isEmpty()) {
                App.SimInfoList = PhoneUtils.getSimMultiInfo()
            }
            if (App.SimInfoList.isNotEmpty()) {
                for (simInfo in App.SimInfoList.values) {
                    if (simInfo.mSubscriptionId == subscriptionId) {
                        simSlot = simInfo.mSimSlotIndex
                        break
                    }
                }
            }
        }
        val simInfo = when (simSlot) {
            0 -> "SIM1_" + SettingUtils.extraSim1
            1 -> "SIM2_" + SettingUtils.extraSim2
            else -> ""
        }
        return Triple(simSlot, subscriptionId, simInfo)
    }

    private fun statusPrefs(): SharedPreferences =
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun createNotificationChannel() {
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(FRONT_CHANNEL_ID, "SmsForwarder Foreground Service", NotificationManager.IMPORTANCE_LOW)
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(content: String): Notification {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val flags = if (Build.VERSION.SDK_INT >= 30) PendingIntent.FLAG_IMMUTABLE else PendingIntent.FLAG_UPDATE_CURRENT
        val pendingIntent = PendingIntent.getActivity(this, 0, notificationIntent, flags)
        return NotificationCompat.Builder(this, FRONT_CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_forwarder)
            .setContentIntent(pendingIntent)
            .setWhen(System.currentTimeMillis())
            .build()
    }

    private fun updateNotification(content: String) {
        try {
            notificationManager?.notify(ROOT_NOTIFY_ID, createNotification(content))
        } catch (e: Exception) {
            Log.e(TAG, "updateNotification: $e")
        }
    }

    companion object {
        var isRunning = false

        const val ROOT_NOTIFY_ID = 0x1011
        private const val PREFS_NAME = "root_sms_status"
        private const val KEY_LAST_ID = "last_id"
        private const val KEY_FINGERPRINTS = "fingerprints"
        private const val KEY_LAST_POLL = "last_poll"
        private const val KEY_FORWARDED = "forwarded"
        private const val KEY_LAST_ERROR = "last_error"
        private const val SCAN_DEBOUNCE_MS = 800L

        fun start(context: Context) {
            val intent = Intent(context, RootSmsService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RootSmsService::class.java))
        }

        private fun statusPrefs(context: Context): SharedPreferences =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        @SuppressLint("SimpleDateFormat")
        fun statusText(context: Context): String {
            val prefs = statusPrefs(context)
            val lastPoll = prefs.getLong(KEY_LAST_POLL, 0)
            val forwarded = prefs.getInt(KEY_FORWARDED, 0)
            val lastError = prefs.getString(KEY_LAST_ERROR, "") ?: ""
            val timeStr = if (lastPoll > 0) {
                SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(lastPoll))
            } else {
                "从未"
            }
            return if (lastError.isNotEmpty()) {
                "Root 监听：上次 $timeStr（出错：$lastError），已转发 $forwarded 条"
            } else {
                "Root 监听：上次 $timeStr，已转发 $forwarded 条"
            }
        }

        fun getStatusText(context: Context): String = statusText(context)

        /** 本服务已见的最大短信 _id（DaemonInstaller 安装守护进程时做种子用） */
        fun getLastId(context: Context): Long = statusPrefs(context).getLong(KEY_LAST_ID, 0)

        /** 设置页“测试 Root”用（调用方需在后台线程执行）：只检测 + 查库计数，不转发。 */
        fun testRootAndPoll(context: Context): String {
            if (!RootUtils.checkRoot()) {
                return "Root 不可用：请在 KernelSU 管理器里给本 App 授权 Root 后重试"
            }
            val prefs = statusPrefs(context)
            val lastId = prefs.getLong(KEY_LAST_ID, 0)
            val rows = RootUtils.queryNewSms(lastId)
            return if (rows.isEmpty()) {
                "Root 可用（uid=0），短信库里暂无未处理的新短信"
            } else {
                "Root 可用（uid=0），短信库里有 ${rows.size} 条未处理的新短信（最新：${rows.last().address}）"
            }
        }
    }
}
