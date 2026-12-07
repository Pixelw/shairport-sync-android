/* SPDX-License-Identifier: MIT */
#ifndef SPS_PROCESS_LOCK_H
#define SPS_PROCESS_LOCK_H
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

static volatile sig_atomic_t lock_child;
static void lock_forward_signal(int signal_number) {
  if (lock_child > 0) kill((pid_t)lock_child, signal_number);
}

/* 锁由父进程独占持有，执行 shell 前关闭子进程中的副本，不依赖 shell 传递文件描述符。 */
static int sps_lock_run(const char *directory, int argc, char **argv) {
  if (argc < 4 || (strcmp(argv[2], "operation") && strcmp(argv[2], "supervisor"))) return 2;
  struct stat st;
  if (mkdir(directory, 0700) && errno != EEXIST) { perror("lock directory"); return 1; }
  if (lstat(directory, &st) || !S_ISDIR(st.st_mode) || st.st_uid != geteuid() || (st.st_mode & 0777) != 0700) {
    fprintf(stderr, "unsafe lock directory\n"); return 1;
  }
  char path[4096];
  if (snprintf(path, sizeof(path), "%s/%s.lock", directory, argv[2]) >= (int)sizeof(path)) return 2;
  int fd = open(path, O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
  if (fd < 0) { perror("open operation lock"); return 1; }
  if (fstat(fd, &st) || !S_ISREG(st.st_mode) || st.st_uid != geteuid() || st.st_nlink != 1 || (st.st_mode & 0777) != 0600) {
    fprintf(stderr, "unsafe operation lock\n"); close(fd); return 1;
  }
  int attempts = !strcmp(argv[2], "supervisor") ? 0 : 45;
  while (flock(fd, LOCK_EX | LOCK_NB)) {
    if (errno != EWOULDBLOCK && errno != EAGAIN) { perror("operation lock"); close(fd); return 1; }
    if (attempts-- <= 0) {
      close(fd);
      if (!strcmp(argv[2], "supervisor")) return 0;
      fprintf(stderr, "another operation is busy; retry later\n"); return 1;
    }
    sleep(1);
  }
  struct sigaction action = {.sa_handler = lock_forward_signal};
  sigemptyset(&action.sa_mask);
  sigaction(SIGTERM, &action, NULL); sigaction(SIGINT, &action, NULL);
  pid_t child = fork();
  if (child < 0) { perror("fork locked operation"); close(fd); return 1; }
  if (!child) {
    close(fd);
    signal(SIGTERM, SIG_DFL); signal(SIGINT, SIG_DFL);
    char marker[32]; snprintf(marker, sizeof(marker), "%ld", (long)getpid());
    if (setenv(!strcmp(argv[2], "supervisor") ? "SPS_SUPERVISOR_LOCKED" : "SPS_OPERATION_LOCKED", marker, 1)) _exit(126);
    execv(argv[3], argv + 3);
    perror("exec locked operation"); _exit(126);
  }
  lock_child = child;
  int status = 0;
  pid_t waited;
  do { waited = waitpid(child, &status, 0); } while (waited < 0 && errno == EINTR);
  lock_child = 0; close(fd);
  if (waited < 0) { perror("wait locked operation"); return 1; }
  return WIFEXITED(status) ? WEXITSTATUS(status) : WIFSIGNALED(status) ? 128 + WTERMSIG(status) : 1;
}
#endif
