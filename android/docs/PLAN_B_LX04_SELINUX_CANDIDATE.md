# LX04 SELinux 候选审查与部署范围

更新：2026-11-17。状态：**阶段 A 调查完成；阶段 B/C 离线候选已生成，用户已明确授权该清单部署、重启和验收；阶段 D 的 LX04 本机功能验收通过，跨设备兼容项未验证。**

## 交付与边界

- 专用运行域 `sps_manager`；管理进程及 SPS/NQPTP 使用 UID0。不是最小 UID/capabilities 验收。
- 自有规则与标签：`android/planb/selinux/`。
- 可重建入口：`android/scripts/build_planb_selinux.py`。
- 原生管理与共享设备端事务：`android/planb/sps-managerd.c`、`device-install.sh`、`selinux-device.sh`；SH/BAT 共同调用设备端逻辑。
- 本地候选包：`android/outputs/planb/Shairport-Sync-Android-0.3.0-PlanB-SELinux-candidate-armv7-api27.zip`。
- 策略摘要、构建日志、主机模拟结果、签名校验和反编译证据在 `android/outputs/planb/selinux-fix/`；原策略和厂商二进制均未提交。

候选已完成此固件的本机功能验收：专用域启动、隔离与管理、启停/配置、故障恢复、开机开关、卸载恢复、实际投放与显示控制均有证据。最终第九版投放后及有序停止/恢复后无相关 AVC，见[设备验收记录](PLAN_B_LX04_SELINUX_ACCEPTANCE.md)。该结论不覆盖长测、客观声学同步或其他固件；Mi Note 3 Plan A 兼容项未验证，Windows BAT 未在 Windows 实机执行。

## 加载链已补齐厂商二进制证据

厂商 `/init` SHA256：`48fcc902afe4060ac75159d36c4ea4c5c93f7f5736776032c90d140213db17b6`。
其内嵌 `.gnu_debugdata` 标识 `android::init::selinux_initialize(bool)` 位于 Thumb `0x11934`，长度 4508。
REA/Hopper 交叉引用与反编译定位到预编译分支；LLVM 指令与内嵌符号进一步核对：

- `0x11976–0x11984` 检查平台 CIL 是否可读。
- `0x11986–0x1199c` 检查 `/vendor/etc/selinux/precompiled_sepolicy` 是否可读。
- `0x119a4–0x119ce` 通过 `read_first_line` 读取两份平台匹配摘要。
- `0x119d0–0x11a20`、`0x120ac–0x120c8` 比较非空摘要，并在相等时选定预编译路径。
- `0x11af2` 调用 `__open_2`，`0x11b0c` 调用 `selinux_android_load_policy_from_fd`。
- 不匹配或文件不能打开时进入 split CIL 编译分支；本候选同时维护 CIL、预编译策略与组合摘要的一致性。

REA Evidence：搜索 `ev_3f3612c317e7f7f598749a1c2232c1707666f7bfb3c6c91e3b40302645377540`，交叉引用 `ev_c1617308bddba616af31814d4e8dc9bd677ca0eecc5a999aa73336b0014d4aa2`，反编译 `ev_a38c329d0fd9203261fab8305393d895a5f04cf9f46b775224ad33d68a132922`。
反编译包含部分失真的表达式，分支判断以真实指令及内嵌符号为准；静态分析不冒充本次启动的文件打开跟踪。
结合阶段 A 的实测文件、摘要及加载策略规范化比较，已确定本固件的可持久化加载机制。`restorecon -n` 的实际系统调用跟踪也已确认读取 system/vendor 两份 file_contexts。

## 需要明确允许写入的七份系统策略文件

| 路径 | 用途 |
| --- | --- |
| `/system/etc/selinux/plat_sepolicy.cil` | 平台 CIL：三处自有执行类型断言例外 |
| `/system/etc/selinux/plat_and_mapping_sepolicy.cil.sha256` | 新平台 CIL 与原 mapping 27.0 的组合摘要 |
| `/vendor/etc/selinux/nonplat_sepolicy.cil` | vendor CIL：两处对应例外及自有类型/规则 |
| `/vendor/etc/selinux/nonplat_file_contexts` | 本安装路径的持久文件标签 |
| `/vendor/etc/selinux/nonplat_property_contexts` | 固定 mDNS 请求及安装门控属性类型 |
| `/vendor/etc/selinux/precompiled_sepolicy` | 由同套 CIL/mapping 编译的 version 30 策略 |
| `/vendor/etc/selinux/precompiled_sepolicy.plat_and_mapping.sha256` | 与平台一致的匹配摘要 |

另外安装本项目 `/system/bin/sps-managerd`、`/system/etc/init/sps-manager.rc`，以及既定 `/data/adb/shairport-sync-android` 数据、版本、备份与 `/dev/shairport-sync-android-ipc`；覆盖相同包名 APK，并设置安装门控属性 `persist.sps_android.ready`。重标记只覆盖自有路径。

不需要改 boot/ramdisk、刷固件、切槽或关闭 Enforcing/verity；正常 remount 失败时停止并恢复已记录挂载模式。

