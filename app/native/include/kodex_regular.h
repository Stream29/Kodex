#ifndef KODEX_REGULAR_H
#define KODEX_REGULAR_H
#include <stdint.h>
#include <stdlib.h>
#include <errno.h>
#include <fcntl.h>
#include <string.h>
/* Negative results: missing, descriptor path, special file, IO failure, overflow, confirmed non-regular before read. */
#ifdef _WIN32
#include <windows.h>
#include <io.h>
static inline int kodex_process_path(const char *path) { (void)path; return 0; }
static inline int kodex_open_regular_impl(const char *path, int before_read) {
    int n = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, path, -1, NULL, 0);
    if (!n) return -4;
    WCHAR *wide = (WCHAR *)malloc(sizeof(WCHAR) * n);
    if (!wide) return -4;
    if (!MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, path, -1, wide, n)) { free(wide); return -4; }
    HANDLE h = CreateFileW(wide, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                           NULL, OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS, NULL);
    DWORD err = GetLastError();
    free(wide);
    if (h == INVALID_HANDLE_VALUE) {
        if (err == ERROR_FILE_NOT_FOUND || err == ERROR_PATH_NOT_FOUND ||
            (before_read && err == ERROR_DIRECTORY)) return -1;
        return err == ERROR_PIPE_BUSY ? -3 : -4;
    }
    DWORD type = GetFileType(h);
    if (type != FILE_TYPE_DISK) {
        CloseHandle(h);
        return before_read && (type == FILE_TYPE_PIPE || type == FILE_TYPE_CHAR) ? -6 : -3;
    }
    BY_HANDLE_FILE_INFORMATION info;
    if (!GetFileInformationByHandle(h, &info)) { CloseHandle(h); return -3; }
    if (info.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) {
        CloseHandle(h);
        return before_read ? -6 : -3;
    }
    int fd = _open_osfhandle((intptr_t)h, _O_RDONLY | _O_BINARY | _O_NOINHERIT);
    if (fd < 0) { CloseHandle(h); return -4; }
    return fd;
}
#define kodex_close_regular _close
#define kodex_os_read _read
#else
#include <unistd.h>
#include <limits.h>
#include <sys/stat.h>
#include <strings.h>
static inline int kodex_component(const char *s, const char *word) {
    size_t n = strlen(word);
#ifdef __APPLE__
    if (strncasecmp(s, word, n)) return 0;
#else
    if (strncmp(s, word, n)) return 0;
#endif
    return !s[n] || s[n] == '/';
}
static inline int kodex_fd_prefix(const char *s) {
    if (kodex_component(s, "/dev/fd") || kodex_component(s, "/dev/stdin") ||
        kodex_component(s, "/dev/stdout") || kodex_component(s, "/dev/stderr")) return 1;
    if (!kodex_component(s, "/proc") || !s[5]) return 0;
    s += 6;
    if (kodex_component(s, "fd")) return 1;
    s = strchr(s, '/');
    if (!s) return 0;
    if (kodex_component(s, "/fd")) return 1;
    if (!kodex_component(s, "/task") || !s[5]) return 0;
    s = strchr(s + 6, '/');
    return s && kodex_component(s, "/fd");
}
/* Walk links before realpath can replace a procfs magic link with its regular target. */
static inline int kodex_process_path(const char *path) {
    char resolved[PATH_MAX], pending[PATH_MAX], target[PATH_MAX], parent[PATH_MAX];
    if (strlen(path) >= PATH_MAX) return -4;
    strcpy(pending, path);
    resolved[0] = 0;
    if (*path != '/' && !getcwd(resolved, sizeof resolved)) return -4;
    int links = 0;
    while (*pending) {
        size_t n = strcspn(pending, "/");
        if (!n || (n == 1 && *pending == '.')) goto advance;
        if (n == 2 && !strncmp(pending, "..", 2)) {
            char *end = strrchr(resolved, '/');
            if (end) *end = 0;
            goto advance;
        }
        size_t base = strlen(resolved);
        if (base == 1 && *resolved == '/') base = 0;
        if (base + n + 2 > PATH_MAX) return -4;
        resolved[base] = '/';
        memcpy(resolved + base + 1, pending, n);
        resolved[base + n + 1] = 0;
        if (kodex_fd_prefix(resolved)) return -2;
        struct stat st;
        if (lstat(resolved, &st) == 0 && S_ISLNK(st.st_mode)) {
            if (++links > 40) return -4;
            ssize_t len = readlink(resolved, target, sizeof target);
            if (len <= 0 || (size_t)len + strlen(pending + n) >= PATH_MAX) return -4;
            strcpy(target + len, pending + n);
            strcpy(pending, target);
            resolved[*target == '/' ? 0 : base] = 0;
            continue;
        }
advance:
        n += pending[n] == '/';
        memmove(pending, pending + n, strlen(pending + n) + 1);
    }
    char *leaf = strrchr(resolved, '/');
    if (leaf && leaf != resolved) {
        *leaf = 0;
        if (realpath(resolved, parent) && kodex_fd_prefix(parent)) return -2;
    }
    return 0;
}
static inline int kodex_open_regular_impl(const char *path, int before_read) {
    int status = kodex_process_path(path);
    if (status) return status;
    struct stat before, after;
    if (stat(path, &before)) return errno == ENOENT || errno == ENOTDIR ? -1 : -4;
    if (!S_ISREG(before.st_mode)) return before_read ? -6 : -3;
    char canonical[PATH_MAX];
    if (!realpath(path, canonical)) {
        int err = errno;
        return before_read && (err == ENOENT || err == ENOTDIR) ? -1 : -4;
    }
    if (kodex_fd_prefix(canonical)) return -2;
    int same_path = before_read && strcmp(path, canonical) == 0;
    int fd = open(canonical, O_RDONLY | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) {
        int err = errno;
        if (err == ELOOP) return -3;
        if (same_path && (err == ENOENT || err == ENOTDIR)) return -1;
        return -4;
    }
    int fstat_rc = fstat(fd, &after);
    int non_regular = !fstat_rc && !S_ISREG(after.st_mode);
    if (fstat_rc || non_regular || before.st_dev != after.st_dev || before.st_ino != after.st_ino) {
        close(fd);
        return same_path && non_regular ? -6 : -3;
    }
    return fd;
}
#define kodex_close_regular close
#define kodex_os_read read
#endif
static inline int kodex_open_regular(const char *path) { return kodex_open_regular_impl(path, 0); }
static inline int kodex_regular_read(int fd, void *buf, int size) {
    int n;
    do { n = (int)kodex_os_read(fd, buf, size); } while (n < 0 && errno == EINTR);
    return n;
}
static inline int kodex_regular_bytes(const char *path, void *buffer, int limit) {
    int fd = kodex_open_regular(path);
    if (fd < 0) return fd;
    int total = 0;
    while (total <= limit) {
        int n = kodex_regular_read(fd, (char *)buffer + total, limit + 1 - total);
        if (n < 0) { total = -4; break; }
        if (!n) break;
        total += n;
    }
    kodex_close_regular(fd);
    return total > limit ? -5 : total;
}
#endif
