/* SPDX-License-Identifier: MIT
 * Copyright (c) 2026 Pixelw and contributors
 * 一个前台 root 进程同时提供管理接口和回收原生子进程；不启动常驻 shell。
 */
#define _GNU_SOURCE

#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/tcp.h>
#include <openssl/crypto.h>
#include <openssl/hmac.h>
#include <openssl/rand.h>
#include <openssl/sha.h>
#include <plist/plist.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/file.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#ifdef __ANDROID__
                                                                                                                        #include <sys/system_properties.h>
#include <sys/xattr.h>
#endif
#ifndef SPS_ROOT
#define SPS_ROOT "/data/adb/shairport-sync-android"
#endif
#ifndef SPS_IPC
#define SPS_IPC "/dev/shairport-sync-android-ipc"
#endif
#ifndef SPS_PORT
#define SPS_PORT 19722
#endif
#define LIMIT (512U * 1024U)
#define LOG_LIMIT (256U * 1024U)
#define MAGIC 0x53504d31U
#ifndef SPS_BOOT_ID
#define SPS_BOOT_ID "/proc/sys/kernel/random/boot_id"
#endif
static pthread_mutex_t operation_lock = PTHREAD_MUTEX_INITIALIZER, state_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t log_lock = PTHREAD_MUTEX_INITIALIZER;
static volatile sig_atomic_t stopping;
static int clients, desired, boot_enabled, retries, broken;
static int64_t retry_at, healthy_since;
static int initial_start;
static int wake_pipe[2] = {-1, -1};

/* 仅写入唤醒字节，状态由主循环持锁读取。 */
static void wake_monitor(int sig) {
    (void)sig;
    int saved = errno;
    char byte = 1;
    ssize_t n;
    do { n = write(wake_pipe[1], &byte, 1); } while (n < 0 && errno == EINTR);
    errno = saved;
}
static unsigned char manager_key[32];
static char version[160], last_error[512];
typedef struct {
    pid_t pid;
    int pipe;
    const char *name;
    int exit_code;
} child_t;
static child_t sps = {.pipe=-1, .name="sps"}, nq = {.pipe=-1, .name="nqptp"};

static int64_t millis(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

static void nap(int ms) {
    struct timespec t = {ms / 1000, (ms % 1000) * 1000000L};
    nanosleep(&t, NULL);
}

static void path(char *out, size_t n, const char *leaf) {
    snprintf(out, n, "%s/%s", SPS_ROOT, leaf);
}

/* Android Plan B 在每次打开和原子替换前核对标签，主机回归沿用 POSIX 路径。 */
static int label_matches(int fd, const char *expected) {
#ifdef __ANDROID__
                                                                                                                            char value[256];ssize_t n=fgetxattr(fd,"security.selinux",value,sizeof(value)-1);
  if(n<0||n>=(ssize_t)sizeof(value))return 0;value[n]=0;return !strcmp(value,expected);
#else
    (void) fd;
    (void) expected;
    return 1;
#endif
}

static const char *expected_file_label(const char *p) {
    if (!strncmp(p, SPS_ROOT "/auth/", sizeof(SPS_ROOT "/auth/") - 1))
        return "u:object_r:sps_manager_auth_file:s0";
    if (!strncmp(p, SPS_ROOT "/versions/", sizeof(SPS_ROOT "/versions/") - 1) ||
        !strncmp(p, SPS_ROOT "/current/", sizeof(SPS_ROOT "/current/") - 1)) {
        const char *leaf = strrchr(p, '/');
        if (leaf && (!strcmp(leaf + 1, "shairport-sync") || !strcmp(leaf + 1, "nqptp") ||
                     !strcmp(leaf + 1, "config-check")))
            return "u:object_r:sps_receiver_exec:s0";
    }
    return "u:object_r:sps_manager_data_file:s0";
}

static int private_dir(const char *p) {
    struct stat st;
    if (lstat(p, &st)) { if (errno != ENOENT || mkdir(p, 0700) || lstat(p, &st))return -1; }
    if (!S_ISDIR(st.st_mode) || st.st_uid != geteuid() || (st.st_mode & 0777) != 0700)return -1;
    int fd = open(p, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0)return -1;
    const char *label = !strcmp(p, SPS_IPC) ? "u:object_r:sps_manager_runtime_file:s0" : !strcmp(p,
                                                                                                 SPS_ROOT "/auth")
                                                                                         ? "u:object_r:sps_manager_auth_file:s0"
                                                                                         : "u:object_r:sps_manager_data_file:s0";
    int ok = label_matches(fd, label);
    close(fd);
    return ok ? 0 : -1;
}

static int safe_open(const char *p, int flags, mode_t mode) {
    int fd = open(p, flags | O_NOFOLLOW | O_CLOEXEC, mode);
    struct stat st;
    if (fd < 0)return -1;
    if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_uid != geteuid() || st.st_nlink != 1 ||
        (st.st_mode & 0022) || !label_matches(fd, expected_file_label(p))) {
        close(fd);
        errno = EACCES;
        return -1;
    }
    return fd;
}

static char *read_file(const char *leaf, size_t max, size_t *length) {
    char p[4096];
    path(p, sizeof(p), leaf);
    int fd = safe_open(p, O_RDONLY, 0);
    if (fd < 0)return NULL;
    struct stat st;
    if (fstat(fd, &st) || st.st_size < 0 || (uint64_t) st.st_size > max) {
        close(fd);
        return NULL;
    }
    size_t n = (size_t) st.st_size;
    char *s = calloc(n + 1, 1);
    if (!s) {
        close(fd);
        return NULL;
    }
    size_t done = 0;
    while (done < n) {
        ssize_t r = read(fd, s + done, n - done);
        if (r <= 0) {
            free(s);
            close(fd);
            return NULL;
        }
        done += (size_t) r;
    }
    close(fd);
    if (length)*length = n;
    return s;
}

