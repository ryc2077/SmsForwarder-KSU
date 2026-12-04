package ksu.daemon;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SmsForwarder KSU Root 守护进程（独立进程，不属于 App）。
 *
 * 由 KSU 模块在开机时拉起（service.sh），或由 App 点“安装守护进程”后立即拉起。
 * App 被划掉后台、甚至在设置里“强行停止”后，本进程不受影响，继续转发短信。
 * 强行停止是按 UID 杀整个 cgroup：本进程虽以 root 运行，但从 App 进程内拉起时
 * 仍留在 App 的 cgroup 里，会被连带杀掉。所以 service.sh 用 setsid 新开会话拉起，
 * 且本进程在 main() 最开头就把自己移进根 cgroup（escapeAppCgroup），彻底脱离
 * App 的组。
 *
 * 工作方式：
 * - 监听系统短信库目录（inotify，java.nio.file.WatchService）：库文件一变就触发扫描，
 *   平时不轮询；WatchService 不可用时退到定时轮询（默认 30 秒）。
 * - 以 Root 身份调系统 `content query` 直接查短信库（与 App 内 RootUtils 同一套查询），
 *   只处理 _id 大于已见最大值的收件箱新行。
 * - 转发目标从 /data/adb/smsforwarder-ksu/daemon.conf 读（由 App 安装时写入，
 *   只在手机上，绝不进仓库）：webhook_url / method / web_params_b64 / device_mark。
 * - 去重：与 App 共用 /data/adb/smsforwarder-ksu/last_id（谁转过谁认领），
 *   另有本地指纹集合（from+body+date 的 md5，最近 200 条）；扫描前先等 3 秒，
 *   让还活着的 App 先认领，避免两者同时扫到同一条造成重复。
 * - 日志写 /data/adb/smsforwarder-ksu/daemon.log，只记发件人、_id 和结果，不记短信正文。
 *
 * 运行方式（Root）：CLASSPATH=/data/adb/modules/smsforwarder-daemon/daemon.dex
 * app_process /system/bin ksu.daemon.SmsDaemon
 */
public class SmsDaemon {

    private static final String STATE_DIR = "/data/adb/smsforwarder-ksu";
    private static final String CONF_FILE = STATE_DIR + "/daemon.conf";
    private static final String LAST_ID_FILE = STATE_DIR + "/last_id";
    private static final String FP_FILE = STATE_DIR + "/daemon_fingerprints";
    private static final String PID_FILE = STATE_DIR + "/daemon.pid";
    private static final String LOG_FILE = STATE_DIR + "/daemon.log";
    private static final String LOG_FILE_OLD = STATE_DIR + "/daemon.log.1";
    private static final String DB_DIR = "/data/data/com.android.providers.telephony/databases";

    private static final long LOG_MAX_BYTES = 200 * 1024;
    private static final int FP_MAX = 200;
    private static final int CLAIM_DELAY_MS = 3000;
    private static final int SCAN_DEBOUNCE_MS = 800;

    // 与 App 内 RootUtils 完全相同的解析规则（content query 输出格式）
    private static final Pattern ROW_SPLIT = Pattern.compile("(?m)^Row: \\d+ ");
    private static final Pattern ROW_PATTERN = Pattern.compile(
            "^_id=(\\d+), address=([^,]*), body=(.*), date=(\\d+), type=(\\d+), subscription_id=(-?\\d+)\\s*$",
            Pattern.DOTALL);
    // 部分设备的短信库（短信 restricted 视图）没有 subscription_id 列，
    // 查它会直接报 SQLiteException，整条查询失败——用不带这列的规则兜底。
    private static final Pattern ROW_PATTERN_NO_SUB = Pattern.compile(
            "^_id=(\\d+), address=([^,]*), body=(.*), date=(\\d+), type=(\\d+)\\s*$",
            Pattern.DOTALL);
    private static final Pattern ID_PATTERN = Pattern.compile("_id=(\\d+)");

    private static class SmsRow {
        long id;
        String address;
        String body;
        long date;
        int type;
        int subscriptionId;
    }

