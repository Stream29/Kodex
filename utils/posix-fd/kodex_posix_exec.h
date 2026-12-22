#ifndef KODEX_POSIX_EXEC_H
#define KODEX_POSIX_EXEC_H

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>
#ifdef __APPLE__
#include <libproc.h>
#endif
#include "kodex_posix_env.h"

static inline int kodex_posix_fcntl(int fd, int command, int value) {
    int result;
    do { result = fcntl(fd, command, value); } while (result < 0 && errno == EINTR);
    return result;
}

static inline int kodex_posix_dup2(int old_fd, int new_fd) {
    int result;
    do { result = dup2(old_fd, new_fd); } while (result < 0 && errno == EINTR);
    return result;
}

static inline int kodex_posix_create_pipe_cloexec(int descriptors[2]) {
#ifdef __linux__
    return pipe2(descriptors, O_CLOEXEC);
#else
    if (pipe(descriptors) != 0) return -1;
    for (int index = 0; index < 2; index++) {
        int flags = kodex_posix_fcntl(descriptors[index], F_GETFD, 0);
        if (flags == -1 || kodex_posix_fcntl(descriptors[index], F_SETFD, flags | FD_CLOEXEC) == -1) {
            int failure = errno;
            close(descriptors[0]);
            close(descriptors[1]);
            errno = failure;
            return -1;
        }
    }
    return 0;
#endif
}

/* Creates an O_CLOEXEC pipe whose ends are guaranteed >= 3 so they never collide
   with installed stdio descriptors 0..2 in the child. */
static inline int kodex_posix_create_error_pipe(int descriptors[2]) {
    if (kodex_posix_create_pipe_cloexec(descriptors) != 0) return -1;
    for (int index = 0; index < 2; index++) {
        if (descriptors[index] >= 3) continue;
        int replacement = kodex_posix_fcntl(descriptors[index], F_DUPFD_CLOEXEC, 3);
        if (replacement < 0) {
            int failure = errno;
            close(descriptors[0]);
            close(descriptors[1]);
            errno = failure;
            return -1;
        }
        int old_fd = descriptors[index];
        descriptors[index] = replacement;
        if (close(old_fd) != 0) {
            int failure = errno;
            close(descriptors[0]);
            close(descriptors[1]);
            errno = failure;
            return -1;
        }
    }
    return 0;
}

static inline const char *kodex_posix_environment_value(
    char *const *environment,
    const char *name
) {
    if (environment == NULL) return NULL;
    size_t name_length = strlen(name);
    for (size_t index = 0; environment[index] != NULL; index++) {
        if (
            strncmp(environment[index], name, name_length) == 0 &&
            environment[index][name_length] == '='
        ) {
            return environment[index] + name_length + 1;
        }
    }
    return NULL;
}

typedef struct kodex_posix_exec_plan {
    char **merged_environment;
    char *const *child_environment;
    char *default_path_buffer;
    const char *search_path;
    char *candidate_buffer;
    const char *executable;
    size_t executable_length;
    int search_in_path;
} kodex_posix_exec_plan;

static inline void kodex_posix_cleanup_exec(kodex_posix_exec_plan *plan) {
    free(plan->candidate_buffer);
    free(plan->default_path_buffer);
    free(plan->merged_environment);
    plan->candidate_buffer = NULL;
    plan->default_path_buffer = NULL;
    plan->merged_environment = NULL;
    plan->child_environment = NULL;
    plan->search_path = NULL;
    plan->executable = NULL;
    plan->executable_length = 0;
    plan->search_in_path = 0;
}

/* Performs every allocation, environment lookup, default PATH query, and candidate
   buffer sizing before fork(). Returns 0 on success or a positive errno on failure. */
