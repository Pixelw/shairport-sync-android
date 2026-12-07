# LX04 Plan B SELinux 启动域修复方案

日期：2026-11-12

状态（2026-11-17）：阶段 A/B/C 已完成，用户已授权七份策略/标签文件及自有入口部署。阶段 D 已完成专用域启动、管理/隔离、启停、配置、故障恢复、开机开关和卸载恢复验证；用户投放已确认声音、音量、切歌、暂停继续和显示信息正常，播放后退出通过；最终第九版投放复测无相关 AVC、有序停止/恢复通过，本固件的功能验收通过；阶段 D 的 Mi Note 3 兼容项未验证，长测及客观声学同步未验证。见[设备验收记录](PLAN_B_LX04_SELINUX_ACCEPTANCE.md)。

调查结果：[阶段 A 记录](PLAN_B_LX04_SELINUX_PHASE_A.md)。候选代码、精确写入清单、五处断言例外及验证结果：[候选审查](PLAN_B_LX04_SELINUX_CANDIDATE.md)。

## 1. 问题与现有证据

目标固件：`XiaoAiTongXue/mi_lx04/mi_lx04:8.1.0/O11019/1658088462:userdebug/test-keys`，API27、ARMv7。

2026-11-12 安装测试已完成 root ADB 预检、APK 覆盖、独立 init 文件写入和重启，但 init 无法启动管理进程。关键拒绝为：

```text
avc: denied { transition }
comm="init" path="/system/bin/sps-managerd"
scontext=u:r:init:s0 tcontext=u:r:su:s0
tclass=process permissive=0
```

现有 `android/planb/sps-manager.rc` 显式指定 `seclabel u:r:su:s0`。ADB shell 可以进入 su 域，不代表 init 也获准进入该域。现有证据只确认 transition 阶段失败，尚未证明管理进程启动后的数据访问、网络、子进程、AAudio 或服务发现权限。

测试记录：`android/outputs/planb/LX04_TEST_20261112.md`。安装日志及产物校验保存在同目录，均为不提交的本地证据。

已确认回滚结果：

- init 服务停止，新增管理程序、init rc 和 current 引用已移除。
- 系统恢复只读；SELinux 仍为 Enforcing；verifiedbootstate 为 green、veritymode 为 enforcing。本次未调用 disable-verity。
- SPS/NQPTP 未启动，App 的 Plan B 标记未启用；APK 0.3.0 和私有诊断、配置、认证数据保留。
- 当次 init 内存中仍有停止的服务定义，已删除的 rc 不会在下次开机重新加载。

另已修复 ADB 推送丢失执行位的问题；原生辅助程序在哈希校验后设置执行权限。该问题与 SELinux 域转换失败分开记录，不重复作为后者的修复方案。

## 2. 目标、架构与边界

修复后仍维持一个 root 管理进程直接监管 SPS/NQPTP，正常运行共三个常驻进程；App 通过已认证的回环接口操作，不新增常驻提权代理或 shell wrapper。

首选方案是新增专用 SELinux 域 `sps_manager`，使 init 能启动管理程序，并为管理进程及其子进程授予实际需要的权限。UID 仍为 root；本轮不据此宣称完成专用低权限 UID 或最小 capabilities 验收。

不采用以下方式作为正式修复：

- `setenforce 0`、permissive 域、通配放权或无审查地合并 audit2allow 输出。
- 让管理程序运行在 init、adbd、system_server 域，或者通过已有系统服务绕过启动约束。
- 仅添加一条 init → su 放权后即宣称完整支持。
- 每次重启由电脑启动程序来替代“免电脑自动恢复”。

本方案涉及此前尚未授权实施的 SELinux 策略与文件标签适配。**生成本文不代表授权写入策略。** 后续实施前须明确允许修改的 system/vendor 策略文件；若必须修改 boot/ramdisk、刷固件、切槽或关闭 Enforcing，则停止在当前范围内实施。

## 3. 阶段 A：只读确定实际策略加载链

先收集可复核事实，再确定落盘位置，不凭 Android 版本猜测此厂商固件的布局。

