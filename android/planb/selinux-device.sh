#!/system/bin/sh
# SPDX-License-Identifier: MIT
# 由 device-install.sh 引入：只修改清单中的七个固定文件，不读取认证内容。
# 限定能够持久化修改的系统策略路径。
policy_path_allowed() {
  case "$1" in
    /system/etc/selinux/plat_sepolicy.cil|/system/etc/selinux/plat_and_mapping_sepolicy.cil.sha256|/vendor/etc/selinux/nonplat_sepolicy.cil|/vendor/etc/selinux/nonplat_file_contexts|/vendor/etc/selinux/nonplat_property_contexts|/vendor/etc/selinux/precompiled_sepolicy|/vendor/etc/selinux/precompiled_sepolicy.plat_and_mapping.sha256) return 0;;
    *) return 1;;
  esac
}
# 仅读取 inode 的上下文，不读取文件内容。
policy_label() { ls -Zd "$1" | { read -r value rest; printf '%s\n' "$value"; }; }
# 对公开策略或自有安装产物计算摘要。
policy_hash() { sha256sum "$1" | { read -r value rest; printf '%s\n' "$value"; }; }
# 使用 Android 8.1 自带 shell 解析首列，不依赖未随固件提供的 awk。
policy_unique_paths() { while read -r file rest; do printf '%s\n' "$file"; done < "$1" | sort -u | wc -l; }
# 读取指定挂载点的 ro/rw 模式。
policy_mount_mode() {
  while read -r device point type flags rest; do
    if [ "$point" = "$1" ]; then printf '%s\n' "${flags%%,*}"; return 0; fi
  done < /proc/mounts
  return 1
}
# 从内核状态文件读取直接父进程 PID。
policy_ppid() {
  while read -r key value rest; do
    if [ "$key" = PPid: ]; then printf '%s\n' "$value"; return 0; fi
  done < "/proc/$1/status"
  return 1
}
# 在继续执行前要求上下文精确匹配。
policy_expect_label() { [ "$(policy_label "$1")" = "$2" ] || fail "unexpected SELinux label: $1"; }
# 校验候选清单、精确路径和摘要。
policy_table_check() {
  [ -f "$S/selinux-files.txt" ] && [ ! -L "$S/selinux-files.txt" ] || fail 'SELinux manifest missing'
  [ "$(wc -l < "$S/selinux-files.txt")" -eq 7 ] || fail 'invalid SELinux manifest length'
  [ "$(policy_unique_paths "$S/selinux-files.txt")" -eq 7 ] || fail 'duplicate SELinux path'
  while read -r dest source original candidate label extra; do
    policy_path_allowed "$dest" || fail 'unexpected policy destination'
    [ "$source" = "selinux-${dest##*/}" ] && [ -z "$extra" ] || fail 'invalid policy row'
    case "$original$candidate" in *[!0-9a-f]*) fail 'invalid policy digest';; esac
    [ "${#original}" -eq 64 ] && [ "${#candidate}" -eq 64 ] || fail 'invalid policy digest length'
    case "$dest" in
      */nonplat_file_contexts) expected=u:object_r:file_contexts_file:s0;;
      */nonplat_property_contexts) expected=u:object_r:property_contexts_file:s0;;
      *) expected=u:object_r:sepolicy_file:s0;;
    esac
    [ "$label" = "$expected" ] || fail 'invalid system policy label'
    [ -f "$S/$source" ] && [ ! -L "$S/$source" ] && [ "$(policy_hash "$S/$source")" = "$candidate" ] || fail 'candidate policy checksum mismatch'
  done < "$S/selinux-files.txt"
}
# 在任何系统写入之前核对固件、原策略及安装凭据。
policy_preflight() {
  policy_table_check
  [ "$(getprop ro.build.fingerprint)" = "$(cat "$S/selinux-fingerprint.txt")" ] || fail 'firmware fingerprint differs'
  [ "$(cat /sys/fs/selinux/policyvers)" = 30 ] || fail 'kernel policy version differs'
  while read -r file expected extra; do
    case "$file" in
      /system/etc/selinux/mapping/26.0.cil|/system/etc/selinux/mapping/27.0.cil|/vendor/etc/selinux/plat_sepolicy_vers.txt|/system/etc/selinux/plat_file_contexts|/system/etc/selinux/plat_property_contexts) ;;
      *) fail 'unexpected read-only policy input';;
    esac
    [ -z "$extra" ] && [ ! -L "$file" ] && [ "$(policy_hash "$file")" = "$expected" ] || fail 'policy input differs'
  done < "$S/selinux-inputs.txt"
  old=0; new=0
  while read -r file source original candidate label; do
    [ -f "$file" ] && [ ! -L "$file" ] || fail 'policy destination missing or symlinked'
    actual=$(policy_hash "$file")
    if [ "$actual" = "$original" ]; then old=$((old+1));
    elif [ "$actual" = "$candidate" ]; then new=$((new+1));
    else fail "policy baseline differs: $file"; fi
    policy_expect_label "$file" "$label"
  done < "$S/selinux-files.txt"
  [ "$old" -eq 7 ] || { [ "$new" -eq 7 ] && [ -f "$R/state/selinux-owned" ] && [ -d "$R/backup/selinux-original" ]; } || fail 'mixed or unowned policy installation; restore before retrying'
}
# 仅在新事务开始时记录原挂载状态，恢复未完成事务时不能覆盖。
policy_record_mounts() {
  # preflight 发生在电脑 remount 前，保留这次事务开始时的 vendor 模式。
  case "$(cat "$R/state/install.phase" 2>/dev/null || true)" in
    ''|preflight|committed|rolled-back) policy_mount_mode /vendor | atomic "$R/state/original-vendor-mode";;
  esac
}
# 将策略、元数据和原启用门控作为完整备份保存，不包含认证材料。
policy_backup() {
  dest=$1
  [ ! -e "$dest" ] || fail 'policy backup already exists; rollback interrupted transaction first'
  mkdir "$dest"; chmod 700 "$dest"
  cp "$S/selinux-files.txt" "$dest/files"
  getprop persist.sps_android.ready > "$dest/ready"
  while read -r file source original candidate label; do
    cp "$file" "$dest/$source"
    stat -c '%u %g %a' "$file" > "$dest/$source.metadata"
    policy_label "$file" >> "$dest/$source.metadata"
    policy_hash "$file" > "$dest/$source.digest"
  done < "$dest/files"
  # 完整标记最后写入；中断的备份只能人工检查，不能当作可恢复证据。
  sync; printf '1\n' > "$dest/complete"; sync
}
# 在发布策略前保存初始基线和本次事务快照，并关闭启动门控。
policy_prepare() {
  policy_preflight
  if [ -d "$R/backup/selinux-transaction" ]; then rm -rf "$R/backup/selinux-transaction"; fi
  policy_backup "$R/backup/selinux-transaction"
  if [ ! -d "$R/backup/selinux-original" ]; then policy_backup "$R/backup/selinux-original"; fi
  printf '1\n' | atomic "$R/state/selinux-owned"
  # 新类型尚未加载时保持入口关闭，先重启策略，再由安装器恢复标签并启用入口。
  setprop persist.sps_android.ready 0
}
# 按原属主、模式和上下文原子替换单个白名单文件。
policy_replace() {
  from=$1; dest=$2; mode=$3; owner=$4; group=$5; label=$6
  policy_path_allowed "$dest" || fail 'unsafe policy restore path'
  tmp="$dest.sps-next"
  [ ! -L "$tmp" ] || fail 'policy temporary symlink rejected'
  rm -f "$tmp"; cp "$from" "$tmp"
  chown "$owner:$group" "$tmp"; chmod "$mode" "$tmp"
  # 临时 inode 按目标文件原类型标记；持久路径仍由原有 file_contexts 决定。
  chcon "$label" "$tmp"; policy_expect_label "$tmp" "$label"
  mv -f "$tmp" "$dest"; sync
}
# 以固定依赖顺序发布成套策略及匹配摘要。
policy_install() {
  # CIL 先成套就位，再发布预编译策略；匹配摘要最后发布，期间 ready 始终为 0。
  for dest in /vendor/etc/selinux/nonplat_sepolicy.cil /system/etc/selinux/plat_sepolicy.cil /vendor/etc/selinux/precompiled_sepolicy /vendor/etc/selinux/nonplat_file_contexts /vendor/etc/selinux/nonplat_property_contexts /vendor/etc/selinux/precompiled_sepolicy.plat_and_mapping.sha256 /system/etc/selinux/plat_and_mapping_sepolicy.cil.sha256; do
    row=$(while read -r file source original candidate label; do
      if [ "$file" = "$dest" ]; then printf '%s %s\n' "$source" "$label"; break; fi
    done < "$S/selinux-files.txt")
    set -- $row; [ "$#" -eq 2 ] || fail 'missing policy row'
    policy_replace "$S/$1" "$dest" 644 0 0 "$2"
  done
}
# 首次策略重启后检查持久标签与新 inode 标签，再启用 init 入口。
policy_activate() {
  policy_table_check
  while read -r dest source original candidate label; do
    [ "$(policy_hash "$dest")" = "$candidate" ] || fail 'installed policy differs from pending candidate'
  done < "$S/selinux-files.txt"
  i=0; while [ "$(getprop sys.boot_completed)" != 1 ]; do i=$((i+1)); [ "$i" -lt 90 ] || fail 'system boot did not complete'; sleep 1; done
  # 只能在第一次策略重启后运行；旧内核策略不认识这些类型，标签验证会拒绝继续。
  restorecon -R "$R"
  restorecon "$BIN" "$RC" /dev/shairport-sync-android-ipc
  policy_expect_label "$BIN" u:object_r:sps_manager_exec:s0
  policy_expect_label "$R" u:object_r:sps_manager_data_file:s0
  policy_expect_label "$R/auth" u:object_r:sps_manager_auth_file:s0
  for key in manager bridge; do policy_expect_label "$R/auth/$key.key" u:object_r:sps_manager_auth_file:s0; done
  for exe in shairport-sync nqptp config-check; do policy_expect_label "$R/current/$exe" u:object_r:sps_receiver_exec:s0; done
  policy_expect_label /dev/shairport-sync-android-ipc u:object_r:sps_manager_runtime_file:s0
  # 普通文件的创建继承和认证目录的创建转换由候选策略负责，不依赖常驻 relabel。
  for kind in config auth; do
    probe="$R/$kind/.sps-label-probe.next"
    [ ! -e "$probe" ] && [ ! -L "$probe" ] || fail 'label probe path occupied'
    : > "$probe"; chmod 600 "$probe"
    expected=u:object_r:sps_manager_data_file:s0
    [ "$kind" != auth ] || expected=u:object_r:sps_manager_auth_file:s0
    [ "$(policy_label "$probe")" = "$expected" ] || { rm -f "$probe"; fail 'new inode label differs'; }
    rm -f "$probe"
  done
  setprop persist.sps_android.ready 1
}
# 验证完整备份后恢复磁盘策略，明确保留内核策略待重启的边界。
policy_restore() {
  backup=$1
  [ -f "$backup/complete" ] && [ -f "$backup/files" ] || fail 'policy restoration backup incomplete'
  [ "$(wc -l < "$backup/files")" -eq 7 ] && [ "$(policy_unique_paths "$backup/files")" -eq 7 ] || fail 'policy backup manifest incomplete'
  # 先验证整套备份，再覆盖第一份系统文件。
  while read -r dest source original candidate label; do
    policy_path_allowed "$dest" || fail 'unsafe backup policy destination'
    [ "$source" = "selinux-${dest##*/}" ] || fail 'unsafe backup source'
    [ "$(policy_hash "$backup/$source")" = "$(cat "$backup/$source.digest")" ] || fail 'policy backup checksum mismatch'
    read -r uid gid mode < "$backup/$source.metadata"
    saved_label=$(sed -n '2p' "$backup/$source.metadata")
    [ "$uid" = 0 ] && [ "$gid" = 0 ] && [ "$mode" = 644 ] && [ "$saved_label" = "$label" ] || fail 'unexpected original policy metadata'
  done < "$backup/files"
  setprop persist.sps_android.ready 0
  while read -r dest source original candidate label; do
    uid=; gid=; mode=; saved_label=
    read -r uid gid mode < "$backup/$source.metadata"
    saved_label=$(sed -n '2p' "$backup/$source.metadata")
    [ "$uid" = 0 ] && [ "$gid" = 0 ] && [ "$mode" = 644 ] && [ "$saved_label" = "$label" ] || fail 'unexpected original policy metadata'
    policy_replace "$backup/$source" "$dest" "$mode" "$uid" "$gid" "$saved_label"
  done < "$backup/files"
  restorecon -R "$R"
  # 磁盘与当前内核策略暂时不同；恢复的 ready 值只在下一次重启后使用。
  cp "$backup/ready" "$R/state/policy-restore-ready"
  echo 'Policy files restored; reboot is REQUIRED to restore the loaded policy. Do not claim complete rollback.'
}
# 恢复事务开始时的挂载模式，不调整 verity 或启动槽位。
policy_restore_mounts() {
  sync
  if [ "$(cat "$R/state/original-vendor-mode" 2>/dev/null || true)" = ro ]; then mount -o remount,ro /vendor || fail 'vendor read-only restoration pending'; fi
  if [ "$(cat "$R/state/original-root-mode" 2>/dev/null || true)" = ro ]; then mount -o remount,ro / || fail 'system read-only restoration pending'; fi
}
# 全部入口文件恢复后才恢复旧的安装门控值。
policy_restore_ready() {
  if [ -f "$R/state/policy-restore-ready" ]; then
    value=$(cat "$R/state/policy-restore-ready")
    case "$value" in ''|0|1) setprop persist.sps_android.ready "$value";; *) fail 'invalid saved installation gate';; esac
    rm -f "$R/state/policy-restore-ready"
  fi
}