static inline int kodex_posix_prepare_exec(
    kodex_posix_exec_plan *plan,
    const char *executable,
    const char *const *environment_overrides,
    size_t environment_override_count,
    int use_pty_default_path
) {
    memset(plan, 0, sizeof(*plan));
    plan->child_environment = KODEX_ENVIRON;
    plan->executable = executable;
    plan->executable_length = strlen(executable);

    if (environment_override_count > 0) {
        plan->merged_environment = kodex_merge_environment(
            environment_overrides,
            environment_override_count
        );
        if (plan->merged_environment == NULL) return errno != 0 ? errno : ENOMEM;
        plan->child_environment = plan->merged_environment;
    }

    if (plan->executable_length == 0 || strchr(executable, '/') != NULL) {
        plan->search_in_path = 0;
        return 0;
    }

    plan->search_in_path = 1;
    const char *path = kodex_posix_environment_value(plan->child_environment, "PATH");
    if (path == NULL) {
        if (!use_pty_default_path) {
            path = "/bin:/usr/bin";
        } else {
#ifdef __APPLE__
            path = "/usr/bin:/bin";
#elif defined(__linux__)
            errno = 0;
            size_t needed = confstr(_CS_PATH, NULL, 0);
            if (needed == 0) {
                int failure = errno != 0 ? errno : ENOENT;
                kodex_posix_cleanup_exec(plan);
                return failure;
            }
            plan->default_path_buffer = (char *)malloc(needed);
            if (plan->default_path_buffer == NULL) {
                kodex_posix_cleanup_exec(plan);
                return ENOMEM;
            }
            errno = 0;
            size_t written = confstr(_CS_PATH, plan->default_path_buffer, needed);
            if (written == 0 || written > needed) {
                int failure = errno != 0 ? errno : EIO;
                kodex_posix_cleanup_exec(plan);
                return failure;
            }
            path = plan->default_path_buffer;
#else
            path = "/bin:/usr/bin";
#endif
        }
    }

    plan->search_path = path;
    size_t max_directory_length = 0;
    const char *cursor = path;
    while (1) {
        size_t segment_length = 0;
        while (cursor[segment_length] != '\0' && cursor[segment_length] != ':') {
            segment_length++;
        }
        if (segment_length > max_directory_length) max_directory_length = segment_length;
        if (cursor[segment_length] == '\0') break;
        cursor += segment_length + 1;
    }

    if (
        max_directory_length > SIZE_MAX - 2 ||
        plan->executable_length > SIZE_MAX - (max_directory_length + 2)
    ) {
        kodex_posix_cleanup_exec(plan);
        return ENOMEM;
    }
    size_t capacity = max_directory_length + plan->executable_length + 2;
    plan->candidate_buffer = (char *)malloc(capacity);
    if (plan->candidate_buffer == NULL) {
        kodex_posix_cleanup_exec(plan);
        return ENOMEM;
    }
    return 0;
}

static inline int kodex_posix_is_fatal_lookup_error(int error) {
    switch (error) {
        case EIO:
        case ENOMEM:
        case EMFILE:
        case ENFILE:
        case EFAULT:
        case EBADF:
        case ENOSPC:
#ifdef EDQUOT
        case EDQUOT:
#endif
#ifdef ENOBUFS
        case ENOBUFS:
#endif
            return 1;
        default:
            return 0;
    }
}

/* Child-only execution after chdir(). Uses only preallocated memory and async-signal-safe
   POSIX calls. Does not return on success; otherwise returns the positive errno to report. */
static inline int kodex_posix_exec_prepared(
    const kodex_posix_exec_plan *plan,
    char *const *argv
) {
    if (plan->executable_length == 0) return ENOENT;
    if (!plan->search_in_path) {
        execve(plan->executable, argv, plan->child_environment);
        return errno != 0 ? errno : EIO;
    }

    const char *cursor = plan->search_path;
    char *candidate = plan->candidate_buffer;
    int saved_error = 0;

    while (1) {
        size_t segment_length = 0;
        while (cursor[segment_length] != '\0' && cursor[segment_length] != ':') {
            segment_length++;
        }

        size_t offset = 0;
        if (segment_length > 0) {
            memcpy(candidate, cursor, segment_length);
            offset = segment_length;
            if (candidate[offset - 1] != '/') candidate[offset++] = '/';
        }
        memcpy(candidate + offset, plan->executable, plan->executable_length);
        candidate[offset + plan->executable_length] = '\0';

        struct stat status;
        int stat_result;
        do { stat_result = stat(candidate, &status); } while (stat_result < 0 && errno == EINTR);
        if (stat_result == 0) {
            if (!S_ISREG(status.st_mode)) {
                if (saved_error == 0) saved_error = EACCES;
            } else {
                int access_result;
                do { access_result = access(candidate, X_OK); } while (access_result < 0 && errno == EINTR);
                if (access_result == 0) {
                    execve(candidate, argv, plan->child_environment);
                    return errno != 0 ? errno : EIO;
                }
                int access_error = errno != 0 ? errno : EACCES;
                if (kodex_posix_is_fatal_lookup_error(access_error)) return access_error;
                if (access_error != ENOENT && access_error != ENOTDIR && saved_error == 0) {
                    saved_error = access_error;
                }
            }
        } else {
            int stat_error = errno != 0 ? errno : EIO;
            if (kodex_posix_is_fatal_lookup_error(stat_error)) return stat_error;
            if (stat_error != ENOENT && stat_error != ENOTDIR && saved_error == 0) {
                saved_error = stat_error;
            }
        }

        if (cursor[segment_length] == '\0') break;
        cursor += segment_length + 1;
    }

    return saved_error != 0 ? saved_error : ENOENT;
}