1. 枚举设备并确认型号、固件指纹、API、ABI、SELinux 状态、当前槽位、挂载和校验状态；所有 ADB 命令显式选择 serial。
2. 只读检查 `/sepolicy`、`/system/etc/selinux`、`/vendor/etc/selinux`、可用的 mapping、file_contexts、预编译策略及其摘要文件是否存在。结合本次启动的 init/SELinux 日志判断实际加载来源。
3. 如权限允许，读取当前加载的 `/sys/fs/selinux/policy` 作为策略分析输入，记录摘要和 policy version；不采集认证密钥、配对状态、Wi-Fi、媒体或其他个人数据。
4. 使用兼容该 policy version 的 libsepol/分析工具，检查 init、su、相关文件类型和服务类型的已有规则、转换、entrypoint、execute 权限。分析工具和版本锁定在项目 work 中。
5. 查明修改后启动时会采用哪个候选：单体策略、split CIL 在线编译，还是预编译策略及摘要匹配路径；同时查明 `restorecon` 实际读取的标签数据库。

产出 `android/outputs/planb/selinux-fix/` 下的环境清单、策略文件摘要、加载链说明和规则查询结果。策略原始材料及厂商二进制不提交。

### 继续条件

只有能明确证明：候选策略及标签可在允许的磁盘文件范围内持久化、重启后由实际加载链采用，并有可用恢复路径，才进入后续阶段。

- 如使用 split policy：保持平台、厂商、mapping、预编译产物和摘要一致；不能只修改一个 CIL 文件或盲删缓存后假定生效。
- 如实际加载的唯一策略位于 boot/ramdisk，或者需要超出范围的签名/镜像处理：给出调查结论并停止，不自动改走刷镜像路线。
- 若加载路径仍无法确定：不部署“猜测正确”的策略包。

## 4. 阶段 B：设计与离线验证专用域

拟定自有类型：

| 类型 | 用途 |
| --- | --- |
| `sps_manager` | 管理进程及首版 SPS/NQPTP 子进程的运行域 |
| `sps_manager_exec` | 固定系统管理程序的入口类型 |
| `sps_manager_data_file` | 本安装持久数据与普通管理文件 |
| `sps_manager_auth_file` | root 私有认证材料，单独限制读取者 |
| `sps_manager_runtime_file` | `/dev` 下私有 tmpfs IPC 对象 |
| `sps_receiver_exec` | 受管理版本中的 SPS、NQPTP、配置检查器入口 |

实际类型名先检查与设备已有策略是否冲突；冲突时统一使用 `sps_android_` 前缀，不复用语义不明的厂商类型。

采用 init 到专用域的入口转换、entrypoint 和执行权限，替代现有 `seclabel u:r:su:s0`。具体 TE/CIL 形式以加载链支持为准；新域规则与 init rc 必须作为同一个版本交付。

首版子进程继续处于 `sps_manager` 域，避免同时增加多个未经验证的执行转换；这只是 root 运行模型的域隔离，不等于完成接收器最小权限划分。禁止 App 从自己的域直接转换到管理域。

逐项验证所需访问，不按“root 应该什么都能做”增加权限：

- 管理进程：回环 TCP、随机数、线程、子进程信号与回收、必要的 `/proc` 状态查询、受管目录和有界日志。
- SPS/NQPTP：PTP UDP319/320、相关网络控制端点、mDNS、共享时钟 mmap/锁及文件生命周期。
- SPS：AAudio 实际使用的 Binder/service manager、共享内存和音频服务权限。
- 配置检查器：读取候选配置、输出验证结果；不得因配置编辑扩大到任意命令执行或任意文件写入。
- 共享系统 mdnsd：核实当前固定启动操作是否需要单独 property_service 权限；不授予通配 ctl 属性控制权，不接管其停止操作。
- 认证材料：仅 root 管理/播放进程和经明确识别的安装流程可访问，不向普通 App 放宽 root 目录权限。App 使用自己的私有副本。

离线检查候选策略能否与原策略类型、MLS 和版本兼容，确认不存在宽泛 allow、permissive、对 App 的提权入口或无关服务控制。使用可获得的源断言执行 neverallow 检查；若厂商只提供编译产物而无法完整检查源断言，必须记录验证缺口，不能称为等价于完整系统策略构建验证。

## 5. 阶段 C：安装器与管理程序调整

在原源码归属仓库修改，不在历史 LX04 工作区维护第二份实现。

### 启动、标签和运行目录

- 将独立 init 服务切换到专用域入口。避免在 system/vendor 仅升级一部分文件后留下旧 rc 与新策略混用。
- 标签规则精确匹配本安装的管理程序、版本文件、私有数据、认证目录和 tmpfs IPC，不给整个 `/data/adb` 或 `/dev` 改标签。
- `restorecon` 必须从已经安装且会在重启后生效的标签规则得到预期类型。一次性 `chcon` 不能作为持久修复。
- tmpfs IPC 每次重启重建；在 NQPTP 启动前完成目录权限和标签，再由其创建文件。核对文件创建转换；保持0700/0600、SMI11布局、单写者锁和时效检查不变。
- 配置、认证及日志采用原子替换时验证新 inode 的标签，防止 `.next` 文件覆盖后丢失认证文件专用类型。
- 保持固定操作白名单、独立管理认证、回环绑定和 Plan A/Plan B 分离。

