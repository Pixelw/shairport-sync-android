# Plan B：LX04 电脑安装与 App 管理

版本：0.3.0，LX04 专用域候选（2026-11-17）。

当前候选已在目标 LX04 固件部署，Enforcing 下通过专用域启动、App 认证管理、启停、配置回退、故障恢复、开机开关和卸载恢复测试；用户已确认实际声音、音量、切歌、暂停继续和显示信息正常，播放后停止恢复也通过；第九版播放复测后无相关 AVC，有序停止/恢复通过。此固件的 Plan B 功能适配通过验收；长测、客观声学同步和其他设备兼容不在该结论内。具体文件范围和五处断言例外见 [SELinux 候选审查](PLAN_B_LX04_SELINUX_CANDIDATE.md)，逐项结果见[设备验收记录](PLAN_B_LX04_SELINUX_ACCEPTANCE.md)。

2026-11-12 的旧版本因 `init → su` transition 被拒而失败；当前候选已改为 init 根据自有入口标签进入 `sps_manager`，旧版本结论不适用于新候选。ADB 推送执行位、策略重启后重新 remount，以及空闲元数据线程退出的问题均已修复并复测。

## 运行方式

Plan A 保留 Magisk su 后端。Plan B 正常运行时仅有一个管理进程 sps-managerd 和两个直接子进程 SPS/NQPTP；没有常驻 shell supervisor。App 无需 su，通过独立密钥认证的回环 TCP 19722 请求启停、配置、名称、日志和开机开关。SPS 的播放桥接使用独立密钥和原有 19720/19721 协议。

当前候选仅面向本次指纹锁定的 LX04、API27、ARMv7 和 root ADB，其他固件必须重新调查与验证。新候选由 init 通过入口标签进入 `sps_manager` 专用域，保持 Enforcing。安装流程的 root ADB/su 仅对自有执行类型获得窄更新例外；管理域不加入 App 属性。恢复方式由用户指定为重新刷机，安装脚本本身不刷写、不切槽、不关闭校验或 Enforcing。

## 首次安装