    // 配置（每次扫描前重读，App 改配置后不用重启守护进程）
    private volatile String webhookUrl = "";
    private volatile String method = "POST";
    private volatile String webParams = "";
    private volatile String deviceMark = "";
    private volatile int pollSec = 30;

    private final Set<String> fingerprints = new LinkedHashSet<>();
    private volatile boolean stopRequested = false;
    // 该设备短信库有没有 subscription_id 列：默认当作有（真机一般都有），
    // 第一次查到 "no such column" 就永久改成无，之后不再带这列查。
    private volatile boolean hasSubscriptionColumn = true;

    public static void main(String[] args) {
        // 第一件事：把自己移出 App 的 cgroup（见下），再干别的——
        // 写 daemon.pid 的必须是 app_process 本身的 pid（myPid()，/proc/self），
        // 逃逸用的也是同一个 pid。
        escapeAppCgroup();
        new SmsDaemon().run();
    }

    /**
     * 把自己移出 App 的 cgroup，移进根 cgroup。
     * 强行停止是按 UID 杀整个 cgroup：守护进程虽以 root 运行，但从 App 进程内
     * （su）拉起时仍留在 App 的 cgroup 里，会被连带杀掉。把自己的 pid 写进
     * 根 cgroup 的 cgroup.procs 即可脱离（写 cgroup.procs 会移动整个线程组）。
     * 挂载点因设备而异，不能硬编码：先从 /proc/mounts 找出所有 cgroup/cgroup2
     * 挂载点（模拟器在 /dev/blkio、/acct、/dev/cpuctl 等处，HyperOS 真机也是
     * 经典 v1 布局，/sys/fs/cgroup 在这些设备上根本不存在——fix1 只认
     * /sys/fs/cgroup 与 /dev/cgroup，所以逃逸失败），逐个把自己移进该层级的
     * 根；再补硬编码路径和各挂载点下的子目录（v1 控制器根目录）做兜底。写失败
     * 只记一行日志，绝不退出。
     */
    private static void escapeAppCgroup() {
        long pid = myPid();
        if (pid <= 0) return;
        int moved = 0;
        // 1) 各挂载点的根：/proc/mounts 里找 cgroup/cgroup2
        List<String> mounts = readCgroupMounts();
        for (String mnt : mounts) {
            if (writePidToCgroup(mnt + "/cgroup.procs", pid)) moved++;
        }
        // 2) 硬编码路径兜底（cgroup v2 统一层级常见位置）
        for (String path : new String[]{"/sys/fs/cgroup/cgroup.procs", "/dev/cgroup/cgroup.procs"}) {
            if (writePidToCgroup(path, pid)) moved++;
        }
        // 3) v1 逐控制器子目录兜底：已发现的挂载点 + 硬编码位置都扫一遍
        Set<String> bases = new LinkedHashSet<String>(mounts);
        bases.add("/sys/fs/cgroup");
        bases.add("/dev/cgroup");
        for (String base : bases) {
            File[] subs = new File(base).listFiles();
            if (subs == null) continue;
            for (File sub : subs) {
                if (sub.isDirectory() && writePidToCgroup(sub.getAbsolutePath() + "/cgroup.procs", pid)) {
                    moved++;
                }
            }
        }
        if (moved > 0) {
            log("moved out of app cgroup (" + moved + " hierarchies) pid=" + pid);
        } else {
            log("cgroup escape failed (still in app cgroup, force-stop may kill daemon)");
        }
    }

