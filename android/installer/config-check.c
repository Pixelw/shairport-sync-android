/* SPDX-License-Identifier: MIT */
#include <libconfig.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "process-lock.h"
#include <math.h>
#include <strings.h>

/* 与 SPS 读取配置时的类型、枚举及范围保持一致，在停服前报告错误。 */
static int validate_values(config_t *cfg) {
  static const struct {
    const char *key;
    const char *choices[6];
  } enums[] = {
    {"general.volume_control_profile", {"standard", "flat", "dasl_tapered"}},
    {"general.playback_mode", {"stereo", "mono", "reverse stereo", "both left", "both right"}},
    {"general.ignore_volume_control", {"yes", "no"}},
    {"sessioncontrol.allow_session_interruption", {"yes", "no"}},
    {"diagnostics.statistics", {"yes", "no"}},
    {"diagnostics.log_show_time_since_startup", {"yes", "no"}},
    {"diagnostics.log_show_time_since_last_message", {"yes", "no"}},
    {"diagnostics.log_show_file_and_line", {"yes", "no"}}
  };
  for (size_t i = 0; i < sizeof(enums)/sizeof(*enums); i++) {
    config_setting_t *item = config_lookup(cfg, enums[i].key);
    if (!item) continue;
    const char *v = config_setting_get_string(item);
    int valid = 0;
    for (int j = 0; v && enums[i].choices[j]; j++)
      if (!strcasecmp(v, enums[i].choices[j])) valid = 1;
    if (!valid) {
      fprintf(stderr, "line %d: invalid %s\n", config_setting_source_line(item), enums[i].key);
      return 0;
    }
  }
  static const struct { const char *key; int type; double min, max; } ranges[] = {
    {"general.volume_range_db", CONFIG_TYPE_INT, 30, 150},
    {"diagnostics.log_verbosity", CONFIG_TYPE_INT, 0, 3},
    {"general.audio_backend_buffer_desired_length_in_seconds", CONFIG_TYPE_FLOAT, 0, INFINITY},
    {"general.audio_backend_latency_offset_in_seconds", CONFIG_TYPE_FLOAT, -INFINITY, INFINITY},
    {"general.volume_max_db", CONFIG_TYPE_FLOAT, -INFINITY, INFINITY},
    {"general.drift_tolerance_in_seconds", CONFIG_TYPE_FLOAT, 0, INFINITY},
    {"general.resync_threshold_in_seconds", CONFIG_TYPE_FLOAT, 0, INFINITY},
    {"sessioncontrol.active_state_timeout", CONFIG_TYPE_FLOAT, 0, INFINITY},
    {"sessioncontrol.session_timeout", CONFIG_TYPE_INT, 0, INFINITY}
  };
  for (size_t i = 0; i < sizeof(ranges)/sizeof(*ranges); i++) {
    config_setting_t *item = config_lookup(cfg, ranges[i].key);
    if (!item) continue;
    double v = ranges[i].type == CONFIG_TYPE_INT ? config_setting_get_int(item) : config_setting_get_float(item);
    if (config_setting_type(item) != ranges[i].type || !isfinite(v) || v < ranges[i].min ||
        v > ranges[i].max || (!strcmp(ranges[i].key, "sessioncontrol.session_timeout") && v && v < 60)) {
      fprintf(stderr, "line %d: invalid %s type or range\n", config_setting_source_line(item), ranges[i].key);
      return 0;
    }
  }
  config_setting_t *sync = config_lookup(cfg, "android.sync_system_volume");
  if (sync && config_setting_type(sync) != CONFIG_TYPE_BOOL) {
    fprintf(stderr, "line %d: android.sync_system_volume must be boolean\n", config_setting_source_line(sync));
    return 0;
  }
  return 1;
}
/* 无音频、网络或认证材料副作用的受管理配置校验入口。 */
int main(int argc, char **argv) {
  if (argc >= 2 && !strcmp(argv[1], "--lock-run"))
    return sps_lock_run("/data/adb/shairport-sync-android", argc, argv);
  /* 使用 rename 系统调用原子切换目录符号链接，避免旧版 mv 跟随目标目录。 */
  if (argc == 4 && !strcmp(argv[1], "--activate")) {
    if (strcmp(argv[3], "/data/adb/shairport-sync-android/current") ||
        (strcmp(argv[2], "/data/adb/shairport-sync-android/current.next") &&
         strcmp(argv[2], "/data/adb/shairport-sync-android/current.recover"))) return 2;
    if (rename(argv[2], argv[3])) { perror("activate"); return 1; }
    return 0;
  }
  int plan_b = argc == 3 && !strcmp(argv[1], "--plan-b");
  if (argc != 2 && !plan_b) return 2;
  FILE *f = fopen(argv[plan_b ? 2 : 1], "rb"); if (!f) { perror("config"); return 1; }
  char *text = calloc(262146, 1); if (!text) { fclose(f); return 1; } size_t n = fread(text, 1, 262145, f); fclose(f);
  if (n > 262144 || memchr(text, 0, n)) { fprintf(stderr, "line 1: configuration too large or contains NUL\n"); free(text); return 1; }
  if (strstr(text, "@include") || strstr(text, "${")) { fprintf(stderr, "line 1: managed configuration does not support includes or environment expansion\n"); free(text); return 1; }
  config_t cfg; config_init(&cfg);
  if (!config_read_string(&cfg, text)) {
    fprintf(stderr, "line %d: %s\n", config_error_line(&cfg), config_error_text(&cfg)); config_destroy(&cfg); free(text); return 1;
  }
  /* Plan B 只接受明确的数据项，禁止经上游配置重新引入 root 命令或任意文件写入。 */
  if (plan_b) {
    const char *allowed[] = {
      "general.name", "general.service_type", "general.output_backend", "general.mdns_backend", "general.port",
      "general.volume_control_profile", "general.volume_range_db", "general.volume_max_db",
      "general.audio_backend_buffer_desired_length_in_seconds", "general.audio_backend_latency_offset_in_seconds",
      "general.drift_tolerance_in_seconds",
      "general.resync_threshold_in_seconds", "general.playback_mode", "general.ignore_volume_control",
      "android.sync_system_volume", "sessioncontrol.active_state_timeout", "sessioncontrol.session_timeout",
      "sessioncontrol.allow_session_interruption", "diagnostics.log_verbosity", "diagnostics.statistics",
      "diagnostics.log_show_time_since_startup", "diagnostics.log_show_time_since_last_message", "diagnostics.log_show_file_and_line"
    };
    config_setting_t *root = config_root_setting(&cfg);
    for (int i=0;i<config_setting_length(root);i++) {
      config_setting_t *group = config_setting_get_elem(root,i);
      if (config_setting_type(group) != CONFIG_TYPE_GROUP) {
        fprintf(stderr,"line %d: Plan B configuration requires named groups\n",config_setting_source_line(group)); config_destroy(&cfg); free(text); return 1;
      }
      for (int j=0;j<config_setting_length(group);j++) {
        config_setting_t *item=config_setting_get_elem(group,j); char key[256];
        snprintf(key,sizeof(key),"%s.%s",config_setting_name(group),config_setting_name(item)); int ok=0;
        for(size_t k=0;k<sizeof(allowed)/sizeof(allowed[0]);k++) if(!strcmp(key,allowed[k]))ok=1;
        if(!ok || config_setting_type(item)==CONFIG_TYPE_GROUP || config_setting_type(item)==CONFIG_TYPE_LIST || config_setting_type(item)==CONFIG_TYPE_ARRAY) {
          fprintf(stderr,"line %d: %s is not supported by restricted Plan B configuration\n",config_setting_source_line(item),key); config_destroy(&cfg); free(text); return 1;
        }
      }
    }
  }
  free(text); const char *value;
  const char *keys[] = {"general.output_backend", "general.mdns_backend", "general.service_type"};
  const char *required[] = {"aaudio", "dns-sd", "airplay2"};
  for (int i=0;i<3;i++) {
    config_setting_t *setting = config_lookup(&cfg, keys[i]);
    if (setting && (!config_lookup_string(&cfg, keys[i], &value) || strcmp(value, required[i]))) {
      fprintf(stderr, "line %d: %s must be %s in managed mode\n", config_setting_source_line(setting), keys[i], required[i]); config_destroy(&cfg); return 1;
    }
  }
  if (!validate_values(&cfg)) { config_destroy(&cfg); return 1; }
  config_setting_t *port = config_lookup(&cfg, "general.port");
  if (port && (config_setting_type(port) != CONFIG_TYPE_INT || config_setting_get_int(port)<1024 || config_setting_get_int(port)>65535)) {
    fprintf(stderr,"line %d: general.port must be 1024..65535\n",config_setting_source_line(port)); config_destroy(&cfg); return 1;
  }
  /* Plan B 的管理及双向桥接端口不能被 RTSP 复用，避免仅 IPv6 绑定成功掩盖冲突。 */
  if (plan_b && port && config_setting_get_int(port)>=19720 && config_setting_get_int(port)<=19722) {
    fprintf(stderr,"line %d: general.port conflicts with reserved Plan B control ports 19720..19722\n",config_setting_source_line(port));
    config_destroy(&cfg); return 1;
  }
  if (config_lookup_string(&cfg, "general.name", &value)) printf("%s\n",value); else puts("Shairport Sync");
  config_destroy(&cfg); return 0;
}
