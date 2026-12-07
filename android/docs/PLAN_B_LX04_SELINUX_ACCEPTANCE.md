# LX04 Plan B 专用域设备验收

更新：2026-11-17。状态：**LX04 此固件的 Plan B 专用域功能验收通过。最终第九版投放复测正常，播放后无相关 AVC，有序停止/恢复通过。跨设备兼容、长时间监测和客观声学同步未验证，不标记整份阶段 D 所有项目完成。**

目标为 LX04 / API27 / armeabi-v7a，固件指纹为 `XiaoAiTongXue/mi_lx04/mi_lx04:8.1.0/O11019/1658088462:userdebug/test-keys`。用户已明确授权候选清单、重启和后续验收；系统无法启动时由用户重新刷机恢复。本次未刷机、切槽、关闭 Enforcing 或启动校验。

## 实施与修复

- 成套安装清单中的七份 system/vendor 策略、标签及摘要文件，安装自有 `sps-managerd` 与 init rc。init 通过入口标签进入 `sps_manager`，三个常驻进程仍为 UID0，不宣称最小 UID/capabilities。
- 设备端不再依赖固件缺少的 awk；策略首次重启后重新 remount 才进行激活，失败恢复完整策略集合。正常 remount 失败时不自动关闭 verity。
- 补齐实际 AVC 证明需要的 fwmarkd、netd 回调、DNS proxy 和 servicemanager 查询新域进程上下文权限；管理域只可发送固定 mDNS 启动属性，不能控制任意服务。
- 修复 `metadata/hub.c` 的工作线程缺少 `lx_worker_ready()`：空闲停止时原实现等待线程启动，导致无法 join。生产函数主机回归覆盖 102 次启动、排空和清理，设备启停复测通过。
- 配置检查器拒绝 RTSP 使用管理/桥接保留端口 19720–19722，避免占用自身接口；配置应用失败后恢复原配置和运行状态。
- 2026-11-17 的另一次停止阻塞发生在 `AAudioStreamBuilder_openStream` 等待 AudioFlinger。安全回溯及 AVC 显示 servicemanager 无法查询新域进程上下文；候选新增反向 dir search、file read/open、process getattr。新策略部署、空闲启停和用户投放后的有序退出均通过。

安装原生版本为 `1.0.0-678c00071696ebff-armeabi-v7a`，APK 为签名 0.3.0。新策略仅覆盖自有域相关关系；23,744 条原类型间规则保持不变，既有属性的原成员集合变化为零，neverallow 开启，46 项访问决定通过。自有执行类型的五处断言例外与文件范围见[候选审查](PLAN_B_LX04_SELINUX_CANDIDATE.md)。

两轮投放均获用户确认功能正常，播放后退出也通过。第八版策略审计继续出现 `sps_manager → system_server:binder transfer` 与 `mdnsd → sps_manager:fd use`。第九版候选补充前者，并为 mDNS 回传 socket 允许 fd use 和 unix_stream_socket read/write。编入项目的 `dnssd_clientstub.c`（967、1046–1102 行）明确通过 SCM_RIGHTS 传送 socketpair 的错误码回传端；`uds_daemon.c` 对应接收描述符并发送状态码，这说明只放 fd use 仍不足以完成这条 IPC。没有授予 mdnsd 认证文件读取权限，未增加服务发现或 system_server 反向 call。厂商 Binder 的确切方法仍未定位，不将其描述为已证明属于某一具体接口。第九版投放后已无上述拒绝，用户确认仍正常。

