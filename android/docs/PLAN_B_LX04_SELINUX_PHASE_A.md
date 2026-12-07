# LX04 Plan B SELinux：阶段 A 调查记录

日期：2026-11-12。状态：**只读调查及原策略离线核验已完成；后续已补齐厂商 init 静态加载链证据。用户指定重新刷机为故障恢复方式，具体文件写入待授权。**

2026-11-17 补充：用户已授权清单部署，当前设备结果见[设备验收记录](PLAN_B_LX04_SELINUX_ACCEPTANCE.md)。下文保留阶段 A 当时的只读范围与授权状态。

2026-11-13 更新：加载链证据、候选范围和离线验证见 [候选审查](PLAN_B_LX04_SELINUX_CANDIDATE.md)。下文早期调查的缺口以该更新为准。

## 实测环境

- serial：`192.168.5.101:5555`，LX04，API27，`armeabi-v7a`。
- 指纹：`XiaoAiTongXue/mi_lx04/mi_lx04:8.1.0/O11019/1658088462:userdebug/test-keys`。
- ADB shell 为 UID0、`u:r:su:s0`；adbd 实际也在 su 域。
- Enforcing；当前槽位 `_a`；verifiedbootstate=`green`、veritymode=`enforcing`，均为属性实测，未据此宣称镜像完整性已校验。
- `/dev/root` 挂载 `/` 为只读；`vendor_a` 挂载 `/vendor` 为可写，这是调查开始时已有状态。未修改挂载。
- `/sepolicy` 不存在。平台 CIL、vendor CIL、mapping 26.0/27.0 及 vendor 预编译策略均存在；vendor 指定 mapping 为 27.0。
- 内核支持版本及加载策略版本均为 30；MLS 开启。

## 加载链证据与边界

两份平台匹配标识内容均为 `a78fcb140a922efbfed6c94aaacf6ee2aa22117a92b97c0006ccdb3fbeeae8bd`。
AOSP Android 8.1 init 在两标识匹配时优先加载 `/vendor/etc/selinux/precompiled_sepolicy`；不匹配时编译平台 CIL + 指定 mapping + vendor CIL。

本机三个策略经过同一 libsepol 3.8.1 转为规范化 CIL 后完全一致：

1. `/sys/fs/selinux/policy` 当前加载策略；
2. `/vendor/etc/selinux/precompiled_sepolicy`；
3. 由原始平台 CIL、27.0 mapping、vendor CIL 以 `-M true -G -c 30` 重建的策略。

三者规范化 SHA256：`53f2322b4d29b83c6faef7dccd7c84236398d3cfec476ca9e17b466de53ff1f0`。
加载策略与磁盘预编译原始字节 SHA256 不同，不能直接按原始摘要判为策略变更；上述规范化比较包含类型、规则、约束及上下文等转换器可表示的信息。

**结论：已证实当前加载策略与磁盘候选在该规范化表示下相同；结合摘要匹配，强烈支持预编译加载路径。**
本次可用 dmesg/logcat 中未保留加载日志；早期调查尚未核对厂商 init，后续已通过二进制静态分析补齐实际选择逻辑，见候选审查。静态分析仍不能冒充本次启动的打开系统调用观察。CIL 在线编译和预编译路径均可能得到同一策略。该缺口现已通过厂商二进制分支与调用核对补齐。

`restorecon -n` 的系统调用跟踪直接观察到读取：

- `/system/etc/selinux/plat_file_contexts`
- `/vendor/etc/selinux/nonplat_file_contexts`

因此持久标签应更新实际标签数据库；跟踪只涉及这两个公开系统路径，无文件标签写入。

## 原策略权限核验

使用 libsepol 对当前加载策略计算访问决定：

| 查询 | 结果 |
| --- | --- |
| init → su，process transition | 拒绝，TE rule |
| shell → su，process transition | 允许 |
| adbd → su，process dyntransition | 允许 |
| init → adbd，process transition | 允许 |
| su → system_file，file execute | 允许 |
| su → system_file，file entrypoint | 拒绝，TE rule |

这与原 init 启动失败一致，不能把 root ADB 可用视为 init 能进入 su 的依据。
六个拟用自有类型在加载策略中均不存在，暂未发现命名冲突。

## 离线工具与验证

主机本地构建 upstream libsepol/secilc 3.8.1，以 policy version 30 输出。版本、下载包及执行程序摘要保存在 `tool-lock.json`；AOSP 参考源摘要在 `source-lock.json`。工具位于 `android/work/selinux-fix/`，未安装到设备或系统目录。

原始 CIL 重建时**启用了 neverallow 检查**（未传 `-N`），编译退出 0。此结果覆盖所获取 CIL 内的断言；不等价于厂商完整源码构建、兼容测试或新域验证。

主要证据位于 `android/outputs/planb/selinux-fix/`：
`manifest.json`、`environment.txt`、`policy-inventory.txt`、`normalized-comparison.json`、`baseline-build.txt`、`access-queries.txt`、`restorecon-file-access.txt`、`recovery-details.txt`。
原策略、厂商文件和重建产物都在 Git 排除目录，未提交。

## 候选后续修改范围（尚未授权具体写入）

优先评估成套更新 vendor CIL、预编译策略与 vendor 标签文件：

- `/vendor/etc/selinux/nonplat_sepolicy.cil`
- `/vendor/etc/selinux/precompiled_sepolicy`
- `/vendor/etc/selinux/nonplat_file_contexts`

平台 CIL/mapping 保持当前版本时，平台匹配标识应由实际构建输入核验并保持一致；具体包仍需阶段 B 输出及厂商加载链确认，不能仅凭本记录部署。
启动入口涉及 `/system/bin/sps-managerd`、`/system/etc/init/sps-manager.rc`，以及本安装目录内精确匹配的持久数据、认证、版本文件和 `/dev/shairport-sync-android-ipc` 标签。

## 继续条件与恢复缺口

当前 root ADB 属于**成功加载策略并启动系统后的恢复入口**。启动 rc 显示 adbd 依赖 system 程序、SELinux 域及属性触发，不能保证在候选策略导致早期加载失败时仍可进入。
只读检查未发现独立 recovery 分区入口；这不证明设备没有任何恢复方式。未尝试切槽、进入 recovery、刷写、改 boot/ramdisk 或关闭校验/Enforcing。

执行计划阶段 A/C 要求部署前证明独立恢复路径。用户后续明确指定“直接重新刷机”为独立恢复方式；本次不代为刷机。已产出七份策略文件的精确候选清单；**具体系统写入仍待用户确认**。

## 本次设备影响

仅执行读取、策略导出、只读 `restorecon -n` 跟踪。未写入策略、未重载策略、未 remount、未安装 APK、未启动 SPS/NQPTP、未重启。结束时 Enforcing，`init.svc.sps_manager=stopped`；未读取认证、配对、Wi-Fi、媒体或个人数据。

## 原理参考

- [AOSP Android 8.1 init.cpp](https://android.googlesource.com/platform/system/core/+/android-8.1.0_r1/init/init.cpp)：split/预编译选择逻辑及失败路径。
- [AOSP Android 8.1 android_platform.c](https://android.googlesource.com/platform/external/selinux/+/android-8.1.0_r1/libselinux/src/android/android_platform.c)：file_contexts 选择逻辑；本机已用只读系统调用跟踪核实。
