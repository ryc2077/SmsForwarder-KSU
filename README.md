![SmsForwarder](pic/SmsForwarder.png)

# SmsForwarder-短信转发器

[English Version](README_en.md)

[![GitHub release](https://img.shields.io/github/release/pppscn/SmsForwarder.svg)](https://github.com/pppscn/SmsForwarder/releases) [![GitHub stars](https://img.shields.io/github/stars/pppscn/SmsForwarder)](https://github.com/pppscn/SmsForwarder/stargazers) [![GitHub forks](https://img.shields.io/github/forks/pppscn/SmsForwarder)](https://github.com/pppscn/SmsForwarder/network/members) [![GitHub issues](https://img.shields.io/github/issues/pppscn/SmsForwarder)](https://github.com/pppscn/SmsForwarder/issues) [![GitHub license](https://img.shields.io/github/license/pppscn/SmsForwarder)](https://github.com/pppscn/SmsForwarder/blob/main/LICENSE)

--------

短信转发器——不仅只转发短信，备用机必备神器！

监控Android手机短信、来电、APP通知，并根据指定规则转发到其他手机：钉钉群自定义机器人、钉钉企业内机器人、企业微信群机器人、企业微信应用消息、飞书群机器人、飞书企业应用、邮箱、bark、webhook、Tele****机器人、Server酱、PushPlus、手机短信等。

包括主动控制服务端与客户端，让你轻松远程发短信、查短信、查通话、查话簿、查电量等。（V3.0 新增）

自动任务・快捷指令，轻松自动化，助您事半功倍，更多时间享受亲情陪伴！（v3.3 新增）

--------

## KSU 版（本 fork 新增，基于 v3.5.1）

**解决的问题：** 小米 HyperOS/MIUI 会把部分验证码短信（如 UU远程）归为“通知类短信”，不走普通短信广播，原版 App 完全收不到；MIUI 免费网络短信 / 5G 消息也不走短信广播。本 fork 增加“Root 读取短信库（KSU）”功能：以 Root 身份直接读系统短信库（`content://sms/inbox`），把广播漏掉的短信补进与原来完全相同的转发链路（SendWorker → 转发规则 → 发送通道）。触发方式是事件驱动：短信库一有变化就立即读取，平时不轮询、几乎不耗电；另有每 30 分钟一次兜底补扫（可在设置里改 15/30/60 分钟），防止某次事件回调丢失。

**改了什么：**
- 新增 `Root 读取短信库（KSU）`开关（通用设置 → 转发短信广播下方）：短信库变化事件触发读取（800ms 防抖合并），兜底补扫间隔 15/30/60 分钟（默认 30 分钟）、Root 状态显示、“测试 Root”按钮。服务启动时先补扫一次；前台服务常驻通知保留，进程活着监听才有效。
- 新增前台服务 `RootSmsService` + `RootUtils`（`su -c id` 检测 Root，`su -c content query` 查短信库；命令里只拼数字，短信内容不拼进 shell 命令）。
- 去重（三层）：只处理 `_id` 大于已见最大值的行；查本 App 转发记录（Msg 表）跳过广播已转发的；本地指纹集合（最近 200 条）防重复入队。广播和 Root 两条路同时开也不会重复发。
- 包名改为 `cn.ppps.forwarder.ksu`（可与原版共存，见下），桌面显示名改为“短信转发器 KSU”；版本号 `3.5.1-ksu-coexist-ev-daemon-fix4`、versionCode 64。
- 修复（2026-12-03）：通用设置页里“测试 Root”“安装守护进程”“卸载守护进程”三个按钮之前只设了白色文字、没设背景色，在白卡片上完全看不见（按钮实际存在、可点击，只是在截图里“守护进程：未安装”下方留了一块空白）。现已给三个按钮加上与原版按钮一致的背景色（`sb_color_unpressed=colorStart` + 白色涟漪），白字落在青色按钮上正常可见。

**Root 守护进程（新增，App 被杀后仍转发）：** 常规自启 + WorkManager 防不住设置里的“强行停止”，所以加了一个独立的 Root 守护进程：一个极小的 Java 程序（`daemon/src/ksu/daemon/SmsDaemon.java`，Actions 里用 javac + d8 编成 dex），由 KSU 模块（`/data/adb/modules/smsforwarder-daemon/`，含 module.prop / service.sh / daemon.dex）在开机时拉起，以 Root 身份运行，不属于 App 进程——App 被划掉后台、甚至“强行停止”后，它仍在后台读短信库、向 Webhook 转发。触发方式与 App 内 Root 读取一样是事件驱动（inotify 监听短信库目录，WatchService 不可用时退到 30 秒轮询），启动先补扫一次；发送失败重试 3 次（间隔 0/5/15 秒），3 次都失败也不丢弃——该条不推进共享 last_id，下次扫描（新短信触发或 30 秒兜底轮询）会重发；日志写 `/data/adb/smsforwarder-ksu/daemon.log`（只记发件人、_id 和结果，不记短信正文）。
- 安装：通用设置 → Root 读取短信库下方，点“安装守护进程”。安装时从当前启用的 Webhook 通道取地址，写到手机上仅 Root 可读的 `/data/adb/smsforwarder-ksu/daemon.conf`（不上传、不进仓库）；首次安装立即生效，不用重启；开机由模块 service.sh 自动拉起。点“卸载守护进程”可卸载（模块已删，如需彻底清理请重启手机）。
- 去重：守护进程与 App 共用 `/data/adb/smsforwarder-ksu/last_id`，谁转过谁认领；守护进程扫描前还会等 3 秒，让还活着的 App 先认领。极少数情况下（两者同一秒扫到同一条）仍可能重复一条，无害。
- 修复（2026-12-03）：之前守护进程是经 su 从 App 进程内拉起的，留在 App 的 cgroup 里，设置里“强行停止”按 UID 杀整个 cgroup 时会被连带杀掉（模拟器 E2E 没测出来，因为那次守护进程是经 adb shell 在 App 的组之外启动的）。现 service.sh 用 setsid 新开会话拉起，守护进程在 main() 最开头把自己移进根 cgroup（优先 /sys/fs/cgroup/cgroup.procs，v1 设备逐个控制器根目录都移），强停不再波及。
- 修复（2026-12-04，fix2）：上面那版逃逸逻辑不完整——它只认 /sys/fs/cgroup 与 /dev/cgroup，而模拟器（挂载点在 /dev/blkio、/acct、/dev/cpuctl 等处）与 HyperOS 真机上这两处根本不存在，daemon.log 会出现 "cgroup escape failed"，强停后守护进程仍可能被连带杀掉。现 escapeAppCgroup() 改成从 /proc/mounts 发现所有 cgroup/cgroup2 挂载点，逐个把自己移进该层级的根，原有硬编码路径和 v1 逐控制器兜底保留；E2E 启动器也改成优先进 App 的含 uid_ 按组路径（如 cpuacct 的 /uid_<uid>/pid_<pid>），其它非根路径其次，根路径只做兜底（之前它先进了 /dev/blkio 的根，根本不是 App 的组）。
- 修复（2026-12-04，fix4）：fix2/fix3 的逃逸逻辑有个致命 bug——“扫挂载点下面的子目录”会把守护进程写进各种子组：第 21 轮 E2E 的诊断抓到守护进程落在 freezer:/frozen（FROZEN）、cpuset:/restricted、cpu:/background、cpuacct:/uid_10087，ps 里呈 __refrigerator 的 D 状态，logcat 证实 main() 被调起后就没了下文。根因是挂载点下面的子目录根本不是层级根，而是子组（包括 /dev/freezer/frozen，写进去当场冻住）；守护进程在 main() 里第一件事就是把自己冻住，所以 daemon.log 还是 0 字节。现 escapeAppCgroup() 与 service.sh 的自逃逸都只写挂载点本身（层级根一定是挂载点，/proc/mounts 里全有），子目录扫描彻底删掉；E2E 第 21 轮冒烟跑的双层超时也已验证有效（没再挂住 job，15 分钟就失败返回）。
- 注意：守护进程只能读到已落进系统短信库的短信，走 5G 消息（RCS）通道的仍读不到；每次构建签名随机，KSU 版自己更新仍需卸载重装（守护进程模块不受影响，但重装 App 后需重新点“安装守护进程”）。

**安装（与原版共存，不用卸载原版）：**
1. 直接安装本 fork 的 debug 包（Actions 产物 `SmsF-ksu-arm64-v8a`，红米 K90 Pro Max 用 arm64-v8a）。包名已改为 `cn.ppps.forwarder.ksu`，桌面显示为“短信转发器 KSU”，和原版互不干扰，各自存各自的配置；KSU 版是全新配置，需要重新配 Webhook 和转发规则（见下）。
2. 在 KernelSU 管理器里给“短信转发器 KSU”授权 Root（第一次开 Root 读取时会弹授权）。
3. 打开 KSU 版通用设置 → Root 读取短信库（KSU），点“测试 Root”确认显示“Root 可用”，再重新配置发送通道：Webhook、POST、`https://sms.m365api.kdns.fr/sms?key=你的密钥`（把“你的密钥”换成自己的 key，key 不要写进仓库或公开地方），webParams 留空，转发规则选全部短信。
4. 省电策略设“无限制”、允许自启动、不要清后台，否则监听服务会被杀掉（被杀后系统会尝试重启服务并补扫一次）。

**⚠️ 共存后只留一个 App 开短信转发：** 两个 App 各自存各自的配置，KSU 版的去重只管自己转过的，不管原版转过的；如果两个 App 的短信转发总开关都开着，同一条短信会被转两次。建议：把原版的短信转发总开关关掉，只用 KSU 版（它同时有广播和 Root 两条路）；或者反过来只留原版开着。

**注意：** 每次构建的签名都是随机生成的临时 keystore，KSU 版自己更新时仍需卸载重装（原版不受影响）。真机上 UU 验证码是否能收到，需用户在自己手机上验证；Root 读取只能读到已落进系统短信库的短信，如果某条验证码走的是 5G 消息（RCS）通道、根本没进短信库，Root 也读不到，这种情况请先在短信 App 设置里关闭 5G 消息。

--------

> 注意：从`2022-06-06`开始，原`Java版`的代码归档到`v2.x`分支，不再更新！

> `v3.x` 适配 Android 4.4 ~ 13.0

> `加入SmsF预览体验计划`（在线更新每周构建版，率先体验新版&修复BUG）

**升级操作提示：**

- `加入SmsF预览体验计划`后在线更新（`关于软件`页面开启，`v3.3.0_240305+`适用）
- 手动下载：https://github.com/pppscn/SmsForwarder/actions/workflows/Weekly_Build.yml

--------

## 特别声明:

* 本仓库发布的`SmsForwarder`项目中涉及的任何代码/APK，仅用于测试和学习研究，禁止用于商业用途，不能保证其合法性，准确性，完整性和有效性，请根据情况自行判断。

* 任何用户直接或间接使用或传播`SmsForwarder`的任何代码或APK，无论该等使用是否符合其所在国家或地区，或该等使用或传播发生的国家或地区的法律，`pppscn`和/或代码仓库的任何其他贡献者均不对该等行为产生的任何后果（包括但不限于隐私泄露）负责。

* 如果任何单位或个人认为该项目的代码/APK可能涉嫌侵犯其权利，则应及时通知并提供身份证明，所有权证明，我们将在收到认证文件后删除相关代码/APK。

* 隐私声明： **SmsForwarder 不会收集任何您的隐私数据！！！** APP启动时发送版本信息发送到友盟统计；手动检查新版本时发送版本号用于检查新版本；除此之外，没有任何数据！！！

* 防诈提醒： `SmsForwarder`完全免费开源，请您在 [打赏](https://gitee.com/pp/SmsForwarder/wikis/pages?sort_id=4912193&doc_id=1821427) 前务必确认是否出于自愿？本项目不参与任何刷单返利担保！**请您远离刷单返利陷阱，谨防网络诈骗！**

--------

## 工作流程：

![工作流程](pic/working_principle.png "working_principle.png")

--------

## 界面预览：

![界面预览](pic/screenshots.jpg "screenshots.jpg")

更多截图参见 https://github.com/pppscn/SmsForwarder/wiki

--------

## 下载地址

> ⚠ 首发地址：https://github.com/pppscn/SmsForwarder/releases

> ⚠ 国内镜像：https://gitee.com/pp/SmsForwarder/releases

> ⚠ 网盘下载：https://wws.lanzoui.com/b025yl86h 访问密码：`pppscn`

--------

## 使用文档【新用户必看！】

> ⚠ GitHub Wiki：https://github.com/pppscn/SmsForwarder/wiki

> ⚠ Gitee Wiki：https://gitee.com/pp/SmsForwarder/wikis/pages

![使用流程与问题排查流程](pic/Troubleshooting_Process.png "Troubleshooting_Process.png")

--------

## 反馈与建议：

+ 提交issues 或 pr
+ 加入交流群（群内都是机油互帮互助，禁止发任何与SmsForwarder使用无关的内容）

|                      TG Group                       |
|:---------------------------------------------------:|
|         ![TG Group](pic/tg.png "TG Group")          |
| [+QBZgnL_fxYM0NjE9](https://t.me/+QBZgnL_fxYM0NjE9) |

## 感谢

> [感谢所有赞助本项目的热心网友 --> 打赏名单](https://gitee.com/pp/SmsForwarder/wikis/pages?sort_id=4912193&doc_id=1821427)

> 本项目得到以下项目的支持与帮助，在此表示衷心的感谢！

+ https://github.com/xiaoyuanhost/TranspondSms (项目原型)
+ https://github.com/xuexiangjys/XUI （UI框架）
+ https://github.com/xuexiangjys/XUpdate （在线升级）
+ https://github.com/getActivity/XXPermissions (权限请求框架)
+ https://github.com/mainfunx/frpc_android (内网穿透)
+ https://github.com/gyf-dev/Cactus (保活措施)
+ https://github.com/yanzhenjie/AndServer (HttpServer)
+ https://github.com/jenly1314/Location (Location)
+ https://gitee.com/xuankaicat/kmnkt (socket通信)
+ [<img src="https://resources.jetbrains.com/storage/products/company/brand/logos/jetbrains.svg" alt="GitHub license" style="width：159px; height: 32px" width="159" height="32" />](https://jb.gg/OpenSourceSupport)  (License Certificate for JetBrains All Products Pack)

--------

## 如果您觉得本工具对您有帮助，不妨在右上角点亮一颗小星星，以示鼓励！

<p align="center">
  <a href="https://github.com/pppscn/SmsForwarder/tree/star-history">
    <img alt="Star History Chart" src="https://raw.githubusercontent.com/pppscn/SmsForwarder/refs/heads/star-history/star-history.svg" />
  </a>
</p>

--------

## LICENSE

BSD