Android 8.1 的公开实现也提供了 Binder call/transfer 的依据：[AAudio AudioStream](https://android.googlesource.com/platform/frameworks/av/+/android-8.1.0_r1/media/libaaudio/src/core/AudioStream.cpp) 使用 MyPlayerBase 向 AudioManager 注册；[PlayerBase](https://android.googlesource.com/platform/frameworks/av/+/android-8.1.0_r1/media/libaudioclient/PlayerBase.cpp) 发现 audio 服务，并在 trackPlayer 中传入自身 Binder 对象。这与本次播放线程 call/transfer AVC 一致，属于公开源码支持的推断，未声称已跟踪厂商具体事务。系统主动下发 IPlayer 回调的场景仍需另行验证，本候选未扩大反向 call 权限。

## 逐项证据

本地证据位于 Git 排除的 `android/outputs/planb/selinux-fix/`。这里只记录验证结果，不提交原策略、厂商程序、配对或认证材料。

| 项目 | 结果与证据 |
| --- | --- |
| 启动与监管 | install-09 两次重启成功；manager 的父进程为 init，SPS/NQPTP 为其直接子进程，均为 `u:r:sps_manager:s0`，无重复实例。`device-20261117/install-09.log`、`recovery-tests.json` |
| App 管理 | 普通 untrusted App 身份通过回环 19722 认证连接；受控 strace 窗口未出现 execve/su。IPv4-mapped IPv6 地址同样有效。`device-20261113/app-management-trace.txt`、`device-20261117/app-management-validation.json` |
| 非授权隔离 | 临时普通 App 实际 UID10046 无法打开 manager/bridge 认证文件，错误证明和未认证停止请求均被拒绝，服务继续运行。测试 APK 已卸载，临时源码、程序和签名材料已删除。`device-20261117/untrusted-app-probe.json` |
| 启停与配置 | 连续三轮启停、原样保存、过期摘要冲突、语法错误、保留端口拒绝及运行时应用失败回退通过；主配置原摘要保持不变。`device-20261113/management-tests.json` |
| 标签与日志 | 安装时验证持久 restorecon 和原子新 inode 标签；写入 256KiB 合成日志后轮转成功，新旧文件均为 `sps_manager_data_file`。原日志只在设备内暂存并恢复，临时副本已删除。`device-20261117/recovery-tests.json` |
| 故障恢复 | 确认专用域、父进程和精确 PID 后，仅 SIGKILL manager；init 恢复管理进程和两个子进程，旧 PID 全部消失，无重复实例。当前启动关闭开机开关也不阻断同次开机的崩溃恢复。`recovery-tests.json` |
| 开机开关 | 关闭开机启动后重启：管理在线、接收器停止；重新开启并启动后重启：自动恢复三个进程，无电脑激活。`recovery-tests.json` |
| 失败恢复与卸载 | 安装早期失败恢复整套原磁盘策略，重启确认加载原策略；完整卸载后重启再次确认原策略、无自有原生进程。之后重新安装候选继续验收。`device-20261113/rollback-02-after-reboot.json`、`uninstall-03-after-reboot.json` |
| 网络与音频 | 用户用 iPhone/iPad 投放提供的合成测试音，确认有声音、音量/切歌/暂停继续正常、显示信息正常；播放后停止两子进程均 exit0，重新启动通过。实际音频链路和控制已提供功能证据；未独立采样 PTP 精度或 XRUN 计数。`device-20261117/playback-user-acceptance.json`、`playback-08-user-acceptance.json`、`playback-09-final-acceptance.json` |
| Plan A 兼容性 | 未连接 Mi Note 3，无法提供本轮 Plan A 管理与播放设备证据 |

开机测试的 ADB reboot/connect 曾超过主机短超时；设备随后正常完成重启并重新连接，已按实际状态验证，未把主机超时记成设备验收通过或应用崩溃。

## 构建、当前状态与剩余边界

ARMv7/API27 PIE 构建与导入审计、Gradle release/lint、APK 签名校验、SH 语法和主机安装事务回归已通过。Windows BAT 未在 Windows 实机运行，模拟检查不能替代该项。策略原关系不变不能代替系统完整兼容性测试。

2026-11-17 最后一次开机检查：Enforcing、green/enforcing，根目录和 vendor 均只读；最终策略已加载并与候选规范化 SHA256 `d0aead767f98f480a7b7276ab5ed20423e67bbe7616d408b815cdcf5856fd86a` 一致；最终用户投放后及有序停止/恢复后，当前启动的相关 AVC 均为空，见 `device-20261117/playback-09-final-acceptance.json`。管理在线，boot=on、desired=running，SPS/NQPTP 运行。主配置与 applied 摘要均为 `8a4966e25b7f67c70079967a7ce1046b9e331ee690d1cf68672b6d812d8e496f`。

尚未完成跨设备兼容、长时间监测、独立 PTP/XRUN 指标采样及客观声学同步。11 月13日至17日曾保留运行状态，但没有连续采样，不能据此声称四天长测通过。用户此前针对其他部署的听测结果不自动移作本专用域候选验收。


## 交付与清理

本固件已提供“专用域 + Enforcing + 免电脑重启恢复 + App 管理 + 实际播放”的对应证据，可作为指纹锁定的 Plan B 功能适配候选使用。原生程序和策略继续保留在设备，boot=on、desired=running；保留配置、认证和持久恢复备份。不宣称最低 UID/capabilities 或通用固件兼容。

临时 HTTP 测试音服务已关闭，临时服务脚本、非授权探针 APK/源码/程序、管理回归脚本及设备安装暂存目录已清理；合成测试素材和验收结果作为本地产物保留。未读取或导出认证、配对、Wi-Fi 或私人媒体内容；没有调整用户投放选择的音量。最终包位于 `android/outputs/planb/Shairport-Sync-Android-0.3.0-PlanB-SELinux-candidate-armv7-api27.zip`。


## 2026-11-17 配置调整：-33 ms

用户要求将 `general.audio_backend_latency_offset_in_seconds` 设为 `-0.033`。最初保存被 Plan B 配置白名单拒绝，原配置未改变；已补齐该合法数据项，并要求浮点秒值，避免上游静默忽略字符串/整数。ARMv7/API27 检查器审计通过，设备上合法浮点通过、字符串/整数及命令钩子拒绝均符合预期。

检查器随内容摘要版本 `1.0.0-08e6c785d2062b9d-armeabi-v7a` 部署；旧版本保留，用原子引用切换后经认证管理接口保存并应用配置。未改系统策略或重启设备。SPS/NQPTP 重新启动正常，integrity=ok，配置和 applied 摘要均为 `80b30dc985589cdc8cfe52feb7fe5309140e6c481c8f9302b3038a0b6762c8d8`。其余配置和名称保持原样，boot=on。对应 APK/安装包同步更新，临时测试配置和脚本已删除。证据见 `device-20261117/latency-offset-minus33ms.json`。本次没有新增听测或声学同步结论。
