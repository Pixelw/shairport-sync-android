#!/bin/sh
# SPDX-License-Identifier: MIT
set -eu
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PAYLOAD="$HERE/payload"
STAGE=/data/local/tmp/sps-planb-install
HOST_APP=org.shairport.sync.android
SERIAL= CONNECT= COMMAND=install
fail() { echo "ERROR: $*" >&2; exit 1; }
if [ -n "${ADB:-}" ]; then [ -x "$ADB" ] || fail 'ADB is not executable'
elif [ -x "$HERE/platform-tools/adb" ]; then ADB="$HERE/platform-tools/adb"
elif [ -n "${ANDROID_HOME:-}" ] && [ -x "$ANDROID_HOME/platform-tools/adb" ]; then ADB="$ANDROID_HOME/platform-tools/adb"
elif [ -n "${ANDROID_SDK_ROOT:-}" ] && [ -x "$ANDROID_SDK_ROOT/platform-tools/adb" ]; then ADB="$ANDROID_SDK_ROOT/platform-tools/adb"
else ADB=$(command -v adb || true); [ -n "$ADB" ] || fail 'Install Android platform-tools: https://developer.android.com/tools/releases/platform-tools'; fi
while [ "$#" -gt 0 ]; do
  case "$1" in
    --homevision) HOST_APP=tech.pixelw.homevision; shift;;
    --serial|-s) [ "$#" -ge 2 ] || fail 'missing serial'; SERIAL=$2; shift 2;;
    --connect) [ "$#" -ge 2 ] || fail 'missing address'; CONNECT=$2; shift 2;;
    install|repair|status|start|stop|restart|logs|config-pull|config-push|uninstall|rollback) COMMAND=$1; shift; break;;
    --help|-h) echo 'Usage: install.sh [--homevision] [--serial SERIAL | --connect HOST:PORT] [install|repair|status|start|stop|restart|logs [COMPONENT]|config-pull FILE|config-push FILE [SHA256|current] [yes|no]|uninstall [--clear-config] [--clear-logs] [--clear-auth]|rollback]'; exit 0;;
    *) fail 'unknown option; use --help';;
  esac
done
if [ -n "$CONNECT" ]; then "$ADB" connect "$CONNECT"; [ -n "$SERIAL" ] || SERIAL=$CONNECT; fi
if [ -z "$SERIAL" ]; then
  devices=$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1}')
  count=$(printf '%s\n' "$devices" | awk 'NF {n++} END {print n+0}')
  [ "$count" = 1 ] || { "$ADB" devices -l; fail 'connect exactly one device or specify --serial'; }
  SERIAL=$devices