1. 解压整个 ZIP，保留 payload 目录。电脑安装官方 [Android platform-tools](https://developer.android.com/tools/releases/platform-tools)，放到脚本旁的 platform-tools，或配置 ADB / ANDROID_HOME / ANDROID_SDK_ROOT / PATH。
2. 连接已授权的 root ADB 设备。单设备可直接运行：

```sh
# macOS/Linux
sh ./install.sh
# 多设备或网络连接
sh ./install.sh --serial SERIAL install
sh ./install.sh --connect HOST:5555 install
```

Windows 双击 install.bat 或在命令提示符执行：

```bat
install.bat
install.bat --serial SERIAL install
install.bat --connect HOST:5555 install
```

新候选先校验固件指纹、原策略/标签/只读输入的摘要，随后覆盖 APK、准备 App 私有认证材料，并成套安装策略及独立 init 服务。第一次重启加载策略，电脑安装器随后使用持久标签数据库恢复并核验标签，启用安装门控；第二次重启验证自动恢复。后续正常开机不需要电脑激活。若 system/vendor 无法正常 remount 为可写，脚本恢复已记录的挂载模式并停止。部署前须确认本次策略文件写入授权与用户自行重新刷机恢复的准备；脚本不会把 root ADB 当作早期启动失败时的恢复保证。

首次安装默认运行接收端并允许开机恢复；重复安装保留配置、开关及期望运行状态。拒绝接管同目录的 Plan A 或覆盖无本安装凭据的同名系统入口。旧调查部署不自动迁移。

## 使用命令

下列命令均支持前置 --serial 或 --connect；Windows 将 sh ./install.sh 换成 install.bat：

```sh
sh ./install.sh status
sh ./install.sh start
sh ./install.sh stop
sh ./install.sh restart
sh ./install.sh logs supervisor
sh ./install.sh logs sps
sh ./install.sh config-pull ./shairport-sync.conf
sh ./install.sh config-push ./shairport-sync.conf current no
# yes 表示运行中保存后应用；失败回退。SHA256 可替代 current 做版本冲突校验。
sh ./install.sh config-push ./shairport-sync.conf EXPECTED_SHA256 yes
sh ./install.sh repair
sh ./install.sh rollback
sh ./install.sh uninstall
sh ./install.sh uninstall --clear-config --clear-logs --clear-auth
```

配置下载仅成功时替换目标文件。上传提供显式 SHA256 时检查该版本；current 表示以上传时读取到的当前版本为基准，不知道用户本地文件的历史版本。

App 中“检测 Plan B 管理连接”无需 root 授权。停止 SPS/NQPTP 后管理进程仍保持在线。开机开关只控制接收端，管理进程始终由 init 启动。新一轮设备启动与同次启动内管理进程恢复通过 boot_id 区分。

清除 App 数据后执行 repair，在设备内重新配对。安装、更新管理进程、更新原生组件和完整卸载均使用电脑脚本。卸载 APK 前先卸载原生服务。

## 状态、恢复与文件

- root 数据：/data/adb/shairport-sync-android；目录0700、认证0600。
- 易失 IPC：/dev/shairport-sync-android-ipc，沿用原 SMI11/tmpfs、属主和文件锁检查。
- 自有启动文件：/system/etc/init/sps-manager.rc、/system/bin/sps-managerd。
- 安装阶段、原挂载模式、校验属性与槽位记录在 state/ 下。备份包括实际修改的策略、标签数据库和自有启动入口，记录属主、模式、上下文与摘要；不导出认证材料。
- `backup/selinux-original` 保存首次系统策略基线，`backup/selinux-transaction` 保存本次事务前的整套策略；不完整备份不能用于恢复。当前候选仅允许原固件基线或内容完全匹配的已归属候选，其他策略版本需要先完成恢复，再构建新的固件匹配包。
- `persist.sps_android.ready` 由安装流程控制；管理域不能修改它。`sys.sps_android.mdns_start` 只触发 init 中的固定 `start mdnsd`，不授予管理域 ctl 属性或停止 mdnsd 的能力。
- 管理协议 SPM1：32位 magic 0x53504d31、32位网络序长度、UTF-8 JSON；上限512KiB，每连接一个请求。先完成独立管理密钥的 MS 双随机 HMAC-SHA256 认证；请求 id 必须匹配响应。最多四个并发连接，冲突操作返回 busy。
- 配置候选上限256KiB，语义验证复用原生 config-check；事务中断时恢复备份配置。外部 include 和环境变量不支持。Plan B 仅接受 config-check 中列出的播放、音量、时序、会话和诊断数据项；命令钩子、自定义文件输出及未知配置项会被拒绝，避免通过配置绕过固定操作边界。支持 `general.audio_backend_latency_offset_in_seconds`，值为浮点秒数（例如 `-0.033` 表示 -33 ms）；字符串和整数形式会被拒绝。Plan A 的原配置范围不受此限制影响。
- 每组件日志最多256KiB，保留一份轮转；管理进程接收子进程管道，不让子进程继续写入旧轮转文件。导出仅保留生命周期和错误行，过滤认证/配对/媒体关键词并遮盖引号内容。未知格式可能被省略，不能把“无导出行”当作“无错误”。

安装失败会关闭启动门控，并尝试恢复本次整套系统文件。若 ADB 没有重新连上、系统仍只读或服务无法有序停止，自动恢复可能无法完成，脚本明确报错并保留阶段凭据；重新连接后执行 rollback。恢复磁盘策略后必须重启才能恢复内核已加载策略；卸载也明确要求重启。不会自动重新启用启动校验，因为恢复文件不等于已经确认系统整体完整。失败后尚未完成的修复不得标记为成功安装。

## 验证边界

电脑上的管理协议和监管测试使用 POSIX 兼容层及合成接收器，配置检查使用同一 libconfig 源码。它不证明 Android API27 运行、实际 SMI11 并发、新专用域的 init 转换、SELinux、音频或声学同步。Windows BAT 仅有静态/模拟检查，未经实际 Windows 运行时不能标记实测通过。

用户验收顺序：安装脚本完成 → App 管理连接 → 连续启停 → 配置与名称 → 日志 → 重启恢复 → 关闭开机/主动停止后重启 → 播放、封面、控制、系统音量 → 卸载。

## 从源码构建

```sh
# 项目根目录；先按 android/README.md 准备已锁定的依赖及 NDK r27d。
python3 android/scripts/build.py --offline
python3 android/scripts/build_planb.py
# 策略材料和主机工具的准备及构建命令见 SELinux 候选审查记录。
cd android
./gradlew assembleRelease lintRelease --no-daemon
```

用部署证书签名 APK 后，在项目根目录运行：

```sh
python3 android/scripts/package_planb.py --selinux android/outputs/planb/selinux-fix/candidate --apk /absolute/path/to/signed.apk
```

自有管理代码采用 MIT；静态链接的第三方组件沿用各自许可证，见 NOTICE.md 和 licenses。source 包含管理进程源码、构建入口及可重新链接的对象文件；依赖源码和版本见仓库 android/dependencies.lock.json 与原生构建说明。项目源仓库为 https://github.com/Pixelw/shairport-sync-android ，当前任务新增实现以安装包 source 中的源文件为准。

## HomeVision 宿主

打包时向 package_planb.py 提供签名后的 HomeVision Release APK 和 --homevision。该选项生成独立的 HomeVision-PlanB-armv7-api27.zip，设备脚本固定使用 tech.pixelw.homevision 的私有目录和接收组件。独立版仍使用默认参数。禁止混用两个包的安装器。已有不同宿主时先使用原宿主卸载流程并完成重启，再全新安装，不迁移原配置。两个应用共存时都需升级到支持停用广播的版本。此前的设备验收记录仅适用于独立版。