### 安装事务和回滚

SH/BAT 使用同一设备端逻辑，并增加：

1. 固件指纹、原策略及标签文件摘要、候选版本匹配检查；不匹配则在写入前退出。
2. 备份实际将修改的策略、标签和启动文件，记录属主、模式、标签、原挂载和校验状态；不将认证材料纳入备份导出。
3. 按依赖顺序原子安装候选策略、标签、程序与 rc，写入明确的待重启阶段。
4. 重启后核验真实进程域、文件标签、管理接口和子进程，而不只检查短暂的 `init.svc=running`。
5. 失败时停止自有服务，恢复整套原策略/标签/启动文件及原挂载模式；对仍需重启生效的恢复明确标注。

恢复路径须先证明可用，尤其是修改策略后是否仍有 root ADB。若无法保证故障后可进入允许范围内的恢复路径，就不进行候选策略部署，不能仅依赖“重启后再连 ADB 还原”。

系统文件恢复不自动等于完整性恢复；不得在无法确认时自动重新启用校验。所有尚未恢复的状态列入结果，不输出“已完全回滚”。

## 6. 阶段 D：设备验收顺序

每一步单独保留结果；失败先停止扩大测试，分析与自有进程直接相关的 AVC，避免全量采集私人日志。

| 步骤 | 验收条件 |
| --- | --- |
| 启动域 | Enforcing 下 init 启动成功，实际域为 `sps_manager`，不是 su/init/adbd |
| 管理接口 | App 不调用 su 完成认证、状态读取；错误密钥和未认证请求被拒绝 |
| 监管 | SPS/NQPTP 为管理进程直接子进程，无第二个常驻 supervisor，无重复实例 |
| 启停 | 连续三轮启停；主动停止后管理接口仍在线，接收器不被重试拉起 |
| 配置 | 正常保存、冲突、错误配置、应用失败回退和原子替换标签均正确 |
| 日志与认证 | 日志轮转及脱敏可用；认证文件不可被普通 App 直接读取 |
| 网络与音频 | PTP、发现、实际投放、元数据、封面、遥控及系统音量分别验证 |
| 开机恢复 | 接收端启用且期望运行时重启自动恢复，整个过程不依赖电脑激活 |
| 关闭恢复 | 关闭开机开关，或主动停止后重启，接收器保持停止；管理进程仍在线 |
| 故障恢复 | 管理进程异常退出后由 init 恢复；不会遗留旧子进程、IPC 或重复监听 |
| 卸载回滚 | 清除自有程序/入口，并恢复策略、标签及状态；不破坏其他服务 |
| 兼容性 | Mi Note 3 的 Plan A 管理与播放未受新增适配影响 |

有声诊断遵循短时、低音量合成音原则，不读取私人媒体或麦克风。用户实际投放与客观声学同步仍单列；短时无 AVC 不代表长测或完整低权限域验收。

## 7. 交付与完成标准

预期交付：

- 当前固件的策略加载链调查和继续/停止结论。
- 可审查、可重建的专用域规则、精确标签及固件匹配清单。
- 更新后的原生/安装实现、签名 APK、SH/BAT 安装包及恢复说明。
- 本地回归、ARMv7/API27 审计、构建/lint 与设备各级验收记录；临时测试源码和程序通过后删除。

只有“专用域 + Enforcing + 免电脑重启恢复 + App 管理 + 原生播放”都提供相应设备证据，才能把该固件的 Plan B 标记为支持。无法在授权范围内持久化策略或保证恢复时，应交付明确的阻塞结论，而不是继续放宽系统权限。

## 8. 参考资料与使用限制

- [AOSP：Write SELinux policy](https://source.android.com/docs/security/features/selinux/device-policy)：init 服务独立域、入口和规则设计。
- [AOSP：Build SELinux policy](https://source.android.com/docs/security/features/selinux/build)：策略构建、分区及预编译策略关系。
- [AOSP：Policy compatibility](https://source.android.com/docs/security/features/selinux/compatibility)：平台/厂商类型与兼容关系。

上述文档作为原理参考，部分内容面向较新 Android。实际修改必须以 LX04 的 Android 8.1 厂商实现及阶段 A 的加载证据为准，不能直接套用新版本目录、宏或策略工具参数。
