#!/system/bin/sh
# SPDX-License-Identifier: MIT
set -eu
umask 077
R=/data/adb/shairport-sync-android
S=/data/local/tmp/sps-planb-install
HOST_APP=org.shairport.sync.android

APP=/data/user/0/${HOST_APP}/files
BIN=/system/bin/sps-managerd
RC=/system/etc/init/sps-manager.rc
fail() { echo "ERROR: $*" >&2; exit 1; }
[ -f "$S/selinux-device.sh" ] && [ ! -L "$S/selinux-device.sh" ] || fail 'SELinux adapter payload required'
. "$S/selinux-device.sh"
[ "$(id -u)" = 0 ] || fail 'root ADB is required'
[ "$(getprop ro.product.model)" = LX04 ] || fail 'this boot adapter supports LX04 only'
[ "$(getprop ro.build.version.sdk)" = 27 ] || fail 'this boot adapter requires API27'
case "$(getprop ro.product.cpu.abilist)" in *armeabi-v7a*) ;; *) fail 'ARMv7 compatibility is required';; esac
[ "$(getenforce)" = Enforcing ] || fail 'SELinux must remain Enforcing'
# 固件/策略匹配发生在创建安装目录、覆盖 APK 或 remount 之前。
case "${1:-preflight}" in preflight|install|repair) policy_preflight;; esac
for p in /data/adb "$R" "$S"; do [ ! -L "$p" ] || fail "symlink rejected: $p"; done
mkdir -p "$R"
chmod 700 "$R"
for name in state backup config auth logs versions; do
  [ ! -L "$R/$name" ] || fail 'unsafe installation directory'
  mkdir -p "$R/$name"; chmod 700 "$R/$name"