## 五处断言的窄例外，需要纳入本次审查

原策略把 su 也列为 `appdomain`，并禁止它写入或重标记 `exec_type`。仅新增运行域可以通过原断言，但无法支持程序升级和卸载。

候选修改平台三处、vendor 两处文件类 neverallow 的目标集合：原有执行类型继续由原断言保护，本项目新增的 `sps_manager_exec`、`sps_receiver_exec` 改由新断言保护。新断言只排除 root ADB/su 安装域和原 recovery 域，管理域与普通 App 仍不能写入这些入口。新增 allow 精确限定到 su 与两个自有执行类型。

实际差异见 `candidate/assertion-review.diff`；没有使用 `-N` 关闭检查。新的认证材料断言明确排除 su 安装流程，普通 App 包括 shell 仍受禁止。遍历编译策略中的 domain，认证文件读者为 `init`（原系统 file_type 继承权限）、`sps_manager` 和 `su`；未向普通 App 放宽文件 DAC。

候选与原加载策略的规范化比较：**23,744 条不涉及自有名称的原规则相同，原类型间规则增删为零，既有属性的原成员集合变化为零**。这证明本次输出未改变既有类型之间的这些规则/属性关系，不等价于完整系统兼容性验收。

## 安装与恢复顺序

1. 在覆盖 APK、remount 和系统写入前核对固件、原策略、标签与只读输入摘要；拒绝混合、未知或未归属策略。
2. 保存整套策略及 startup 文件的属主、模式、标签、摘要、原挂载状态和校验/槽位属性；不导出认证材料。保留首次基线和本次事务快照。
3. 关闭安装门控，并让 App 固定使用 Plan B；成套发布 CIL、预编译策略、标签数据库及摘要，安装自有管理程序/rc。
4. 第一次重启加载新策略。安装器通过持久数据库执行 restorecon，检查管理入口、认证、接收器入口及 tmpfs 标签，并检查普通/认证目录中新 inode 的标签，然后启用入口。
5. 第二次重启验证自动启动；检查管理进程实际域、init 父子关系、子进程域与父进程，再验证管理认证。成功后恢复原挂载模式。
6. 失败时关闭门控、停止自有服务，校验整套备份后恢复磁盘文件及原挂载。**内核已加载策略需要再重启才能恢复**；脚本明确保留这个边界。卸载恢复首次策略基线，也要求重启。

用户明确指定“直接重新刷机”为系统无法启动/ADB 不可用时的恢复方式。本次记录该用户提供的恢复途径，不将其写成代理已执行过的刷机验证，也不授权代理自动刷机。后续若该路径需要用户现场操作，由用户处理；用户已明确同意上述文件范围、两次重启及后续设备验收。

## 已完成的本地验证

- libsepol/secilc 3.8.1，MLS、policy version 30：原策略重建一致，候选编译通过，neverallow 开启。
- 46 项有效访问决定通过：init 域转换、App 转换拒绝、root 安装例外、执行入口只读、认证隔离、固定 mDNS 属性、ctl/安装门控拒绝、tmpfs 创建及 mmap、netd 回调、DNS proxy，以及 servicemanager 查询新域进程上下文、系统音频 Binder 对象传递和 mDNS 错误码回传 socket 权限；同时拒绝无关反向 Binder call 和认证文件读取。
- 原有规则/属性成员集合比较通过，见 `candidate/original-policy-delta.json`。
- 10 个主机事务场景通过：错误固件、替换中断、拒绝混合状态、完整恢复、候选归属检查及卸载基线恢复。主机上下文/Android 系统命令采用模拟，不能据此宣称真实标签或设备恢复验收。
- ARMv7/API27 PIE 构建及动态导入审计通过；Gradle `assembleRelease lintRelease --no-daemon` 通过。
- 原生版本更新为 `1.0.0-678c00071696ebff-armeabi-v7a`，重建并签名 0.3.0 APK；公开证书摘要与原 APK 一致，apksigner 校验通过，见 `device-20261113/apk-signature-06.txt`。签名工具正常使用已有 debug keystore，未读取或导出私钥内容。
- SH 语法、Python 编译与候选包内容校验通过；本次临时测试源码通过后删除，保留结果 JSON。

## 重建命令

在仓库根目录执行；阶段 A 原始材料和主机分析工具位于 Git 排除目录：

```sh
python3 android/scripts/build_planb_selinux.py \
  --raw android/outputs/planb/selinux-fix/raw \
  --secilc android/work/selinux-fix/secilc \
  --policy-to-cil android/work/selinux-fix/policy-to-cil \
  --check-access android/work/selinux-fix/sepol-check-access
ANDROID_NDK_ROOT=/absolute/path/to/ndk/27.3.13750724 python3 android/scripts/build_planb.py
python3 android/scripts/package_planb.py \
  --apk android/outputs/planb/Shairport-Sync-Android-0.3.0.apk \
  --selinux android/outputs/planb/selinux-fix/candidate
```

构建输入和工具的完整性记录见 `lx04-firmware.json`、`tool-lock.json`；不使用旧 LX04 工作区产物。
