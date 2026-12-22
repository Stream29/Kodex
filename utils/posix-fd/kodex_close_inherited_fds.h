#ifndef KODEX_CLOSE_INHERITED_FDS_H
#define KODEX_CLOSE_INHERITED_FDS_H

#ifdef __linux__
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/syscall.h>
#include <unistd.h>

struct kodex_linux_dirent64 {
    uint64_t inode;
    int64_t offset;
    unsigned short record_length;
    unsigned char type;
    char name[];
};

/* Called only in the child after stdio is installed; uses stack storage and syscalls.
   Preserves keep_fd (the exec error write end) when keep_fd >= 3. */
static inline int kodex_close_inherited_fds(int keep_fd) {
#ifdef SYS_close_range
    if (keep_fd < 3) {
        if (syscall(SYS_close_range, 3U, UINT_MAX, 0U) == 0) return 0;
    } else {
        int close_range_ok = 1;
        if (keep_fd > 3 &&
            syscall(SYS_close_range, 3U, (unsigned int)(keep_fd - 1), 0U) != 0) {
            close_range_ok = 0;
        }
        if (close_range_ok && (unsigned int)keep_fd < UINT_MAX &&
            syscall(SYS_close_range, (unsigned int)keep_fd + 1U, UINT_MAX, 0U) != 0) {
            close_range_ok = 0;
        }
        if (close_range_ok) return 0;
    }
#endif
    errno = 0;
    int directory = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (directory >= 0) {
        union { uint64_t alignment; char bytes[4096]; } buffer;
        int valid = 1;
        int saved_errno = 0;
        while (valid) {
            long count = syscall(SYS_getdents64, directory, buffer.bytes, sizeof(buffer.bytes));
            if (count < 0 && errno == EINTR) continue;
            if (count < 0) { saved_errno = errno != 0 ? errno : EIO; valid = 0; break; }
            if (count == 0) break;
            long offset = 0;
            while (offset < count) {
                struct kodex_linux_dirent64 *entry = (struct kodex_linux_dirent64 *)(buffer.bytes + offset);
                if (count - offset < (long)offsetof(struct kodex_linux_dirent64, name) + 1 ||
                    entry->record_length < offsetof(struct kodex_linux_dirent64, name) + 1 ||
                    entry->record_length > count - offset) {
                    saved_errno = EIO;
                    valid = 0;
                    break;
                }
                unsigned int number = 0;
                unsigned int position = 0;
                unsigned int capacity = entry->record_length - offsetof(struct kodex_linux_dirent64, name);
                while (position < capacity && entry->name[position] >= '0' && entry->name[position] <= '9') {
                    unsigned int digit = (unsigned int)(entry->name[position++] - '0');
                    if (number > ((unsigned int)INT_MAX - digit) / 10U) {
                        saved_errno = EIO;
                        valid = 0;
                        break;
                    }
                    number = number * 10U + digit;
                }
                if (!valid) break;
                if (position > 0 && position < capacity && entry->name[position] == '\0' &&
                    number >= 3 && (int)number != directory && (int)number != keep_fd) {
                    if (close((int)number) != 0 && errno != EBADF) {
                        saved_errno = errno != 0 ? errno : EIO;
                        valid = 0;
                        break;
                    }
                }
                offset += entry->record_length;
            }
        }
        close(directory);
        if (valid) return 0;
        errno = saved_errno != 0 ? saved_errno : EIO;
        return -1;
    }
    if (errno == 0) errno = EIO;
    /* A resource limit may be lowered after higher-numbered FDs were opened.
       Without either kernel close_range or proc enumeration, fail closed. */
    return -1;
}
#elif defined(__APPLE__)
#include <errno.h>
#include <libproc.h>
#include <sys/proc_info.h>
#include <unistd.h>

static inline int kodex_close_inherited_fds(int keep_fd) {
    struct proc_fdinfo buffer[256];
    for (unsigned int pass = 0; pass < 65536U; ++pass) {
        errno = 0;
        int bytes = proc_pidinfo(getpid(), PROC_PIDLISTFDS, 0, buffer, (int)sizeof(buffer));
        if (bytes <= 0) {
            int saved = errno;
            errno = saved != 0 ? saved : EIO;
            return -1;
        }
        if ((size_t)bytes % sizeof(struct proc_fdinfo) != 0) {
            errno = EIO;
            return -1;
        }
        size_t count = (size_t)bytes / sizeof(struct proc_fdinfo);
        if (count > 256) {
            errno = EIO;
            return -1;
        }
        size_t closed_in_pass = 0;
        for (size_t i = 0; i < count; ++i) {
            if (buffer[i].proc_fd >= 3 && buffer[i].proc_fd != keep_fd) {
                ++closed_in_pass;
                if (close(buffer[i].proc_fd) != 0 && errno != EBADF) {
                    if (errno == 0) errno = EIO;
                    return -1;
                }
            }
        }
        if (closed_in_pass == 0 || count < 256) return 0;
    }
    errno = EIO;
    return -1;
}
#endif
#endif
