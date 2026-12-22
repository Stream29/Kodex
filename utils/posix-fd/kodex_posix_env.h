#ifndef KODEX_POSIX_ENV_H
#define KODEX_POSIX_ENV_H

#include <errno.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#ifdef __APPLE__
#include <crt_externs.h>
#define KODEX_ENVIRON (*_NSGetEnviron())
#else
extern char **environ;
#define KODEX_ENVIRON environ
#endif

static inline int kodex_environment_names_equal(const char *first, const char *second) {
    size_t length = strcspn(first, "=");
    return length == strcspn(second, "=") && memcmp(first, second, length) == 0;
}

/* For nonempty overrides only, before fork. The caller owns the table, not its strings. */
static inline char **kodex_merge_environment(const char *const *overrides, size_t override_count) {
    char **inherited = KODEX_ENVIRON;
    size_t count = 0;
    if (inherited != NULL) {
        while (inherited[count] != NULL) count++;
    }
    if (
        override_count == SIZE_MAX ||
        count > SIZE_MAX - override_count - 1 ||
        (count + override_count + 1) > SIZE_MAX / sizeof(char *)
    ) {
        errno = ENOMEM;
        return NULL;
    }
    char **merged = (char **)malloc((count + override_count + 1) * sizeof(char *));
    if (merged == NULL) return NULL;

    size_t output = 0;
    for (size_t i = 0; i < count; i++) {
        size_t j = 0;
        while (j < override_count && !kodex_environment_names_equal(inherited[i], overrides[j])) j++;
        if (j == override_count) merged[output++] = inherited[i];
    }
    for (size_t i = 0; i < override_count; i++) merged[output++] = (char *)overrides[i];
    merged[output] = NULL;
    return merged;
}

#endif