/* Writes a positive errno as a 4-byte big-endian frame, advancing on short writes, then exits. */
static inline void kodex_posix_report_exec_failure(int fd, int failure) {
    uint32_t code = failure > 0 ? (uint32_t)failure : (uint32_t)EIO;
    unsigned char frame[4] = {
        (unsigned char)((code >> 24) & 0xFFU),
        (unsigned char)((code >> 16) & 0xFFU),
        (unsigned char)((code >> 8) & 0xFFU),
        (unsigned char)(code & 0xFFU),
    };
    size_t written = 0;
    while (written < sizeof(frame)) {
        ssize_t count = write(fd, frame + written, sizeof(frame) - written);
        if (count > 0) {
            written += (size_t)count;
        } else if (count < 0 && errno == EINTR) {
            continue;
        } else {
            break;
        }
    }
    _exit(127);
}

/* Read-only check rejecting hosts known to auto-reap children (SIG_IGN or SA_NOCLDWAIT).
   Does not alter global signal disposition. Returns 0 if compatible or positive errno. */
static inline int kodex_posix_check_sigchld_ownership(void) {
    struct sigaction action;
    memset(&action, 0, sizeof(action));
    if (sigaction(SIGCHLD, NULL, &action) != 0) return errno != 0 ? errno : EIO;
    if ((action.sa_flags & SA_NOCLDWAIT) != 0) return ECHILD;
    if ((action.sa_flags & SA_SIGINFO) == 0 && action.sa_handler == SIG_IGN) return ECHILD;
    return 0;
}

/* Retries kill() on EINTR and refuses group-0 or all-process (-1) targets. */
static inline int kodex_posix_kill_retry(pid_t target, int sig) {
    if (target == 0 || target == -1) {
        errno = EINVAL;
        return -1;
    }
    int result;
    do {
        result = kill(target, sig);
    } while (result < 0 && errno == EINTR);
    return result;
}

/* On Darwin UNIX03, kill(-pgid, SIGKILL) can report EPERM for a group holding only
   a zombie root. When the root is confirmed exited and still pinned, inspect at most
   two PID slots once; only a single entry equal to expected_root disambiguates it. */
static inline int kodex_posix_darwin_only_zombie_root_in_group(
    pid_t pgid,
    pid_t expected_root,
    int *probe_errno
) {
#ifdef __APPLE__
    if (pgid <= 1 || expected_root <= 1 || pgid != expected_root) {
        *probe_errno = EINVAL;
        return 0;
    }
    pid_t pids[2] = {0, 0};
    errno = 0;
    int bytes = proc_listpids(PROC_PGRP_ONLY, (uint32_t)pgid, pids, (int)sizeof(pids));
    if (bytes <= 0) {
        *probe_errno = errno != 0 ? errno : EIO;
        return 0;
    }
    if ((size_t)bytes % sizeof(pid_t) != 0) {
        *probe_errno = EIO;
        return 0;
    }
    int count = bytes / (int)sizeof(pid_t);
    if (count == 1 && pids[0] == expected_root) {
        *probe_errno = 0;
        return 1;
    }
    *probe_errno = 0;
    return 0;
#else
    (void)pgid;
    (void)expected_root;
    *probe_errno = ENOTSUP;
    return 0;
#endif
}

