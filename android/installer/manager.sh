#!/system/bin/sh
# SPDX-License-Identifier: MIT
# 固定操作集合；参数通过独立 argv 传递，用户文本不执行。
set -eu
umask 077
R=/data/adb/shairport-sync-android
BB=/data/adb/magisk/busybox
[ -x "$BB" ] || BB=/system/bin/toybox
I=/dev/shairport-sync-android-ipc
[ "$(id -u)" = 0 ] || { echo 'root permission required'; exit 1; }
[ -x "$BB" ] || { echo 'busybox or toybox is required'; exit 1; }
for d in /data/adb "$R"; do [ ! -L "$d" ] || exit 1; done
mkdir -p "$R"
chmod 700 "$R"
# 原生父进程持锁并等待 shell；不把 shell 的 fd 8/9 交给 BusyBox。
H=${0%/*}/config-check
if [ "${1:-}" = supervise ]; then
  if [ "${SPS_SUPERVISOR_LOCKED:-}" != "$$" ]; then
    exec "$H" --lock-run supervisor /system/bin/sh "$0" "$@"
  fi
elif [ "${SPS_OPERATION_LOCKED:-}" != "$$" ]; then
  exec "$H" --lock-run operation /system/bin/sh "$0" "$@"
fi
for d in versions config state auth logs backup; do
  [ ! -L "$R/$d" ] || exit 1
  mkdir -p "$R/$d"
  chmod 700 "$R/$d"
done
export SPS_IPC_DIRECTORY="$I" SPS_AUTH_FILE="$R/auth/bridge.key"
log() { echo "$(date '+%Y-%m-%d %H:%M:%S') $*" >> "$R/logs/install.log"; }
rotate() {
  for f in "$R"/logs/*.log; do
    [ -f "$f" ] || continue
    if [ "$(wc -c < "$f")" -gt 262144 ]; then cp -f "$f" "$f.1"; : > "$f"; fi
  done
}
# PID、启动时间与真实可执行路径共同识别进程，拒绝 PID 复用。
alive() {
  [ -f "$R/state/$1.pid" ] || return 1
  read p stamp exe < "$R/state/$1.pid"
  [ -r "/proc/$p/stat" ] && [ "$(readlink /proc/$p/exe)" = "$exe" ] && [ "$(awk '{print $22}' /proc/$p/stat)" = "$stamp" ]
}
record() {
  p=$2
  echo "$p $(awk '{print $22}' /proc/$p/stat) $(readlink /proc/$p/exe)" > "$R/state/$1.pid"
}
terminate() {
  if alive "$1"; then
    kill -TERM "$p"
    i=0
    while alive "$1"; do
      i=$((i+1)); [ "$i" -le 12 ] || { log "$1 stop timed out; force stop requires explicit operation"; return 1; }
      sleep 1
    done
  fi
  rm -f "$R/state/$1.pid"
}
stop_service() {
  echo stopped > "$R/state/desired.tmp"; mv "$R/state/desired.tmp" "$R/state/desired"
  # supervisor 的循环先检查 desired，避免停止时再次拉起。
  terminate sps || return 1
  terminate nqptp || return 1
  if [ -f "$R/state/supervisor.pid" ]; then
    read sp ss < "$R/state/supervisor.pid"
    if [ -r /proc/$sp/stat ] && [ "$(awk '{print $22}' /proc/$sp/stat)" = "$ss" ]; then
      kill -TERM "$sp" 2>/dev/null || true
      j=0
      while [ -r /proc/$sp/stat ] && [ "$(awk '{print $3}' /proc/$sp/stat)" != Z ]; do
        j=$((j+1)); [ "$j" -lt 8 ] || { echo 'supervisor stop timed out'; return 1; }; sleep 1
      done
    fi
  fi
  rm -f "$R/state/supervisor.pid"
}
launch_pair() {
  V=$(readlink -f "$R/current")
  case "$V" in "$R"/versions/*) ;; *) echo 'invalid current version'; return 1;; esac
  (cd "$V"; "$BB" sha256sum -c SHA256SUMS) >/dev/null || { echo 'payload integrity failure'; return 1; }
  "$V/config-check" "$R/config/shairport-sync.conf" >/dev/null || return 1
  [ -s "$R/auth/bridge.key" ] || { echo 'authentication missing; reinstall'; return 1; }
  export SPS_LITERAL_NAME="$(cat "$R/config/name" 2>/dev/null || true)"
  # 共享系统 mdnsd 由系统管理，安装器不停止或接管。
  # SMI11 必须位于 tmpfs；/data/adb 仅存放持久安装数据。
  [ ! -L "$I" ] || { echo 'unsafe runtime IPC directory'; return 1; }
  if [ -e "$I" ]; then
    [ -d "$I" ] && [ "$(stat -c %u "$I")" = 0 ] || { echo 'runtime IPC directory ownership mismatch'; return 1; }
  else
    mkdir -m 700 "$I" || return 1
  fi
  chmod 700 "$I" || return 1
  setprop ctl.start mdnsd
  "$V/nqptp" --log-output=stderr --reset-ipc >> "$R/logs/nqptp.log" 2>&1 & np=$!
  sleep 1
  kill -0 "$np" 2>/dev/null || { echo 'NQPTP startup failed; inspect logs'; return 1; }
  record nqptp "$np"
  # owner.lock 为 NQPTP 完成单写者初始化的证据；空闲时 SMI 在首个 T 创建。
  [ -f "$I/owner.lock" ] || { terminate nqptp; return 1; }
  if [ -n "$SPS_LITERAL_NAME" ]; then
    "$V/shairport-sync" --log-output=stderr -c "$R/config/shairport-sync.conf" --name "$SPS_LITERAL_NAME" >> "$R/logs/sps.log" 2>&1 &
  else
    "$V/shairport-sync" --log-output=stderr -c "$R/config/shairport-sync.conf" >> "$R/logs/sps.log" 2>&1 &
  fi
  ap=$!; sleep 2
  if ! kill -0 "$ap" 2>/dev/null; then terminate nqptp; echo 'SPS startup failed; inspect logs'; return 1; fi
  record sps "$ap"
  # 桥接监听是独立启动健康指标，真实投放另行验收。
  inode=$(awk '$2 == "0100007F:4D08" && $4 == "0A" {print $10}' /proc/net/tcp)
  owned=no
  for fd in /proc/$ap/fd/*; do
    [ "$(readlink "$fd" 2>/dev/null)" != "socket:[$inode]" ] || owned=yes
  done
  [ "$owned" = yes ] || { terminate sps; terminate nqptp; echo 'SPS bridge listener unavailable or port occupied'; return 1; }
  cp "$R/config/shairport-sync.conf" "$R/backup/last-good.conf"
  "$BB" sha256sum "$R/config/shairport-sync.conf" | awk '{print $1}' > "$R/state/applied-config"
  cp "$R/config/name" "$R/state/applied-name" 2>/dev/null || : > "$R/state/applied-name"
}
start_service() {
  if alive sps && alive nqptp; then
    "$BB" nohup /system/bin/sh "$R/current/manager.sh" supervise >/dev/null 2>&1 < /dev/null &
    return
  fi
  stop_service || return 1
  echo 0 > "$R/state/retries"
  echo running > "$R/state/desired"
  if ! launch_pair; then echo stopped > "$R/state/desired"; return 1; fi
  # 独立于 APK 和 su 控制会话，不继承操作锁。
  "$BB" nohup /system/bin/sh "$R/current/manager.sh" supervise >/dev/null 2>&1 < /dev/null &
}
recover() {
  if [ -f "$R/state/transaction" ]; then
    log 'recovering interrupted transaction'
    stop_service
    old=$(cat "$R/state/previous" 2>/dev/null || true)
    if [ -n "$old" ] && [ -d "$R/versions/$old" ]; then
      ln -sfn "versions/$old" "$R/current.recover"; "$R/versions/$old/config-check" --activate "$R/current.recover" "$R/current"
      [ ! -f "$R/backup/config" ] || cp "$R/backup/config" "$R/config/shairport-sync.conf"
      rm -f "$R/state/transaction"
      [ "$(cat "$R/state/was-running" 2>/dev/null)" != yes ] || start_service
    else
      rm -f "$R/current" "$R/state/transaction"
    fi
  fi
}
operation=${1:-status}; shift || true
# supervise 不能持有操作锁，子进程通过固定 tick 操作串行修改状态。
if [ "$operation" = supervise ]; then
  # supervisor 锁由原生父进程持有，shell 退出后自动释放。
  echo "$$ $(awk '{print $22}' /proc/$$/stat)" > "$R/state/supervisor.pid"
  trap 'exit 0' TERM INT
  failures=0
  while [ "$(cat "$R/state/desired" 2>/dev/null)" = running ]; do
    sleep 5
    /system/bin/sh "$R/current/manager.sh" tick || failures=$((failures+1))
    [ "$failures" -lt 4 ] || break
    sleep "$failures"
  done
  exit 0
fi
recover
rotate
case "$operation" in
  status)
    echo 'root=granted'; echo 'framework=Magisk'; echo "desired=$(cat "$R/state/desired" 2>/dev/null || echo stopped)"
    if [ -L "$R/current" ]; then
      echo "version=$(basename "$(readlink -f "$R/current")")"
      if (cd "$R/current"; "$BB" sha256sum -c SHA256SUMS) >/dev/null 2>&1; then echo integrity=ok; else echo integrity=damaged; fi
    else echo version=none; fi
    for part in sps nqptp; do if alive "$part"; then echo "$part=running"; else echo "$part=stopped"; fi; done
    echo "boot=$([ -f /data/adb/service.d/shairport-sync-android.sh ] && echo on || echo off)"
    if [ -f "$R/config/shairport-sync.conf" ]; then
      echo "config=$($BB sha256sum "$R/config/shairport-sync.conf" | awk '{print $1}')"
      echo "applied=$(cat "$R/state/applied-config" 2>/dev/null || true)"
      echo "name=$(cat "$R/config/name" 2>/dev/null || true)"
      echo "appliedName=$(cat "$R/state/applied-name" 2>/dev/null || true)"
      echo "effective=$($R/current/config-check "$R/config/shairport-sync.conf" 2>/dev/null || true)"
    fi
    ;;
  install)
    stage=$1; version=$2
    case "$stage" in /data/user/0/org.shairport.sync.android/files/installer-stage|/data/data/org.shairport.sync.android/files/installer-stage) ;; *) exit 1;; esac
    case "$version" in *[!a-zA-Z0-9._-]*|'') exit 1;; esac
    [ ! -L "$stage" ] || exit 1
    (cd "$stage"; "$BB" sha256sum -c SHA256SUMS) >/dev/null
    [ -f "$R/config/shairport-sync.conf" ] || cp "$stage/default.conf" "$R/config/shairport-sync.conf"
    "$stage/config-check" "$R/config/shairport-sync.conf" >/dev/null
    old=$(basename "$(readlink -f "$R/current" 2>/dev/null)" 2>/dev/null || true)
    echo "$old" > "$R/state/previous"
    if alive sps; then echo yes > "$R/state/was-running"; else echo no > "$R/state/was-running"; fi
    cp "$R/config/shairport-sync.conf" "$R/backup/config"
    echo installing > "$R/state/transaction"
    mkdir -p "$R/versions/$version.pending"
    for f in shairport-sync nqptp config-check manager.sh default.conf SHA256SUMS manifest.json; do cp "$stage/$f" "$R/versions/$version.pending/$f"; done
    chown -R 0:0 "$R/versions/$version.pending"
    chmod 700 "$R/versions/$version.pending/"*
    (cd "$R/versions/$version.pending"; "$BB" sha256sum -c SHA256SUMS) >/dev/null
    if [ "$old" = "$version" ]; then
      rm -rf "$R/versions/$version.pending"
      rm -f "$R/state/transaction"
      echo "already installed"; exit 0
    fi
    stop_service || exit 1
    rm -rf "$R/versions/$version"
    mv "$R/versions/$version.pending" "$R/versions/$version"
    ln -sfn "versions/$version" "$R/current.next"; "$R/versions/$version/config-check" --activate "$R/current.next" "$R/current"
    if [ ! -f "$R/auth/bridge.key" ]; then cp "$stage/bridge.key" "$R/auth/bridge.key"; chmod 600 "$R/auth/bridge.key"; fi
    # 认证材料不进入版本、备份或日志。
    rm -f "$R/versions/$version/bridge.key"
    if [ "$(cat "$R/state/was-running")" = yes ] && ! start_service; then recover; echo 'update failed; previous version restored'; exit 1; fi
    rm -f "$R/state/transaction"
    log "installed $version"; echo 'installed'
    ;;
  start) start_service;;
  stop) stop_service;;
  restart) stop_service; start_service;;
  tick)
    [ "$(cat "$R/state/desired" 2>/dev/null)" = running ] || exit 0
    if ! alive sps || ! alive nqptp; then
      terminate sps; terminate nqptp
      count=$(cat "$R/state/retries" 2>/dev/null || echo 0)
      if [ "$count" -ge 3 ]; then echo stopped > "$R/state/desired"; log 'retry limit reached'; exit 1; fi
      echo $((count+1)) > "$R/state/retries"
      log "supervisor restart attempt $((count+1))"
      echo "$(date) restart attempt $((count+1))" >> "$R/logs/supervisor.log"
      sleep $((count*2+1)); launch_pair
    fi
    ;;
  read-config) "$BB" sha256sum "$R/config/shairport-sync.conf" | awk '{print $1}'; cat "$R/config/shairport-sync.conf";;
  save-config)
    candidate=$1; expected=$2; apply=$3
    actual=$($BB sha256sum "$R/config/shairport-sync.conf" | awk '{print $1}')
    [ "$actual" = "$expected" ] || { echo 'configuration conflict: reload before saving'; exit 1; }
    "$R/current/config-check" "$candidate" >/dev/null
    cp "$R/config/shairport-sync.conf" "$R/backup/config-save"
    cp "$candidate" "$R/config/conf.next"; chmod 600 "$R/config/conf.next"; mv "$R/config/conf.next" "$R/config/shairport-sync.conf"
    if [ "$apply" = yes ] && alive sps; then
      if ! (stop_service && start_service); then
        cp "$R/backup/config-save" "$R/config/shairport-sync.conf"; stop_service; start_service
        echo 'apply failed; previous configuration restored'; exit 1
      fi
    fi
    log 'configuration saved'
    ;;
  name) cp "$1" "$R/config/name.next"; chmod 600 "$R/config/name.next"; mv "$R/config/name.next" "$R/config/name";;
  boot)
    if [ "$1" = yes ]; then
      mkdir -p /data/adb/service.d
      printf '%s\n' '#!/system/bin/sh' 'sleep 25' '[ "$(cat /data/adb/shairport-sync-android/state/desired)" = running ] || exit 0' '/system/bin/sh /data/adb/shairport-sync-android/current/manager.sh start' > /data/adb/service.d/shairport-sync-android.sh
      chmod 700 /data/adb/service.d/shairport-sync-android.sh
    else rm -f /data/adb/service.d/shairport-sync-android.sh; fi
    ;;
  logs)
    case "$1" in install|supervisor|sps|nqptp) tail -c 131072 "$R/logs/$1.log" 2>/dev/null || true;; *) exit 1;; esac
    ;;
  uninstall)
    rm -f /data/adb/service.d/shairport-sync-android.sh
    stop_service
    rm -f "$R/current" "$R/current.next"
    rm -rf "$R/versions" "$R/ipc" "$R/backup"
    if [ -d "$I" ] && [ ! -L "$I" ] && [ "$(stat -c %u "$I")" = 0 ]; then
      rm -f "$I/owner.lock" "$I/smi11"
      rmdir "$I" || { echo 'runtime IPC directory contains unexpected files; retained'; exit 1; }
    fi
    rm -f "$R/state/"*
    [ "$1" != yes ] || rm -rf "$R/config"
    [ "$2" != yes ] || rm -rf "$R/logs"
    [ "$3" != yes ] || rm -rf "$R/auth"
    echo 'native service uninstalled; no SELinux policy was installed'
    ;;
  *) echo 'unsupported operation'; exit 1;;
esac