done
atomic() { [ ! -L "$1.next" ] || fail 'unsafe temporary file'; cat > "$1.next"; chmod 600 "$1.next"; mv -f "$1.next" "$1"; sync; }
phase() {
  printf '%s\n' "$1" | atomic "$R/state/install.phase"
  if [ -f "$R/logs/install.log" ] && [ "$(stat -c %s "$R/logs/install.log")" -gt 261000 ]; then mv -f "$R/logs/install.log" "$R/logs/install.log.1"; fi
  printf '%s [install] stage=%s exit=0\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$1" >> "$R/logs/install.log"
}
check_payload() {
  [ -d "$S" ] || fail 'payload missing'
  (cd "$S"; sha256sum -c PAYLOAD.SHA256SUMS) >/dev/null || fail 'payload checksum failed'
  # ADB push 不保证保留执行位，Windows 解压更没有 Unix 模式；校验后显式设置。
  for executable in config-check sps-managerd shairport-sync nqptp; do
    [ -f "$S/$executable" ] && [ ! -L "$S/$executable" ] || fail 'invalid executable payload'
    chown 0:0 "$S/$executable"; chmod 700 "$S/$executable"
  done
}
check_owner() {
  [ -f "$R/state/planb-owned" ] || fail 'no Plan B installation receipt'
  [ "$(cat "$R/state/planb-owned")" = 1 ] || fail 'invalid installation receipt'
}
ctl() { "$BIN" --ctl "$@"; }
stop_installed() {
  if [ "$(getprop init.svc.sps_manager)" = running ]; then
    # 保存期望状态；有序停止接收器后才让 init 停止管理进程。
    cp "$R/state/desired" "$R/backup/update-desired"
    if ! ctl stop; then
      # 管理接口损坏时仍允许 init 停止本安装的整个进程组，避免失去回滚入口。
      echo 'Management stop unavailable; requesting init to stop the owned process group' >&2
    fi
    setprop ctl.stop sps_manager
    i=0; while [ "$(getprop init.svc.sps_manager)" = running ]; do i=$((i+1)); [ "$i" -lt 15 ] || fail 'manager did not stop'; sleep 1; done
    cp "$R/backup/update-desired" "$R/state/desired"
  elif [ -n "$(getprop init.svc.sps_manager)" ]; then
    setprop ctl.stop sps_manager
  fi
}
initialize_app() {
  [ -d /data/user/0/${HOST_APP} ] && [ ! -L /data/user/0/${HOST_APP} ] || fail 'APK must be installed'
  am broadcast -a org.shairport.sync.android.INITIALIZE_PLAN_B -n "$HOST_APP"/org.shairport.sync.android.core.ProvisioningReceiver >/dev/null
  i=0
  while [ ! -f "$APP/manager.key" ] || [ ! -f "$APP/bridge.key" ]; do i=$((i+1)); [ "$i" -lt 20 ] || fail 'app initialization timed out'; sleep 1; done
  [ -d "$APP" ] && [ ! -L "$APP" ] || fail 'unsafe app private directory'
  app_uid=$(stat -c %u /data/user/0/${HOST_APP})
  [ "$(stat -c %u "$APP")" = "$app_uid" ] || fail 'app private directory owner mismatch'
  for name in bridge manager; do
    [ ! -L "$APP/$name.key" ] && [ "$(stat -c %s "$APP/$name.key")" = 32 ] && [ "$(stat -c %u "$APP/$name.key")" = "$app_uid" ] && [ "$(stat -c %h "$APP/$name.key")" = 1 ] || fail 'invalid app credential file'
    if ! cmp -s "$APP/$name.key" "$R/auth/$name.key"; then
      cp "$APP/$name.key" "$R/auth/$name.key.next"
      chmod 600 "$R/auth/$name.key.next"; chown 0:0 "$R/auth/$name.key.next"
      mv -f "$R/auth/$name.key.next" "$R/auth/$name.key"
    fi
  done
}
enable_app() {
  other=org.shairport.sync.android
  [ "$HOST_APP" != "$other" ] || other=tech.pixelw.homevision
  if [ -d "/data/user/0/$other" ]; then
    am broadcast -a org.shairport.sync.android.DISABLE_COMPANION -n "$other"/org.shairport.sync.android.core.ProvisioningReceiver >/dev/null
  fi
  # 提前固定 Plan B 路由，首次策略重启期间连接失败也不能回退到 App su 后端。
  am broadcast -a org.shairport.sync.android.ENABLE_PLAN_B -n "$HOST_APP"/org.shairport.sync.android.core.ProvisioningReceiver >/dev/null
  i=0; while [ ! -f "$APP/plan-b" ]; do i=$((i+1)); [ "$i" -lt 15 ] || fail 'app mode activation timed out'; sleep 1; done
}
operation=${1:-preflight}; shift || true
case "$operation" in
  preflight)
    check_payload
    if [ -f "$R/state/planb-owned" ]; then
      previous=$(cat "$R/state/host-app" 2>/dev/null || echo org.shairport.sync.android)
      [ "$previous" = "$HOST_APP" ] || fail 'uninstall previous host before changing applications'
    fi
    [ ! -e "$R/current" ] || [ -L "$R/current" ] || fail 'invalid current version reference'
    if [ -L "$R/current" ] && [ ! -f "$R/state/planb-owned" ]; then fail 'existing Plan A installation is not adopted'; fi
    for file in "$BIN" "$RC"; do [ ! -e "$file" ] || [ -f "$R/state/planb-owned" ] || fail "foreign system entry exists: $file"; done
    if [ ! -f "$R/state/original-verifiedboot" ]; then getprop ro.boot.verifiedbootstate | atomic "$R/state/original-verifiedboot"; fi
    if [ ! -f "$R/state/original-veritymode" ]; then getprop ro.boot.veritymode | atomic "$R/state/original-veritymode"; fi
    if [ ! -f "$R/state/original-slot" ]; then getprop ro.boot.slot_suffix | atomic "$R/state/original-slot"; fi
    if [ ! -f "$R/state/original-root-mode" ] || [ "$(cat "$R/state/install.phase" 2>/dev/null || true)" = committed ] || [ "$(cat "$R/state/install.phase" 2>/dev/null || true)" = rolled-back ]; then
      policy_mount_mode / | atomic "$R/state/original-root-mode"
    fi
    policy_record_mounts
    echo 'PASS: fingerprint/policy/labels/root/Enforcing/payload; recovery readiness must be confirmed before deployment'
    ;;
  install|repair)
    check_payload
    [ -w /system/etc/init ] && [ -w /system/bin ] || fail 'system must be remounted writable by host installer'
    if [ -L "$R/current" ] && [ ! -f "$R/state/planb-owned" ]; then fail 'refusing to adopt Plan A'; fi
    for file in "$BIN" "$RC"; do [ ! -L "$file" ] || fail 'system entry symlink rejected'; [ ! -e "$file" ] || [ -f "$R/state/planb-owned" ] || fail 'foreign system entry exists'; done
    # 上一轮未完成时先恢复；不覆盖上一轮事务的备份。
    if [ -f "$R/state/install.phase" ]; then
      case "$(cat "$R/state/install.phase")" in
        committed|rolled-back|preflight) ;;
        awaiting-policy-reboot|awaiting-reboot)
          pending_version=$(cat "$S/version.txt")
          [ "$(readlink "$R/current")" = "versions/$pending_version" ] && cmp -s "$BIN" "$S/sps-managerd" && cmp -s "$RC" "$S/sps-manager.rc" || fail 'pending package differs; rollback before installing another package'
          echo 'Resuming installed transaction at reboot verification'; exit 0;;
        *) fail 'interrupted transaction: run rollback before retrying';;
      esac
    fi
    printf '1\n' | atomic "$R/state/planb-owned"
    readlink "$R/current" > "$R/backup/previous-current" 2>/dev/null || : > "$R/backup/previous-current"
    for name in daemon rc; do
      rm -f "$R/backup/previous-$name" "$R/backup/absent-$name"
      file=$BIN; [ "$name" != rc ] || file=$RC
      if [ -f "$file" ]; then
        cp "$file" "$R/backup/previous-$name"
        stat -c '%u %g %a' "$file" > "$R/backup/previous-$name.metadata"
        policy_label "$file" >> "$R/backup/previous-$name.metadata"
      else : > "$R/backup/absent-$name"; fi
    done
    if [ -f "$APP/plan-b" ]; then printf 1 > "$R/backup/previous-app-planb"; else printf 0 > "$R/backup/previous-app-planb"; fi
    phase prepared
    stop_installed
    policy_prepare
    printf '%s' "$HOST_APP" | atomic "$R/state/host-app"
    initialize_app
    enable_app
    version=$(cat "$S/version.txt")
    case "$version" in *[!a-zA-Z0-9._-]*|'') fail 'invalid version';; esac
    [ ! -L "$R/versions/$version" ] && [ ! -L "$R/versions/$version.pending" ] || fail 'unsafe version path'
    mkdir -p "$R/versions/$version.pending"
    for name in shairport-sync nqptp config-check manager.sh default.conf manifest.json SHA256SUMS; do cp "$S/$name" "$R/versions/$version.pending/$name"; done
    chown -R 0:0 "$R/versions/$version.pending"; chmod 700 "$R/versions/$version.pending/"*
    # 已安装专用域的修复流程需要先恢复入口标签，首次安装则得到原策略默认标签。
    restorecon -R "$R/versions/$version.pending"
    (cd "$R/versions/$version.pending"; sha256sum -c SHA256SUMS) >/dev/null || fail 'candidate integrity failure'
    if [ ! -f "$R/config/shairport-sync.conf" ]; then cp "$S/default.conf" "$R/config/shairport-sync.conf"; chmod 600 "$R/config/shairport-sync.conf"; fi
    "$R/versions/$version.pending/config-check" --plan-b "$R/config/shairport-sync.conf" >/dev/null
    if [ -d "$R/versions/$version" ]; then
      # 同一版本不可变；重复安装只验证，不删除原有版本。
      (cd "$R/versions/$version"; sha256sum -c "$S/SHA256SUMS") >/dev/null || fail 'existing immutable version differs'
      rm -rf "$R/versions/$version.pending"
    else mv "$R/versions/$version.pending" "$R/versions/$version"; fi
    ln -sfn "versions/$version" "$R/current.next"
    "$S/config-check" --activate "$R/current.next" "$R/current"
    [ -f "$R/state/desired" ] || printf 'running' | atomic "$R/state/desired"
    [ -f "$R/state/boot" ] || printf 'on' | atomic "$R/state/boot"
    cp "$S/sps-managerd" /system/bin/.sps-managerd.new
    chmod 755 /system/bin/.sps-managerd.new; chown 0:0 /system/bin/.sps-managerd.new
    mv -f /system/bin/.sps-managerd.new "$BIN"
    cp "$S/sps-manager.rc" /system/etc/init/.sps-manager.rc.new
    chmod 644 /system/etc/init/.sps-manager.rc.new; chown 0:0 /system/etc/init/.sps-manager.rc.new
    mv -f /system/etc/init/.sps-manager.rc.new "$RC"
    policy_install
    # 不在旧策略下尝试赋予尚不存在的新类型；首次重启后再统一 restorecon。
    phase awaiting-policy-reboot
    echo 'Installed: first reboot loads policy; activate labels afterwards, then reboot again to verify automatic recovery'
    ;;
  activate)
    check_owner
    case "$(cat "$R/state/install.phase")" in awaiting-policy-reboot|awaiting-reboot) ;; *) fail 'no pending policy activation';; esac
    policy_activate
    phase awaiting-reboot
    ;;
  verify)
    check_owner
    i=0
    while [ "$(getprop init.svc.sps_manager)" != running ]; do i=$((i+1)); [ "$i" -lt 30 ] || {
      dmesg | grep 'avc: denied' | grep -E 'sps_manager|sps-managerd|shairport-sync|nqptp' | tail -20 >&2 || true
      fail 'init service not running; inspect SELinux transition denials; rollback required'
    }; sleep 1; done
    manager_pid=$(pidof sps-managerd || true)
    case "$manager_pid" in ''|*' '*) fail 'manager must have exactly one instance';; esac
    [ "$(cat "/proc/$manager_pid/attr/current")" = u:r:sps_manager:s0 ] || fail 'manager is not in the dedicated SELinux domain'
    [ "$(policy_ppid "$manager_pid")" = 1 ] || fail 'manager is not a direct init child'
    for name in shairport-sync nqptp; do
      child_pid=$(pidof "$name" || true)
      case "$child_pid" in *' '*) fail 'duplicate receiver instances';; esac
      if [ -n "$child_pid" ]; then
        [ "$(policy_ppid "$child_pid")" = "$manager_pid" ] || fail 'receiver is not a direct manager child'
        [ "$(cat "/proc/$child_pid/attr/current")" = u:r:sps_manager:s0 ] || fail 'receiver domain differs'
      fi
    done
    ctl status || fail 'init service cannot serve authenticated requests; rollback required'
    enable_app
    cmp -s "$APP/manager.key" "$R/auth/manager.key" && cmp -s "$APP/bridge.key" "$R/auth/bridge.key" || fail 'app credentials changed during initialization; repair required'
    phase committed
    policy_restore_mounts
    echo 'PASS: dedicated-domain init manager authenticated. Full receiver/audio acceptance remains separate.'
    ;;
  rollback)
    check_owner
    setprop persist.sps_android.ready 0
    phase restoring
    stop_installed
    [ -w /system/etc/init ] && [ -w /system/bin ] || fail 'system not writable; restoration pending'
    for name in daemon rc; do
      file=$BIN; [ "$name" != rc ] || file=$RC
      if [ -f "$R/backup/previous-$name" ]; then
        cp "$R/backup/previous-$name" "$file"
        read -r uid gid mode < "$R/backup/previous-$name.metadata"
        label=$(sed -n '2p' "$R/backup/previous-$name.metadata")
        chown "$uid:$gid" "$file"; chmod "$mode" "$file"; chcon "$label" "$file"
      elif [ -f "$R/backup/absent-$name" ]; then rm -f "$file"; fi
    done
    old=$(cat "$R/backup/previous-current" 2>/dev/null || true)
    case "$old" in versions/*) [ -d "$R/$old" ] || fail 'previous version missing'; ln -sfn "$old" "$R/current.recover"; "$S/config-check" --activate "$R/current.recover" "$R/current";; '') rm -f "$R/current";; *) fail 'invalid previous version reference';; esac
    rm -f /system/bin/.sps-managerd.new /system/etc/init/.sps-manager.rc.new
    if [ -f "$R/state/selinux-owned" ]; then
      policy_restore "$R/backup/selinux-transaction"
      policy_restore_ready
    fi
    [ "$(cat "$R/backup/previous-app-planb" 2>/dev/null || true)" != 0 ] || rm -f "$APP/plan-b"
    phase rolled-back
    policy_restore_mounts
    echo 'Owned boot files restored. Verification state is not automatically re-enabled; inspect state/original-verifiedboot and confirm complete system integrity first.'
    ;;
  status|start|stop|restart) check_owner; ctl "$operation";;
  restore-mounts) policy_restore_mounts;;
  logs) check_owner; component=${1:-supervisor}; case "$component" in install|supervisor|sps|nqptp) ctl logs "$component";; *) fail 'invalid component';; esac;;
  config-pull) check_owner; ctl config-pull;;
  config-push)
    check_owner
    expected=${1:-current}; apply=${2:-no}
    case "$apply" in yes|no) ;; *) fail 'apply must be yes or no';; esac
    [ "$expected" != current ] || expected=$(policy_hash "$R/config/shairport-sync.conf")
    [ -f "$S/candidate.conf" ] && [ ! -L "$S/candidate.conf" ] || fail 'candidate missing'
    ctl config-push "$expected" "$apply" < "$S/candidate.conf"
    rm -f "$S/candidate.conf"
    ;;
  uninstall)
    check_owner
    setprop persist.sps_android.ready 0
    phase uninstalling
    [ -w /system/etc/init ] && [ -w /system/bin ] || fail 'writable system required'
    stop_installed
    setprop ctl.stop sps_manager
    # init 清理本服务进程组；存在残留时不删除仍可能使用的产物。
    sleep 1
    [ "$(getprop init.svc.sps_manager)" != running ] || fail 'manager remains running'
    rm -f "$RC" "$BIN"
    clear_config=no; clear_logs=no; clear_auth=no
    for choice in "$@"; do case "$choice" in --clear-config) clear_config=yes;; --clear-logs) clear_logs=yes;; --clear-auth) clear_auth=yes;; *) fail 'unknown cleanup choice';; esac; done
    rm -f "$R/current" "$APP/plan-b"
    rm -rf "$R/versions"
    if [ -d /dev/shairport-sync-android-ipc ] && [ ! -L /dev/shairport-sync-android-ipc ]; then rm -f /dev/shairport-sync-android-ipc/owner.lock /dev/shairport-sync-android-ipc/smi11; rmdir /dev/shairport-sync-android-ipc; fi
    [ "$clear_config" != yes ] || rm -rf "$R/config"
    [ "$clear_logs" != yes ] || rm -rf "$R/logs"
    [ "$clear_auth" != yes ] || { rm -rf "$R/auth"; rm -f "$APP/manager.key" "$APP/bridge.key"; }
    if [ -f "$R/state/selinux-owned" ]; then
      policy_restore "$R/backup/selinux-original"
      policy_restore_ready
      rm -f "$R/state/selinux-owned"
    fi
    rm -rf "$R/backup"
    rm -f "$R/state/host-app" "$R/state/planb-owned" "$R/state/install.phase"
    policy_restore_mounts
    echo 'Plan B files removed and original policy files restored. Reboot REQUIRED; APK and unselected data retained. Verification state was not changed.'
    ;;
  *) fail 'unsupported installer operation';;
esac