/* Observes root exit without reaping (waitid WNOWAIT). Clears siginfo_t before each
   attempt including EINTR retries. Returns 1 (exited, *exit_code set), 0 (still alive),
   or -1 (errno set). */
static inline int kodex_posix_peek_exit(pid_t pid, int *exit_code) {
    if (pid <= 0) {
        errno = EINVAL;
        return -1;
    }
    siginfo_t info;
    int result;
    do {
        memset(&info, 0, sizeof(info));
        result = waitid(P_PID, (id_t)pid, &info, WEXITED | WNOHANG | WNOWAIT);
    } while (result < 0 && errno == EINTR);
    if (result < 0) return -1;
    if (info.si_pid == 0) return 0;
    if (info.si_pid != pid) {
        errno = EIO;
        return -1;
    }
    switch (info.si_code) {
        case CLD_EXITED:
            *exit_code = info.si_status & 0xff;
            return 1;
        case CLD_KILLED:
        case CLD_DUMPED:
            *exit_code = 128 + info.si_status;
            return 1;
        default:
            errno = EIO;
            return -1;
    }
}

/* Unwatched rollback only (when the reactor definitely did not take ownership).
   Kills direct root first, waits via waitid(WNOWAIT) so PID/PGID stays pinned until
   any setsid() race is resolved, signals the group before waitpid, then reaps once. */
static inline int kodex_posix_terminate_and_reap_unwatched(
    pid_t pid,
    int may_have_group,
    int *out_group_errno,
    int *out_root_errno,
    int *out_wait_errno,
    int *out_darwin_resolved
) {
    *out_group_errno = 0;
    *out_root_errno = 0;
    *out_wait_errno = 0;
    *out_darwin_resolved = 0;
    if (pid <= 0) {
        *out_wait_errno = EINVAL;
        return -1;
    }
    if (kodex_posix_kill_retry(pid, SIGKILL) != 0 && errno != ESRCH) {
        *out_root_errno = errno != 0 ? errno : EIO;
    }

    siginfo_t info;
    int peek;
    do {
        memset(&info, 0, sizeof(info));
        peek = waitid(P_PID, (id_t)pid, &info, WEXITED | WNOWAIT);
    } while (peek < 0 && errno == EINTR);

    if (peek < 0) {
        int err = errno != 0 ? errno : EIO;
        *out_wait_errno = err;
        if (err == ECHILD) return -1;
        // Observation error: cannot exclude setsid() race, so signal possible group
        // before reaping while keeping out_wait_errno non-zero (unconfirmed).
        if (may_have_group && pid > 1) {
            if (kodex_posix_kill_retry(-pid, SIGKILL) != 0 && errno != ESRCH) {
                *out_group_errno = errno != 0 ? errno : EIO;
            }
        }
    } else if (info.si_pid != pid) {
        *out_wait_errno = EIO;
        if (may_have_group && pid > 1) {
            if (kodex_posix_kill_retry(-pid, SIGKILL) != 0 && errno != ESRCH) {
                *out_group_errno = errno != 0 ? errno : EIO;
            }
        }
    } else if (may_have_group && pid > 1) {
        if (kodex_posix_kill_retry(-pid, SIGKILL) != 0 && errno != ESRCH) {
            int group_err = errno != 0 ? errno : EIO;
            int probe_errno = 0;
            if (
                group_err == EPERM &&
                kodex_posix_darwin_only_zombie_root_in_group(pid, pid, &probe_errno) == 1
            ) {
                *out_darwin_resolved = 1;
            } else {
                *out_group_errno = group_err;
            }
        }
    }

    int status;
    pid_t reaped;
    do {
        reaped = waitpid(pid, &status, 0);
    } while (reaped < 0 && errno == EINTR);
    if (reaped < 0 && *out_wait_errno == 0) {
        *out_wait_errno = errno != 0 ? errno : EIO;
    }
    return (*out_group_errno == 0 && *out_root_errno == 0 && *out_wait_errno == 0) ? 0 : -1;
}

#endif