fi
wait_link() {
  n=0
  until [ "$("$ADB" -s "$SERIAL" get-state 2>/dev/null | tr -d '\r')" = device ]; do
    n=$((n+1)); [ "$n" -lt 180 ] || fail 'ADB did not reconnect; reconnect device and rerun the command'
    case "$SERIAL" in *:*) if [ $((n%3)) = 1 ]; then "$ADB" connect "$SERIAL" >/dev/null 2>&1 || true; fi;; esac
    sleep 1
  done
}
root_ready() {
  wait_link
  if [ "$("$ADB" -s "$SERIAL" shell id -u | tr -d '\r')" != 0 ]; then "$ADB" -s "$SERIAL" root; wait_link; fi
  [ "$("$ADB" -s "$SERIAL" shell id -u | tr -d '\r')" = 0 ] || fail 'device does not provide root ADB'
}
device() { "$ADB" -s "$SERIAL" shell /system/bin/sh "$STAGE/device-install.sh" "$HOST_APP" "$@"; }
try_rw() {
  "$ADB" -s "$SERIAL" remount || true
  if ! "$ADB" -s "$SERIAL" shell test -w /system/etc/init; then "$ADB" -s "$SERIAL" shell mount -o remount,rw / || true; fi
  if ! "$ADB" -s "$SERIAL" shell test -w /vendor/etc/selinux; then "$ADB" -s "$SERIAL" shell mount -o remount,rw /vendor || true; fi
  "$ADB" -s "$SERIAL" shell test -w /system/etc/init && "$ADB" -s "$SERIAL" shell test -w /system/bin && "$ADB" -s "$SERIAL" shell test -w /vendor/etc/selinux
}
ensure_rw() {
  if try_rw; then return; fi
  device restore-mounts || true
  fail 'system is read-only; this adapter does not change verity, flash images or switch slots'
}
root_ready
[ -d "$PAYLOAD" ] || fail 'payload directory missing; extract the complete ZIP first'
"$ADB" -s "$SERIAL" shell 'test ! -L /data/local/tmp/sps-planb-install && mkdir -p /data/local/tmp/sps-planb-install && chmod 700 /data/local/tmp/sps-planb-install'
"$ADB" -s "$SERIAL" push "$PAYLOAD/." "$STAGE/" >/dev/null
case "$COMMAND" in
  install|repair)
    [ "$#" = 0 ] || fail 'unexpected installation arguments'
    device preflight
    ensure_rw
    if [ "$HOST_APP" = org.shairport.sync.android ]; then "$ADB" -s "$SERIAL" install -r "$PAYLOAD/app.apk"; fi
    if ! device "$COMMAND"; then device rollback || true; fail 'installation failed; inspect rollback output and retained receipt'; fi
    echo 'Rebooting to load and verify the independent init service...'
    "$ADB" -s "$SERIAL" reboot
    root_ready
    # 开机默认恢复只读挂载，新入口赋予持久标签前需要再次 remount。
    ensure_rw
    if ! device activate; then
      ensure_rw
      device rollback || true
      fail 'policy activation failed; inspect restoration output; a reboot may still be required'
    fi
    # 首次重启用于加载类型，第二次重启验证无需电脑重新激活的开机恢复。
    echo 'Rebooting again to verify persistent labels and automatic startup...'
    "$ADB" -s "$SERIAL" reboot
    root_ready
    if ! device verify; then
      ensure_rw
      device rollback || true
      fail 'init verification failed; do not mark this firmware supported. Inspect restoration output.'
    fi
    echo 'Plan B installed. Perform receiver, audio and reboot acceptance on the device.'
    ;;
  rollback) [ "$#" = 0 ] || fail 'unexpected arguments'; ensure_rw; device rollback;;
  uninstall)
    for arg in "$@"; do case "$arg" in --clear-config|--clear-logs|--clear-auth) ;; *) fail 'unknown cleanup option';; esac; done
    ensure_rw; device uninstall "$@";;
  status|start|stop|restart) [ "$#" = 0 ] || fail 'unexpected arguments'; device "$COMMAND";;
  logs) [ "$#" -le 1 ] || fail 'too many arguments'; component=${1:-supervisor}; case "$component" in sps|nqptp|install|supervisor) device logs "$component";; *) fail 'invalid component';; esac;;
  config-pull)
    [ "$#" = 1 ] || fail 'config-pull requires a local destination file'
    "$ADB" -s "$SERIAL" exec-out /system/bin/sh "$STAGE/device-install.sh" "$HOST_APP" config-pull > "$1.next" || { echo 'Download failed; destination was not replaced' >&2; exit 1; }
    mv -f "$1.next" "$1";;
  config-push)
    [ "$#" -ge 1 ] && [ "$#" -le 3 ] || fail 'config-push requires FILE [SHA256|current] [yes|no]'
    [ -f "$1" ] || fail 'local configuration not found'
    expected=${2:-current}; apply=${3:-no}
    if [ "$expected" != current ]; then [ "${#expected}" = 64 ] || fail 'SHA256 must have 64 hex digits'; case "$expected" in *[!0-9a-f]*) fail 'invalid SHA256';; esac; fi
    case "$apply" in yes|no) ;; *) fail 'apply must be yes or no';; esac
    "$ADB" -s "$SERIAL" push "$1" "$STAGE/candidate.conf" >/dev/null
    device config-push "$expected" "$apply";;
esac