static int atomic_write(const char *leaf, const void *data, size_t n) {
    char p[4096], tmp[4096];
    path(p, sizeof(p), leaf);
    if (snprintf(tmp, sizeof(tmp), "%s.next", p) >= (int) sizeof(tmp))return -1;
    int fd = safe_open(tmp, O_WRONLY | O_CREAT | O_EXCL, 0600);
    if (fd < 0 && errno == EEXIST) {
        int old = safe_open(tmp, O_RDONLY, 0);
        if (old >= 0) {
            close(old);
            if (!unlink(tmp))fd = safe_open(tmp, O_WRONLY | O_CREAT | O_EXCL, 0600);
        }
    }
    if (fd < 0)return -1;
    size_t done = 0;
    int ok = 0;
    while (done < n) {
        ssize_t r = write(fd, (const char *) data + done, n - done);
        if (r <= 0) {
            ok = -1;
            break;
        }
        done += (size_t) r;
    }
    if (fsync(fd))ok = -1;
    close(fd);
    if (!ok && rename(tmp, p))ok = -1;
    if (ok)unlink(tmp);
    char parent[4096];
    strcpy(parent, p);
    char *slash = strrchr(parent, '/');
    if (slash) {
        *slash = 0;
        int d = open(parent, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        if (d >= 0) {
            if (fsync(d))ok = -1;
            close(d);
        }
    }
    return ok;
}

static int write_text(const char *leaf, const char *s) { return atomic_write(leaf, s, strlen(s)); }

static void hash_bytes(const void *s, size_t n, char out[65]) {
    unsigned char d[32];
    SHA256(s, n, d);
    for (int i = 0; i < 32; i++)sprintf(out + i * 2, "%02x", d[i]);
    out[64] = 0;
}

static void log_bytes(const char *component, const void *data, size_t n) {
    pthread_mutex_lock(&log_lock);
    char leaf[80], p[4096], old[4096];
    snprintf(leaf, sizeof(leaf), "logs/%s.log", component);
    path(p, sizeof(p), leaf);
    snprintf(old, sizeof(old), "%s.1", p);
    int fd = safe_open(p, O_WRONLY | O_CREAT | O_APPEND, 0600);
    if (fd < 0)goto done;
    struct stat st;
    if (!fstat(fd, &st) && (size_t) st.st_size + n > LOG_LIMIT) {
        close(fd);
        if (rename(p, old))goto done;
        fd = safe_open(p, O_WRONLY | O_CREAT | O_EXCL, 0600);
        if (fd < 0)goto done;
    }
    const char *bytes = data;
    while (n) {
        ssize_t r = write(fd, bytes, n);
        if (r <= 0)break;
        bytes += r;
        n -= (size_t) r;
    }
    close(fd);
    done:
    pthread_mutex_unlock(&log_lock);
}

static void event(const char *component, const char *text, int code) {
    char line[768];
    time_t now = time(NULL);
    struct tm t;
    localtime_r(&now, &t);
    char stamp[40];
    strftime(stamp, sizeof(stamp), "%Y-%m-%d %H:%M:%S", &t);
    int n = snprintf(line, sizeof(line), "%s [%s] %s exit=%d\n", stamp, component, text, code);
    log_bytes("supervisor", line, (size_t) n);
}

static int transfer(int fd, void *buf, size_t n, int writing, int64_t deadline) {
    size_t done = 0;
    while (done < n) {
        int64_t left = deadline - millis();
        if (left <= 0)return -1;
        struct pollfd p = {fd, writing ? POLLOUT : POLLIN, 0};
        int r = poll(&p, 1, left > 1000 ? 1000 : (int) left);
        if (r < 0 && errno == EINTR)continue;
        if (r < 0)return -1;
        if (!r)continue;
        if (p.revents & (POLLERR | POLLNVAL))return -1;
        ssize_t got = writing ? send(fd, (char *) buf + done, n - done, MSG_NOSIGNAL) : recv(fd,
                                                                                             (char *) buf +
                                                                                             done,
                                                                                             n -
                                                                                             done,
                                                                                             0);
        if (got <= 0) {
            if (got < 0 && (errno == EINTR || errno == EAGAIN))continue;
            return -1;
        }
        done += (size_t) got;
    }
    return 0;
}

static int authenticate(int fd, int server) {
    unsigned char own[32], peer[32], text[65], proof[32], expected[32];
    unsigned int len;
    int64_t until = millis() + 1500;
    if (RAND_bytes(own, 32) != 1)return -1;
    if (server) {
        if (transfer(fd, own, 32, 1, until) || transfer(fd, peer, 32, 0, until))return -1;
        memcpy(text, own, 32);
        memcpy(text + 32, peer, 32);
    }
    else {
        if (transfer(fd, peer, 32, 0, until) || transfer(fd, own, 32, 1, until))return -1;
        memcpy(text, peer, 32);
        memcpy(text + 32, own, 32);
    }
    text[64] = 'M';
    HMAC(EVP_sha256(), manager_key, 32, text, 65, expected, &len);
    if (server) {
        if (transfer(fd, proof, 32, 0, until) || CRYPTO_memcmp(proof, expected, 32))
            return -1;
        text[64] = 'S';
        HMAC(EVP_sha256(), manager_key, 32, text, 65, proof, &len);
        return transfer(fd, proof, 32, 1, until);
    }
    if (transfer(fd, expected, 32, 1, until))return -1;
    text[64] = 'S';
    HMAC(EVP_sha256(), manager_key, 32, text, 65, expected, &len);
    return transfer(fd, proof, 32, 0, until) || CRYPTO_memcmp(proof, expected, 32) ? -1 : 0;
}

static int frame(int fd, char **data, uint32_t *n, int writing) {
    uint32_t h[2] = {htonl(MAGIC), htonl(*n)};
    int64_t until = millis() + (writing ? 10000 : 5000);
    if (transfer(fd, h, 8, writing, until))return -1;
    if (!writing) {
        if (ntohl(h[0]) != MAGIC || ntohl(h[1]) > LIMIT || !ntohl(h[1]))return -1;
        *n = ntohl(h[1]);
        *data = calloc(*n + 1, 1);
        if (!*data)return -1;
    }
    return transfer(fd, *data, *n, writing, until);
}

static char *string(plist_t p, const char *key) {
    char *s = NULL;
    plist_t v = plist_dict_get_item(p, key);
    if (v && plist_get_node_type(v) == PLIST_STRING) {
        uint64_t n = 0;
        const char *raw = plist_get_string_ptr(v, &n);
        if (raw && !memchr(raw, 0, (size_t) n))plist_get_string_val(v, &s);
    }
    return s;
}

static int valid_name(const char *s) {
    size_t len = strlen(s);
    if (len > 63)return 0;
    for (size_t i = 0; i < len;) {
        unsigned c = (unsigned char) s[i++];
        if (c < 32 || c == 127)return 0;
        if (c < 128)continue;
        unsigned v;
        int count;
        if (c >= 0xc2 && c <= 0xdf) {
            v = c & 31;
            count = 1;
        }
        else if (c >= 0xe0 && c <= 0xef) {
            v = c & 15;
            count = 2;
        }
        else if (c >= 0xf0 && c <= 0xf4) {
            v = c & 7;
            count = 3;
        }
        else return 0;
        int remaining = count;
        while (remaining--) {
            if (i >= len || ((unsigned char) s[i] & 0xc0) != 0x80)return 0;
            v = (v << 6) | ((unsigned char) s[i++] & 63);
        }
        if ((count == 2 && v < 0x800) || (count == 3 && v < 0x10000) || v > 0x10ffff ||
            (v >= 0xd800 && v <= 0xdfff) || (v >= 0x80 && v <= 0x9f))
            return 0;
    }
    return 1;
}

static int integrity(void) {
    char current[4096], resolved[4096];
    path(current, sizeof(current), "current");
    if (!realpath(current, resolved))return -1;
    char prefix[4096];
    path(prefix, sizeof(prefix), "versions/");
    if (strncmp(resolved, prefix, strlen(prefix)))return -1;
    const char *name = resolved + strlen(prefix);
    if (!*name || strchr(name, '/') || strlen(name) >= sizeof(version))return -1;
    strcpy(version, name);
    size_t length;
    char *manifest = read_file("current/SHA256SUMS", 16384, &length);
    if (!manifest)return -1;
    const char *required[] = {"shairport-sync", "nqptp", "config-check", "manager.sh",
                              "default.conf"};
    int count = 0;
    char *save = NULL;
    for (char *line = strtok_r(manifest, "\n", &save); line; line = strtok_r(NULL, "\n", &save)) {
        char expected[65], file[80], extra;
        if (sscanf(line, "%64[0-9a-f]  %79s %c", expected, file, &extra) != 2 ||
            strlen(expected) != 64) {
            free(manifest);
            return -1;
        }
        int index = -1;
        for (int i = 0; i < 5; i++)if (!strcmp(file, required[i]))index = i;
        if (index < 0 || (count & (1 << index))) {
            free(manifest);
            return -1;
        }
        count |= 1 << index;
        char p[4096];
        snprintf(p, sizeof(p), "%s/%s", resolved, file);
        int fd = safe_open(p, O_RDONLY, 0);
        if (fd < 0) {
            free(manifest);
            return -1;
        }
        SHA256_CTX hash;
        SHA256_Init(&hash);
        char bytes[8192];
        ssize_t n;
        while ((n = read(fd, bytes, sizeof(bytes))) > 0)SHA256_Update(&hash, bytes, (size_t) n);
        close(fd);
        unsigned char digest[32];
        SHA256_Final(digest, &hash);
        char actual[65];
        for (int i = 0; i < 32; i++)sprintf(actual + i * 2, "%02x", digest[i]);
        actual[64] = 0;
        if (n < 0 || strcmp(expected, actual)) {
            free(manifest);
            return -1;
        }
    }
    free(manifest);
    return count == 31 ? 0 : -1;
}

static int validate_config(const char *leaf, char *error, size_t capacity) {
    char bin[4096], candidate[4096];
    path(bin, sizeof(bin), "current/config-check");
    path(candidate, sizeof(candidate), leaf);
    int pipes[2];
    if (pipe2(pipes, O_CLOEXEC | O_NONBLOCK))return -1;
    pid_t pid = fork();
    if (pid < 0) {
        close(pipes[0]);
        close(pipes[1]);
        return -1;
    }
    if (!pid) {
        fcntl(pipes[1], F_SETFL, 0);
        dup2(pipes[1], 1);
        dup2(pipes[1], 2);
        close(pipes[0]);
        close(pipes[1]);
        execl(bin, bin, "--plan-b", candidate, (char *) NULL);
        _exit(126);
    }
    close(pipes[1]);
    int status = 0, ended = 0;
    size_t used = 0;
    int64_t until = millis() + 5000;
    while (millis() < until) {
        char data[1024];
        ssize_t n = read(pipes[0], data, sizeof(data));
        if (n > 0 && used < capacity - 1) {
            size_t take = (size_t) n < capacity - 1 - used ? (size_t) n : capacity - 1 - used;
            memcpy(error + used, data, take);
            used += take;
        }
        pid_t w = waitpid(pid, &status, WNOHANG);
        if (w == pid) {
            ended = 1;
            while ((n = read(pipes[0], data, sizeof(data))) > 0 && used < capacity - 1) {
                size_t take = (size_t) n < capacity - 1 - used ? (size_t) n : capacity - 1 - used;
                memcpy(error + used, data, take);
                used += take;
            }
            break;
        }
        nap(10);
    }
    if (!ended) {
        kill(pid, SIGKILL);
        waitpid(pid, &status, 0);
        snprintf(error, capacity, "configuration validation timed out");
    }
    else error[used] = 0;
    close(pipes[0]);
    return ended && WIFEXITED(status) && WEXITSTATUS(status) == 0 ? 0 : -1;
}

static int spawn_child(child_t *child) {
    char bin[4096], conf[4096], auth[4096];
    snprintf(bin, sizeof(bin), "%s/current/%s", SPS_ROOT,
             child == &sps ? "shairport-sync" : "nqptp");
    path(conf, sizeof(conf), "config/shairport-sync.conf");
    path(auth, sizeof(auth), "auth/bridge.key");
    size_t n = 0;
    char *name = read_file("config/name", 63, &n);
    if (name && !valid_name(name)) {
        free(name);
        return -1;
    }
    extern char **environ;
    size_t environment_count = 0;
    while (environ[environment_count])environment_count++;
    char **environment = calloc(environment_count + 5, sizeof(char *));
    char ipc_env[4096], auth_env[4096], name_env[128];
    if (!environment) {
        free(name);
        return -1;
    }
    snprintf(ipc_env, sizeof(ipc_env), "SPS_IPC_DIRECTORY=%s", SPS_IPC);
    snprintf(auth_env, sizeof(auth_env), "SPS_AUTH_FILE=%s", auth);
    snprintf(name_env, sizeof(name_env), "SPS_LITERAL_NAME=%s", name ? name : "");
    size_t environment_used = 0;
    for (size_t i = 0; i < environment_count; i++)
        if (strncmp(environ[i], "SPS_READY_FD=", 13) &&
            strncmp(environ[i], "SPS_IPC_DIRECTORY=", 18) &&
            strncmp(environ[i], "SPS_AUTH_FILE=", 14) &&
            strncmp(environ[i], "SPS_LITERAL_NAME=", 17))
            environment[environment_used++] = environ[i];
    environment[environment_used++] = ipc_env;
    environment[environment_used++] = auth_env;
    environment[environment_used++] = name_env;
    environment[environment_used++] = "SPS_READY_FD=3";
    char *nq_args[] = {bin, "--log-output=stderr", "--reset-ipc", NULL};
    char *sps_args[] = {bin, "--log-output=stderr", "-c", conf, "--name", name, NULL};
    if (!name || !*name)sps_args[4] = NULL;
    int pipes[2];
    if (pipe2(pipes, O_CLOEXEC | O_NONBLOCK)) {
        free(environment);
        free(name);
        return -1;
    }
    int ready[2];
    if (pipe2(ready, O_CLOEXEC | O_NONBLOCK)) {
        close(pipes[0]); close(pipes[1]);
        free(environment); free(name);
        return -1;
    }
    pthread_mutex_lock(&state_lock);
    pid_t pid = fork();
    if (!pid) {
        signal(SIGTERM, SIG_DFL);
        signal(SIGINT, SIG_DFL);
        signal(SIGPIPE, SIG_DFL);
        fcntl(pipes[1], F_SETFL, 0);
        dup2(pipes[1], 1);
        dup2(pipes[1], 2);
        close(pipes[0]);
        close(pipes[1]);
        close(ready[0]);
        if (dup2(ready[1], 3) < 0 || fcntl(3, F_SETFD, 0)) _exit(126);
        if (ready[1] != 3) close(ready[1]);
        execve(bin, child == &nq ? nq_args : sps_args, environment);
        _exit(126);
    }
    if (pid > 0) {
        child->pid = pid;
        child->pipe = pipes[0];
        child->exit_code = 0;
    }
    pthread_mutex_unlock(&state_lock);
    close(pipes[1]);
    if (pid < 0)close(pipes[0]);
    free(environment);
    free(name);
    close(ready[1]);
    int result = -1;
    if (pid > 0) {
        wake_monitor(0);
        struct pollfd fd = {ready[0], POLLIN, 0};
        int64_t end = millis() + (child == &nq ? 2500 : 4000);
        while (!stopping) {
            int left = (int)(end - millis());
            if (left <= 0) break;
            int r = poll(&fd, 1, left);
            if (r < 0 && errno == EINTR) continue;
            char byte;
            if (r > 0 && read(fd.fd, &byte, 1) == 1 && byte == 'R') result = 0;
            break;
        }
    }
    close(ready[0]);
    if (result) snprintf(last_error, sizeof(last_error), "%s startup failed or timed out", child->name);
    return result;
}

static int alive(child_t *child) {
    pthread_mutex_lock(&state_lock);
    int yes = child->pid > 0;
    pthread_mutex_unlock(&state_lock);
    return yes;
}

static int terminate(child_t *child) {
    pthread_mutex_lock(&state_lock);
    pid_t p = child->pid;
    if (p > 0)kill(p, SIGTERM);
    pthread_mutex_unlock(&state_lock);
    int64_t until = millis() + 12000;
    while (alive(child) && millis() < until)nap(20);
    if (alive(child)) {
        snprintf(last_error, sizeof(last_error), "%s did not stop; no automatic SIGKILL",
                 child->name);
        return -1;
    }
    return 0;
}

static int stop_pair(void) {
    if (terminate(&sps))return -1;
    return terminate(&nq);
}

static int bridge_ready(void) {
#ifdef __ANDROID__
                                                                                                                            pthread_mutex_lock(&state_lock);pid_t pid=sps.pid;pthread_mutex_unlock(&state_lock);
  if(pid<=0)return 0;
  FILE *f=fopen("/proc/net/tcp","r");if(!f)return 0;char line[512];unsigned long inode=0;
  while(fgets(line,sizeof(line),f)){unsigned long found=0;char local[80],remote[80],state[8];
    if(sscanf(line," %*u: %79s %79s %7s",local,remote,state)==3&&!strcmp(local,"0100007F:4D08")&&!strcmp(state,"0A")&&
       sscanf(line," %*u: %*s %*s %*s %*s %*s %*s %*s %*s %lu",&found)==1){inode=found;break;}}
  fclose(f);
  if(!inode)return 0;
  for(int i=0;i<512;i++){char p[100],link[100];snprintf(p,sizeof(p),"/proc/%ld/fd/%d",(long)pid,i);ssize_t n=readlink(p,link,sizeof(link)-1);if(n>0){link[n]=0;char expected[100];snprintf(expected,sizeof(expected),"socket:[%lu]",inode);if(!strcmp(link,expected))return 1;}}
  return 0;
#else
    return alive(&sps);
#endif
}

static int start_pair(void) {
    if (alive(&sps) && alive(&nq))return 0;
    if (stop_pair())return -1;
    if (integrity()) {
        snprintf(last_error, sizeof(last_error), "native package integrity failure");
        return -1;
    }
    char check[4096];
    if (validate_config("config/shairport-sync.conf", check, sizeof(check))) {
        snprintf(last_error, sizeof(last_error), "configuration invalid: %.450s", check);
        return -1;
    }
    if (private_dir(SPS_IPC)) {
        snprintf(last_error, sizeof(last_error), "unsafe tmpfs IPC directory");
        return -1;
    }
#ifdef __ANDROID__
                                                                                                                            char request[32];snprintf(request,sizeof(request),"%lld",(long long)millis());
  if(__system_property_set("sys.sps_android.mdns_start",request)){
    snprintf(last_error,sizeof(last_error),"fixed mdnsd start request denied");return -1;
  }
#endif
    if (spawn_child(&nq) || !alive(&nq) || spawn_child(&sps)) {
        stop_pair();
        return -1;
    }
    if (!alive(&sps) || !alive(&nq) || !bridge_ready()) {
        snprintf(last_error, sizeof(last_error),
                 "SPS startup failed or bridge port occupied; inspect sps log");
        stop_pair();
        return -1;
    }
    size_t n;
    char *conf = read_file("config/shairport-sync.conf", 262144, &n);
    if (!conf) { stop_pair(); return -1; }
    char hash[65];
    hash_bytes(conf, n, hash);
    int ok = atomic_write("backup/last-good.conf", conf, n);
    if (!ok) ok = write_text("state/applied-config", hash);
    free(conf);
    char *name = read_file("config/name", 63, NULL);
    if (write_text("state/applied-name", name ? name : ""))ok = -1;
    free(name);
    if (!ok) {
        last_error[0] = 0;
        healthy_since = millis();
        event("supervisor", "receiver ready", 0);
    } else {
        snprintf(last_error, sizeof(last_error), "cannot persist applied configuration");
        stop_pair();
    }
    return ok;
}

/* 独立保存多次后仍以实际运行过的配置为回退点。 */
static int restart_with_rollback(void) {
    size_t n;
    char *previous = read_file("backup/last-good.conf", 262144, &n);
    char *applied = read_file("state/applied-config", 64, NULL);
    char hash[65];
    if (previous) hash_bytes(previous, n, hash);
    int valid = previous && applied && !strcmp(hash, applied);
    free(applied);
    size_t size;
    char *current = read_file("config/shairport-sync.conf", 262144, &size);
    int changed = valid && current && (size != n || memcmp(current, previous, n));
    free(current);
    int result = -1;
    char marker[4096];
    path(marker, sizeof(marker), "state/config-transaction");
    if (changed && (atomic_write("backup/config-save", previous, n) ||
                    write_text("state/config-transaction", "apply"))) {
        snprintf(last_error, sizeof(last_error), "cannot prepare rollback");
        goto done;
    }
    if (stop_pair()) {
        if (changed) unlink(marker);
        goto done;
    }
    result = start_pair();
    if (changed && result) {
        if (stop_pair() || atomic_write("config/shairport-sync.conf", previous, n) || start_pair()) {
            snprintf(last_error, sizeof(last_error), "configuration rollback failed");
            goto done;
        }
        snprintf(last_error, sizeof(last_error), "configuration apply failed; previous configuration restored");
    }
    if (changed) unlink(marker);
done:
    free(previous);
    return result;
}

static int save_desired(int value) {
    if (write_text("state/desired", value ? "running" : "stopped"))return -1;
    desired = value;
    return 0;
}

static char *status_text(void) {
    char *result = calloc(8192, 1);
    if (!result)return NULL;
    char *name = read_file("config/name", 63, NULL), *applied = read_file("state/applied-config",
                                                                          64,
                                                                          NULL), *aname = read_file(
            "state/applied-name", 63, NULL);
    int files_ok = integrity() == 0;
    size_t n;
    char *conf = read_file("config/shairport-sync.conf", 262144, &n);
    char hash[65] = "";
    if (conf)hash_bytes(conf, n, hash);
    free(conf);
    char effective[1024] = "";
    if (name && *name)snprintf(effective, sizeof(effective), "%s", name);
    else {
        char candidate[1024];
        if (!validate_config("config/shairport-sync.conf", candidate, sizeof(candidate)))
            snprintf(effective, sizeof(effective), "%s", candidate);
        effective[strcspn(effective, "\r\n")] = 0;
    }
    pthread_mutex_lock(&state_lock);
    int sp = sps.pid > 0, np = nq.pid > 0, sc = sps.exit_code, nc = nq.exit_code;
    pthread_mutex_unlock(&state_lock);
    snprintf(result, 8192,
             "root=delegated\nframework=PlanB-init\nmanagement=connected\ndesired=%s\nversion=%s\nintegrity=%s\nsps=%s\nnqptp=%s\nspsExit=%d\nnqptpExit=%d\nboot=%s\nconfig=%s\napplied=%s\nname=%s\nappliedName=%s\neffective=%s\nerror=%s",
             desired ? "running" : "stopped", version, files_ok ? "ok" : "damaged",
             sp ? "running" : "stopped", np ? "running" : "stopped", sc, nc,
             boot_enabled ? "on" : "off", hash, applied ? applied : "", name ? name : "",
             aname ? aname : "", effective, last_error);
    free(name);
    free(applied);
    free(aname);
    return result;
}

static char *redacted_log(const char *component) {
    char leaf[80];
    snprintf(leaf, sizeof(leaf), "logs/%s.log", component);
    size_t n;
    char *s = read_file(leaf, LOG_LIMIT, &n);
    if (!s)return strdup("");
    char *out = calloc(131073, 1);
    if (!out) {
        free(s);
        return NULL;
    }
    size_t used = 0;
    char *save = NULL;
    char *begin = s;
    if (n > 131072) {
        begin = s + n - 131072;
        char *newline = strchr(begin, '\n');
        begin = newline ? newline + 1 : s + n;
    }
    for (char *line = strtok_r(begin, "\n", &save); line; line = strtok_r(NULL, "\n", &save)) {
        const char *deny[] = {"auth", "key", "pair", "token", "password", "secret", "metadata",
                              "title", "artist", "album", "sender"};
        int skip = 0;
        for (int i = 0; i < 11; i++)if (strcasestr(line, deny[i]))skip = 1;
        if (skip)continue;
        /* 只导出生命周期与错误行；引号中的设备或媒体文字替换为省略号。 */
        if (!strcasestr(line, "error") && !strcasestr(line, "fail") && !strcasestr(line, "warn") &&
            !strcasestr(line, "exit=") && !strcasestr(line, "ready") &&
            !strcasestr(line, "start") && !strcasestr(line, "stop"))
            continue;
        size_t line_start = used;
        int quote = 0;
        for (char *p = line; *p && used < 131071; p++) {
            if (*p == '"') {
                quote = !quote;
                if (quote && used < 131068) {
                    memcpy(out + used, "...", 3);
                    used += 3;
                }
            }
            else if (!quote && ((unsigned char) *p >= 32 || *p == '\t'))out[used++] = *p;
        }
        if (used >= 131071) {
            used = line_start;
            out[used] = 0;
            break;
        }
        if (used < 131072)out[used++] = '\n';
    }
    free(s);
    return out;
}

static char *execute(plist_t request, char *error, size_t capacity) {
    char *op = string(request, "operation"), *data = string(request, "data"), *expected = string(
            request, "expected"), *component = string(request, "component");
    char *output = NULL;
    int ok = 0;
    if (!op) {
        snprintf(error, capacity, "missing operation");
        goto done;
    }
    if (!strcmp(op, "status")) {
        output = status_text();
        goto done;
    }
    if (!strcmp(op, "read-config")) {
        size_t n;
        char *text = read_file("config/shairport-sync.conf", 262144, &n);
        if (!text) {
            snprintf(error, capacity, "cannot read configuration");
            goto done;
        }
        char hash[65];
        hash_bytes(text, n, hash);
        output = malloc(n + 67);
        if (output)snprintf(output, n + 67, "%s\n%s", hash, text);
        free(text);
        goto done;
    }
    if (!strcmp(op, "logs")) {
        if (!component || (strcmp(component, "sps") && strcmp(component, "nqptp") &&
                           strcmp(component, "supervisor") && strcmp(component, "install"))) {
            snprintf(error, capacity, "unknown log component");
            goto done;
        }
        output = redacted_log(component);
        goto done;
    }
    if (!strcmp(op, "stop")) {
        ok = save_desired(0);
        if (!ok)ok = stop_pair();
    }
    else if (!strcmp(op, "start") || !strcmp(op, "restart")) {
        initial_start = 0;
        retries = 0;
        broken = 0;
        ok = save_desired(1);
        if (!ok) ok = !strcmp(op, "restart") ? restart_with_rollback() : start_pair();
        if (ok) {
            broken = 1;
            retry_at = millis() + 2000;
        }
    } else if (!strcmp(op, "boot")) {
        if (!data || (strcmp(data, "yes") && strcmp(data, "no"))) {
            snprintf(error, capacity, "invalid boot setting");
            goto done;
        }
        ok = write_text("state/boot", !strcmp(data, "yes") ? "on" : "off");
        if (!ok)boot_enabled = !strcmp(data, "yes");
    } else if (!strcmp(op, "name")) {
        if (!data || !valid_name(data)) {
            snprintf(error, capacity,
                     "name requires valid UTF-8, no controls and at most 63 bytes");
            goto done;
        }
        ok = write_text("config/name", data);
    } else if (!strcmp(op, "save-config")) {
        if (!data || strlen(data) > 262144 || !expected || strlen(expected) != 64) {
            snprintf(error, capacity, "invalid configuration request");
            goto done;
        }
        size_t n;
        char *old = read_file("config/shairport-sync.conf", 262144, &n);
        if (!old) {
            snprintf(error, capacity, "cannot read current configuration");
            goto done;
        }
        char hash[65];
        hash_bytes(old, n, hash);
        if (strcmp(hash, expected)) {
            free(old);
            snprintf(error, capacity, "configuration conflict: reload before saving");
            goto done;
        }
        ok = write_text("config/candidate.conf", data);
        if (!ok)ok = validate_config("config/candidate.conf", error, capacity);
        if (ok) {
            if (!*error)snprintf(error, capacity, "cannot stage candidate configuration");
            free(old);
            goto done;
        }
        error[0] = 0;
        char *apply = string(request, "apply");
        int running = alive(&sps);
        int apply_now = apply && !strcmp(apply, "yes") && running;
        free(apply);
        if (write_text("backup/config-save", old) ||
            write_text("state/config-transaction", apply_now ? "apply" : "save")) {
            free(old);
            snprintf(error, capacity, "cannot prepare configuration transaction");
            goto done;
        }
        ok = write_text("config/shairport-sync.conf", data);
        if (!ok && apply_now) {
            ok = stop_pair();
            if (!ok)ok = start_pair();
        }
        int rolled_back = 0;
        if (ok) {
            int restored = atomic_write("config/shairport-sync.conf", old, n);
            if (!restored && apply_now) {
                restored = stop_pair();
                if (!restored)restored = start_pair();
            }
            rolled_back = !restored;
            snprintf(error, capacity, restored
                                      ? "configuration apply failed; rollback failed, inspect supervisor log"
                                      : "configuration apply failed; previous configuration restored");
        }
        free(old);
        char marker[4096];
        path(marker, sizeof(marker), "state/config-transaction");
        if (!ok || rolled_back)unlink(marker);
    } else {
        snprintf(error, capacity, "unsupported operation");
        goto done;
    }
    if (ok && !*error)
        snprintf(error, capacity, "%s", *last_error ? last_error : "operation failed");
    if (!ok && !*error)output = strdup("ok");
    done:
    free(op);
    free(data);
    free(expected);
    free(component);
    if (!output && !*error)snprintf(error, capacity, "allocation failed");
    return output;
}

/* 在第三方 JSON 解析前限制嵌套深度，避免有认证客户端用深层结构耗尽栈。 */
static int bounded_json(const char *text, size_t n) {
    int depth = 0, quoted = 0, escaped = 0;
    for (size_t i = 0; i < n; i++) {
        char c = text[i];
        if (quoted) {
            if (escaped) {
                escaped = 0;
                continue;
            }
            if (c == '\\') {
                escaped = 1;
                continue;
            }
            if (c == '"')quoted = 0;
        }
        else if (c == '"')quoted = 1;
        else if (c == '{' || c == '[') {
            if (++depth > 16)
                return 0;
        }
        else if (c == '}' || c == ']') { if (--depth < 0)return 0; }
    }
    return !quoted && !escaped && !depth;
}

static void *serve_client(void *arg) {
    int fd = (int) (intptr_t) arg;
    char *body = NULL, *json = NULL;
    uint32_t n = 0;
    plist_t request = NULL, response = NULL;
    uint64_t id = 0;
    if (authenticate(fd, 1) || frame(fd, &body, &n, 0))goto done;
    if (memchr(body, 0, n) || !bounded_json(body, n) || plist_from_json(body, n, &request) ||
        !request || plist_get_node_type(request) != PLIST_DICT)
        goto done;
    plist_t item = plist_dict_get_item(request, "id");
    if (!item || plist_get_node_type(item) != PLIST_UINT)goto done;
    plist_get_uint_val(item, &id);
    if (!id)goto done;
    char error[4096] = "", *output = NULL;
    int busy = pthread_mutex_trylock(&operation_lock);
    if (busy)snprintf(error, sizeof(error), "busy: another operation is in progress");
    else {
        output = execute(request, error, sizeof(error));
        pthread_mutex_unlock(&operation_lock);
    }
    response = plist_new_dict();
    plist_dict_set_item(response, "id", plist_new_uint(id));
    plist_dict_set_item(response, "ok", plist_new_bool(!*error));
    plist_dict_set_item(response, "output", plist_new_string(output ? output : ""));
    plist_dict_set_item(response, "error", plist_new_string(error));
    free(output);
    if (!plist_to_json(response, &json, &n, 0)) {
        if (n > LIMIT) {
            free(json);
            json = NULL;
            plist_dict_set_item(response, "ok", plist_new_bool(0));
            plist_dict_set_item(response, "output", plist_new_string(""));
            plist_dict_set_item(response, "error",
                                plist_new_string("response exceeds protocol limit"));
            if (plist_to_json(response, &json, &n, 0))goto done;
        }
        frame(fd, &json, &n, 1);
    }
    done:
    free(body);
    free(json);
    if (request)plist_free(request);
    if (response)plist_free(response);
    close(fd);
    pthread_mutex_lock(&state_lock);
    clients--;
    pthread_mutex_unlock(&state_lock);
    return NULL;
}

static void monitor(child_t *child) {
    pthread_mutex_lock(&state_lock);
    if (child->pipe >= 0) {
        char bytes[4096];
        ssize_t n;
        while ((n = read(child->pipe, bytes, sizeof(bytes))) > 0)
            log_bytes(child->name, bytes, (size_t) n);
    }
    if (child->pid > 0) {
        int status;
        pid_t p = waitpid(child->pid, &status, WNOHANG);
        if (p == child->pid) {
            child->exit_code = WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
            event(child->name, "child exited", child->exit_code);
            child->pid = 0;
            if (child->pipe >= 0) {
                char bytes[4096];
                ssize_t n;
                while ((n = read(child->pipe, bytes, sizeof(bytes))) > 0)
                    log_bytes(child->name, bytes, (size_t) n);
                close(child->pipe);
                child->pipe = -1;
            }
        }
    }
    pthread_mutex_unlock(&state_lock);
}

static void *supervise(void *unused) {
    (void) unused;
    while (!stopping) {
        if (!pthread_mutex_trylock(&operation_lock)) {
            if (desired && alive(&sps) && alive(&nq)) {
                initial_start = 0;
                if (healthy_since && millis() - healthy_since >= 300000) retries = 0;
                broken = 0;
            } else if (desired) {
                healthy_since = 0;
                int64_t now = millis();
                if (!broken) {
                    broken = 1;
                    retry_at = now + 1000;
                }
                if (now >= retry_at) {
                    if (retries >= 3) {
                        save_desired(0);
                        stop_pair();
                        snprintf(last_error, sizeof(last_error), "receiver retry limit reached");
                        event("supervisor", last_error, 1);
                    }
                    else {
                        // 首次开机拉起不消耗故障恢复次数。
                        if (initial_start) initial_start = 0;
                        else retries++;
                        event("supervisor", "receiver start attempt", retries);
                        if (!start_pair()) { broken = 0; }
                        else
                            retry_at = millis() + (1000 << retries);
                    }
                }
            }
            pthread_mutex_unlock(&operation_lock);
        }
        nap(1000);
    }
    return NULL;
}

static void signal_stop(int s) {
    (void) s;
    stopping = 1;
    wake_monitor(s);
}

static int read_key(void) {
    char p[4096];
    path(p, sizeof(p), "auth/manager.key");
    int fd = safe_open(p, O_RDONLY, 0);
    if (fd < 0)return -1;
    struct stat st;
    int ok = !fstat(fd, &st) && st.st_size == 32 && (st.st_mode & 0777) == 0600 &&
             read(fd, manager_key, 32) == 32;
    close(fd);
    return ok ? 0 : -1;
}

static int ctl(int argc, char **argv) {
    if (argc < 3 || read_key())return 2;
    const char *op = argv[2];
    plist_t request = plist_new_dict();
    plist_dict_set_item(request, "id", plist_new_uint(1));
    plist_dict_set_item(request, "operation", plist_new_string(
            !strcmp(op, "config-pull") ? "read-config" : !strcmp(op, "config-push") ? "save-config"
                                                                                    : op));
    if (!strcmp(op, "logs"))
        plist_dict_set_item(request, "component", plist_new_string(
                argc > 3 ? argv[3] : "supervisor"));
    if (!strcmp(op, "boot")) {
        if (argc < 4) {
            plist_free(request);
            return 2;
        }
        plist_dict_set_item(request, "data", plist_new_string(argv[3]));
    }
    if (!strcmp(op, "config-push")) {
        if (argc < 5) {
            plist_free(request);
            return 2;
        }
        char data[262145];
        size_t n = fread(data, 1, sizeof(data), stdin);
        if (n > 262144 || memchr(data, 0, n)) {
            plist_free(request);
            return 2;
        }
        data[n] = 0;
        plist_dict_set_item(request, "data", plist_new_string(data));
        plist_dict_set_item(request, "expected", plist_new_string(argv[3]));
        plist_dict_set_item(request, "apply", plist_new_string(argv[4]));
    }
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_in a = {.sin_family=AF_INET, .sin_port=htons(SPS_PORT), .sin_addr.s_addr=htonl(
            INADDR_LOOPBACK)};
    char *json = NULL, *body = NULL;
    uint32_t n = 0;
    int result = 1;
    if (fd < 0 || connect(fd, (struct sockaddr *) &a, sizeof(a)) || authenticate(fd, 0))goto done;
    if (plist_to_json(request, &json, &n, 0) || frame(fd, &json, &n, 1))goto done;
    /* 配置应用和停止可能等待子进程清理，响应头允许一百秒。 */
    uint32_t h[2];
    if (transfer(fd, h, 8, 0, millis() + 100000) || ntohl(h[0]) != MAGIC ||
        (n = ntohl(h[1])) > LIMIT)
        goto done;
    body = calloc(n + 1, 1);
    if (!body || transfer(fd, body, n, 0, millis() + 10000))goto done;
    plist_t response = NULL;
    if (plist_from_json(body, n, &response) || !response)goto done;
    uint8_t ok = 0;
    plist_get_bool_val(plist_dict_get_item(response, "ok"), &ok);
    char *out = string(response, ok ? "output" : "error");
    if (out) {
        char *text = out;
        if (ok && !strcmp(op, "config-pull")) {
            char *line = strchr(out, '\n');
            if (line)text = line + 1;
        }
        fputs(text, ok ? stdout : stderr);
        if (strcmp(op, "config-pull"))fputc('\n', ok ? stdout : stderr);
        free(out);
    }
    result = ok ? 0 : 1;
    plist_free(response);
    done:
    if (result)fprintf(stderr, "Plan B management operation failed\n");
    if (fd >= 0)close(fd);
    free(json);
    free(body);
    plist_free(request);
    return result;
}

/* 前台运行；init 负责管理进程本身的恢复，根进程直接监管两个接收器子进程。 */
int main(int argc, char **argv) {
    umask(077);
    signal(SIGPIPE, SIG_IGN);
#ifdef __ANDROID__
    if(geteuid()!=0){fprintf(stderr,"root required\n");return 1;}
#endif
    if (argc >= 2 && !strcmp(argv[1], "--ctl"))return ctl(argc, argv);
    if (argc != 1) {
        fprintf(stderr, "unsupported arguments\n");
        return 2;
    }
#ifdef __ANDROID__
                                                                                                                            char domain[128]={0};int context=open("/proc/self/attr/current",O_RDONLY|O_CLOEXEC);
  ssize_t context_length=context<0?-1:read(context,domain,sizeof(domain)-1);if(context>=0)close(context);
  if(context_length<=0||strcmp(domain,"u:r:sps_manager:s0")){fprintf(stderr,"dedicated SELinux domain required\n");return 1;}
#endif
    if (private_dir(SPS_ROOT))return 1;
    const char *dirs[] = {"state", "auth", "logs", "config", "backup", "versions"};
    char p[4096];
    for (int i = 0; i < 6; i++) {
        path(p, sizeof(p), dirs[i]);
        if (private_dir(p))return 1;
    }
    path(p, sizeof(p), "state/manager.lock");
    int lock = safe_open(p, O_RDWR | O_CREAT, 0600);
    if (lock < 0 || flock(lock, LOCK_EX | LOCK_NB)) {
        fprintf(stderr, "manager already running or unsafe lock\n");
        return 1;
    }
    if (read_key() || integrity()) {
        fprintf(stderr, "invalid credentials or native package\n");
        return 1;
    }
    char *transaction = read_file("state/config-transaction", 16, NULL);
    if (transaction) {
        size_t n;
        char *old = read_file("backup/config-save", 262144, &n);
        if (!old || atomic_write("config/shairport-sync.conf", old, n)) {
            free(old);
            free(transaction);
            return 1;
        }
        free(old);
        free(transaction);
        path(p, sizeof(p), "state/config-transaction");
        unlink(p);
        event("supervisor", "recovered interrupted configuration", 0);
    }
    char boot_id[128] = "";
    FILE *boot_file = fopen(SPS_BOOT_ID, "r");
    if (boot_file) {
        fgets(boot_id, sizeof(boot_id), boot_file);
        fclose(boot_file);
    }
    char *previous_boot = read_file("state/boot-id", 127, NULL);
    int same_boot = previous_boot && *boot_id && !strcmp(previous_boot, boot_id);
    free(previous_boot);
    char *boot = read_file("state/boot", 16, NULL), *want = read_file("state/desired", 16, NULL);
    boot_enabled = boot && !strncmp(boot, "on", 2);
    desired = (boot_enabled || same_boot) && want && !strncmp(want, "running", 7);
    initial_start = desired;
    free(boot);
    free(want);
    if (*boot_id && write_text("state/boot-id", boot_id))return 1;
    int server = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    int one = 1;
    setsockopt(server, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in a = {.sin_family=AF_INET, .sin_port=htons(SPS_PORT), .sin_addr.s_addr=htonl(
            INADDR_LOOPBACK)};
    if (server < 0 || bind(server, (struct sockaddr *) &a, sizeof(a)) || listen(server, 4)) {
        perror("management listener");
        return 1;
    }
    if (pipe2(wake_pipe, O_CLOEXEC | O_NONBLOCK)) return 1;
    signal(SIGCHLD, wake_monitor);
    signal(SIGTERM, signal_stop);
    signal(SIGINT, signal_stop);
    event("supervisor", "manager started", 0);
    pthread_t supervisor;
    if (pthread_create(&supervisor, NULL, supervise, NULL))return 1;
    while (!stopping) {
        monitor(&sps);
        monitor(&nq);
        pthread_mutex_lock(&state_lock);
        struct pollfd waiting[] = {{server, POLLIN, 0}, {wake_pipe[0], POLLIN, 0},
                                   {sps.pipe, POLLIN, 0}, {nq.pipe, POLLIN, 0}};
        pthread_mutex_unlock(&state_lock);
        if (poll(waiting, 4, -1) < 0) continue;
        if (waiting[1].revents) {
            char bytes[128];
            while (read(wake_pipe[0], bytes, sizeof(bytes)) > 0) {}
        }
        if (waiting[0].revents & POLLIN) {
            int fd = accept4(server, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
            if (fd >= 0) {
                setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
                pthread_mutex_lock(&state_lock);
                int accept_client = clients < 4;
                if (accept_client)clients++;
                pthread_mutex_unlock(&state_lock);
                if (!accept_client)close(fd);
                else {
                    pthread_t t;
                    if (pthread_create(&t, NULL, serve_client, (void *) (intptr_t) fd)) {
                        close(fd);
                        pthread_mutex_lock(&state_lock);
                        clients--;
                        pthread_mutex_unlock(&state_lock);
                    }
                    else pthread_detach(t);
                }
            }
        }
    }
    close(server);
    /* 继续回收子进程，直到操作线程和监督线程完成，避免停止等待与回收互锁。 */
    while (1) {
        monitor(&sps);
        monitor(&nq);
        pthread_mutex_lock(&state_lock);
        int active = clients;
        pthread_mutex_unlock(&state_lock);
        if (!active && pthread_mutex_trylock(&operation_lock) == 0) {
            pthread_mutex_unlock(&operation_lock);
            break;
        }
        nap(20);
    }
    pthread_join(supervisor, NULL);
    child_t *order[] = {&sps, &nq};
    for (int i = 0; i < 2; i++) {
        pthread_mutex_lock(&state_lock);
        if (order[i]->pid)kill(order[i]->pid, SIGTERM);
        pthread_mutex_unlock(&state_lock);
        int64_t until = millis() + 12000;
        while (alive(order[i]) && millis() < until) {
            monitor(&sps);
            monitor(&nq);
            nap(20);
        }
    }
    event("supervisor", "manager stopped", 0);
    OPENSSL_cleanse(manager_key, sizeof(manager_key));
    close(lock);
    return alive(&sps) || alive(&nq) ? 1 : 0;
}