    /** 从 /proc/mounts 读出所有 cgroup/cgroup2 挂载点（去重，保持出现顺序）。 */
    private static List<String> readCgroupMounts() {
        List<String> mounts = new ArrayList<String>();
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader("/proc/mounts"));
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split("\\s+");
                if (f.length >= 3 && (f[2].equals("cgroup") || f[2].equals("cgroup2"))) {
                    String mnt = f[1].replace("\\040", " ");
                    if (!mounts.contains(mnt)) mounts.add(mnt);
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (r != null) {
                try {
                    r.close();
                } catch (Exception ignored) {
                }
            }
        }
        return mounts;
    }

    private static boolean writePidToCgroup(String path, long pid) {
        try {
            FileWriter w = new FileWriter(new File(path), false);
            try {
                w.write(Long.toString(pid));
            } finally {
                w.close();
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void run() {
        new File(STATE_DIR).mkdirs();
        if (alreadyRunning()) {
            System.out.println("SmsDaemon already running, exit");
            return;
        }
        writePid();
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                new File(PID_FILE).delete();
            }
        }));
        log("daemon started pid=" + myPid());

        // 等配置出现（模块装完、App 还没写配置时先等着，不退出）
        while (!loadConf()) {
            log("no daemon.conf yet, wait 60s (install from the App first)");
            sleep(60 * 1000);
        }

        loadFingerprints();
        long lastId = readLastId();
        if (lastId <= 0) {
            // 没有共享 last_id：用库里当前最大 _id 做种子，只转以后的新短信，
            // 不把整库历史全转一遍
            long maxId = getMaxSmsId();
            if (maxId > 0) {
                writeLastId(maxId);
                log("seeded last_id=" + maxId + " (history not forwarded)");
            }
        }

        scan(); // 启动先补扫一次

        WatchService watch = null;
        try {
            watch = FileSystems.getDefault().newWatchService();
            Paths.get(DB_DIR).register(watch,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_CREATE);
            log("watching " + DB_DIR);
        } catch (Exception e) {
            log("WatchService unavailable (" + e.getMessage() + "), fallback to polling every " + pollSec + "s");
            watch = null;
        }

        while (!stopRequested) {
            try {
                if (watch != null) {
                    WatchKey key = watch.poll(pollSec, TimeUnit.SECONDS);
                    if (key == null) {
                        scan(); // 超时：兜底扫一次
                        continue;
                    }
                    boolean smsDbChanged = false;
                    for (WatchEvent<?> event : key.pollEvents()) {
                        Object ctx = event.context();
                        if (ctx != null && ctx.toString().startsWith("mmssms.db")) {
                            smsDbChanged = true;
                        }
                    }
                    boolean valid = key.reset();
                    if (!valid) {
                        log("watch key invalid, fallback to polling");
                        watch = null;
                        continue;
                    }
                    if (smsDbChanged) {
                        sleep(SCAN_DEBOUNCE_MS);
                        scan();
                    }
                } else {
                    sleep(pollSec * 1000L);
                    scan();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log("loop error: " + e.getMessage());
                sleep(10 * 1000);
            }
        }
        log("daemon stopped");
    }

    // ---------------- 配置与状态文件 ----------------

    private boolean loadConf() {
        File f = new File(CONF_FILE);
        if (!f.exists()) return false;
        try {
            String webhook = "";
            String m = "POST";
            String paramsB64 = "";
            String mark = "";
            int poll = 30;
            for (String line : readLines(f)) {
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if (k.equals("webhook_url")) webhook = v;
                else if (k.equals("method")) m = v;
                else if (k.equals("web_params_b64")) paramsB64 = v;
                else if (k.equals("device_mark")) mark = v;
                else if (k.equals("poll_sec")) {
                    try {
                        poll = Integer.parseInt(v);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            if (webhook.isEmpty()) return false;
            webhookUrl = webhook;
            method = m.isEmpty() ? "POST" : m.toUpperCase(Locale.US);
            deviceMark = mark;
            pollSec = Math.max(10, Math.min(3600, poll));
            if (!paramsB64.isEmpty()) {
                try {
                    webParams = new String(java.util.Base64.getDecoder().decode(paramsB64),
                            StandardCharsets.UTF_8);
                } catch (Exception e) {
                    webParams = "";
                }
            } else {
                webParams = "";
            }
            return true;
        } catch (Exception e) {
            log("loadConf failed: " + e.getMessage());
            return false;
        }
    }

    private List<String> readLines(File f) throws IOException {
        List<String> lines = new ArrayList<>();
        BufferedReader r = new BufferedReader(new InputStreamReader(
                new java.io.FileInputStream(f), StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = r.readLine()) != null) lines.add(line);
        } finally {
            r.close();
        }
        return lines;
    }

    private long readLastId() {
        try {
            for (String line : readLines(new File(LAST_ID_FILE))) {
                String t = line.trim();
                if (!t.isEmpty()) return Long.parseLong(t);
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    /** 原子写 last_id（先写临时文件再改名），App 与守护进程共用此文件认领短信 */
    private void writeLastId(long id) {
        try {
            File tmp = new File(LAST_ID_FILE + ".tmp");
            FileWriter w = new FileWriter(tmp, false);
            try {
                w.write(Long.toString(id));
            } finally {
                w.close();
            }
            if (!tmp.renameTo(new File(LAST_ID_FILE))) {
                new File(LAST_ID_FILE).delete();
                tmp.renameTo(new File(LAST_ID_FILE));
            }
        } catch (Exception e) {
            log("writeLastId failed: " + e.getMessage());
        }
    }

    private void loadFingerprints() {
        try {
            for (String line : readLines(new File(FP_FILE))) {
                String t = line.trim();
                if (!t.isEmpty()) fingerprints.add(t);
            }
        } catch (Exception ignored) {
        }
    }

    private void saveFingerprints() {
        try {
            FileWriter w = new FileWriter(new File(FP_FILE), false);
            try {
                for (String fp : fingerprints) {
                    w.write(fp);
                    w.write("\n");
                }
            } finally {
                w.close();
            }
        } catch (Exception e) {
            log("saveFingerprints failed: " + e.getMessage());
        }
    }

    private boolean alreadyRunning() {
        try {
            for (String line : readLines(new File(PID_FILE))) {
                String t = line.trim();
                if (t.isEmpty()) continue;
                long pid = Long.parseLong(t);
                if (new File("/proc/" + pid).exists()) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    // Android 没有 java.lang.ProcessHandle（Java 9 的 API，libcore 里根本没有），
    // 用它会在启动时直接 NoClassDefFoundError 崩掉（第 13 轮 E2E 的 crash 日志
    // 已证实）。/proc/self 是 Linux 通用办法，不依赖任何 Android API。
    private static long myPid() {
        try {
            return Long.parseLong(new File("/proc/self").getCanonicalFile().getName());
        } catch (Exception e) {
            return -1;
        }
    }

    private void writePid() {
        try {
            FileWriter w = new FileWriter(new File(PID_FILE), false);
            try {
                w.write(Long.toString(myPid()));
            } finally {
                w.close();
            }
        } catch (Exception e) {
            log("writePid failed: " + e.getMessage());
        }
    }

    // ---------------- 日志（不记短信正文） ----------------

    private static synchronized void log(String msg) {
        String line = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
                .format(new Date()) + " " + msg;
        System.out.println(line);
        try {
            File f = new File(LOG_FILE);
            if (f.exists() && f.length() > LOG_MAX_BYTES) {
                new File(LOG_FILE_OLD).delete();
                f.renameTo(new File(LOG_FILE_OLD));
            }
            FileWriter w = new FileWriter(f, true);
            try {
                w.write(line);
                w.write("\n");
            } finally {
                w.close();
            }
        } catch (Exception ignored) {
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------- 查库 ----------------

    /** 执行命令并读完输出；超时/非 0 退出返回 null（用排空线程避免管道堵死） */
    private String execCmd(String[] cmd, long timeoutSec) {
        Process process = null;
        try {
            process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            final Process p = process;
            final StringBuilder out = new StringBuilder();
            Thread drain = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        BufferedReader r = new BufferedReader(
                                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                        char[] buf = new char[8192];
                        int n;
                        while ((n = r.read(buf)) != -1) out.append(buf, 0, n);
                    } catch (Exception ignored) {
                    }
                }
            });
            drain.start();
            boolean finished = process.waitFor(timeoutSec, TimeUnit.SECONDS);
            drain.join(5000);
            if (!finished) {
                try {
                    process.destroyForcibly();
                } catch (Exception ignored) {
                }
                log("cmd timeout: " + cmd[0]);
                return null;
            }
            if (process.exitValue() != 0) return null;
            return out.toString();
        } catch (Exception e) {
            log("exec failed: " + e.getMessage());
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                try {
                    process.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 查 _id 大于 lastId 的收件箱短信，按 date 升序 */
    private List<SmsRow> queryNewSms(long lastId) {
        List<SmsRow> list = new ArrayList<>();
        String output = queryInbox(lastId, hasSubscriptionColumn);
        if (output != null && output.contains("no such column: subscription_id") && hasSubscriptionColumn) {
            // 该设备没有 subscription_id 列：去掉这列重试一次，之后都按无该列查。
            hasSubscriptionColumn = false;
            log("no subscription_id column, retry without it");
            output = queryInbox(lastId, false);
        }
        if (output == null || output.contains("No result found")) return list;
        Pattern rowPattern = hasSubscriptionColumn ? ROW_PATTERN : ROW_PATTERN_NO_SUB;
        for (String chunk : ROW_SPLIT.split(output)) {
            String text = chunk.trim();
            if (text.isEmpty()) continue;
            Matcher m = rowPattern.matcher(text);
            if (!m.matches()) continue;
            try {
                SmsRow row = new SmsRow();
                row.id = Long.parseLong(m.group(1));
                row.address = m.group(2);
                row.body = m.group(3);
                row.date = Long.parseLong(m.group(4));
                row.type = Integer.parseInt(m.group(5));
                row.subscriptionId = hasSubscriptionColumn ? Integer.parseInt(m.group(6)) : -1;
                list.add(row);
            } catch (Exception e) {
                log("parse row failed: " + e.getMessage());
            }
        }
        return list;
    }

    private String queryInbox(long lastId, boolean withSubscription) {
        String projection = withSubscription
                ? "_id:address:body:date:type:subscription_id"
                : "_id:address:body:date:type";
        // 超时 90 秒：content 本身又是一个 app_process，冷启动就要时间；
        // 真机约 1 秒就回，模拟器软仿真（TCG）下要 30-45 秒，15 秒根本不够
        // （第 14 轮 E2E：每次都是 cmd timeout: content，一条也没查到）。
        return execCmd(new String[]{
                "content", "query", "--uri", "content://sms/inbox",
                "--projection", projection,
                "--sort", "date ASC", "--where", "_id>" + lastId}, 90);
    }

    /** 库里当前最大 _id（做种子用：只读第一行就停，不把全库输出读完） */
    private long getMaxSmsId() {
        Process process = null;
        try {
            process = new ProcessBuilder("content", "query",
                    "--uri", "content://sms/inbox",
                    "--projection", "_id", "--sort", "date DESC")
                    .redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            String line;
            long result = 0;
            while ((line = r.readLine()) != null) {
                Matcher m = ID_PATTERN.matcher(line);
                if (m.find()) {
                    result = Long.parseLong(m.group(1));
                    break;
                }
            }
            return result;
        } catch (Exception e) {
            log("getMaxSmsId failed: " + e.getMessage());
            return 0;
        } finally {
            if (process != null) {
                try {
                    process.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
        }
    }

    // ---------------- 扫描与转发 ----------------

    private void scan() {
        try {
            loadConf();
            if (webhookUrl.isEmpty()) {
                log("scan skipped: no webhook_url");
                return;
            }
            long lastId = readLastId();
            List<SmsRow> rows = queryNewSms(lastId);
            if (rows.isEmpty()) return;
            // 给还活着的 App 3 秒先认领：它扫得比守护进程快，认领后会推进共享 last_id
            sleep(CLAIM_DELAY_MS);
            long claimedUpTo = readLastId();
            int forwarded = 0;
            boolean fpChanged = false;
            Set<Long> resolved = new HashSet<>();
            for (SmsRow row : rows) {
                if (row.type != 1) { resolved.add(row.id); continue; } // 只要收件箱
                if (row.id <= claimedUpTo) { resolved.add(row.id); continue; } // 已被 App 认领
                String fp = md5(row.address + "\n" + row.body + "\n" + row.date);
                if (fingerprints.contains(fp)) { resolved.add(row.id); continue; }
                if (sendWithRetry(row)) {
                    fingerprints.add(fp);
                    fpChanged = true;
                    forwarded++;
                    resolved.add(row.id);
                    log("forwarded id=" + row.id + " from=" + row.address);
                } else {
                    log("FAILED id=" + row.id + " from=" + row.address + " (3 retries, will retry next scan)");
                }
            }
            while (fingerprints.size() > FP_MAX) {
                String first = fingerprints.iterator().next();
                fingerprints.remove(first);
            }
            if (fpChanged) saveFingerprints();
            // 只把 last_id 推进到连续已解决的最大 _id：发送失败的行不推进，下次扫描重发，
            // 避免服务器暂时不可用时丢短信；已发送的后续行靠指纹去重，不会重复发。
            // 写回时取与当前共享值的较大者，绝不把 App 已推进的 last_id 往回拨。
            long newLastId = lastId;
            List<SmsRow> byId = new ArrayList<>(rows);
            byId.sort(Comparator.comparingLong(r -> r.id));
            for (SmsRow row : byId) {
                if (row.id <= claimedUpTo || resolved.contains(row.id)) {
                    if (row.id > newLastId) newLastId = row.id;
                } else break;
            }
            writeLastId(Math.max(newLastId, readLastId()));
            if (forwarded > 0) log("scan forwarded=" + forwarded + " last_id=" + newLastId);
        } catch (Exception e) {
            log("scan failed: " + e.getMessage());
        }
    }

    private boolean sendWithRetry(SmsRow row) {
        int[] delaysSec = {0, 5, 15};
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) sleep(delaysSec[attempt] * 1000L);
            try {
                if (sendOnce(row)) return true;
            } catch (Exception e) {
                log("send attempt " + (attempt + 1) + " failed id=" + row.id + ": " + e.getMessage());
            }
        }
        return false;
    }

    private boolean sendOnce(SmsRow row) throws Exception {
        String url = webhookUrl;
        String body;
        String contentType;
        if (!webParams.isEmpty()) {
            // 自定义 JSON 模板：替换占位符（与 App 的 WebhookUtils 同一套）
            body = webParams
                    .replace("[from]", jsonEscape(row.address))
                    .replace("[msg]", jsonEscape(row.body))
                    .replace("[timestamp]", Long.toString(row.date))
                    .replace("[sim_slot]", Integer.toString(row.subscriptionId))
                    .replace("[device_mark]", jsonEscape(deviceMark))
                    .replace("[receive_time]", new SimpleDateFormat(
                            "yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date(row.date)));
            contentType = "application/json; charset=UTF-8";
        } else {
            // 默认表单（与 SmsForwarder 默认发法一致，服务器直接收）
            StringBuilder sb = new StringBuilder();
            sb.append("from=").append(URLEncoder.encode(row.address, "UTF-8"));
            sb.append("&content=").append(URLEncoder.encode(row.body, "UTF-8"));
            sb.append("&timestamp=").append(URLEncoder.encode(Long.toString(row.date), "UTF-8"));
            sb.append("&subscription=").append(URLEncoder.encode(
                    Integer.toString(row.subscriptionId), "UTF-8"));
            sb.append("&device_mark=").append(URLEncoder.encode(deviceMark, "UTF-8"));
            sb.append("&type=").append(URLEncoder.encode("sms", "UTF-8"));
            body = sb.toString();
            contentType = "application/x-www-form-urlencoded; charset=UTF-8";
        }

        HttpURLConnection conn = null;
        try {
            if ("GET".equals(method)) {
                String sep = url.contains("?") ? "&" : "?";
                conn = (HttpURLConnection) new URL(url + sep + body).openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                conn.setRequestMethod("GET");
            } else {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", contentType);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                // 用 setFixedLengthStreamingMode 发 Content-Length，不要手动设
                // Content-Length 请求头（会与默认的 chunked 传输冲突导致服务端断连）
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = conn.getOutputStream();
                try {
                    os.write(bytes);
                    os.flush();
                } finally {
                    os.close();
                }
            }
            int code = conn.getResponseCode();
            String resp = readResponse(conn, code);
            if (code >= 200 && code < 300) return true;
            log("send http=" + code + " resp=" + (resp.length() > 200 ? resp.substring(0, 200) : resp));
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String readResponse(HttpURLConnection conn, int code) {
        try {
            java.io.InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in == null) return "";
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) != -1 && sb.length() < 4096) sb.append(buf, 0, n);
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String md5(String s) {
        try {
            MessageDigest d = MessageDigest.getInstance("MD5");
            byte[] bytes = d.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else sb.append(c);
                    break;
            }
        }
        return sb.toString();
    }
}
