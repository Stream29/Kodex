#ifndef KODEX_DAEMON_WINDOWS_HANDOFF_H
#define KODEX_DAEMON_WINDOWS_HANDOFF_H

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif

#include <limits.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>
#include <windows.h>

/* Result codes returned by kodex_win_handoff_* functions. */
#define KODEX_WIN_HANDOFF_OK 0
#define KODEX_WIN_HANDOFF_ERR_INVALID_ARG 1
#define KODEX_WIN_HANDOFF_ERR_NO_MEMORY 2
#define KODEX_WIN_HANDOFF_ERR_WIN32 3
#define KODEX_WIN_HANDOFF_ERR_NOT_FOUND 4
#define KODEX_WIN_HANDOFF_ERR_BUFFER_TOO_SMALL 5
#define KODEX_WIN_HANDOFF_ERR_SPAWN_FAILED 6
#define KODEX_WIN_HANDOFF_ERR_WAIT_UNKNOWN 7
#define KODEX_WIN_HANDOFF_ERR_HANDLER_ALREADY_INSTALLED 8

/* Step results for kodex_win_handoff_wait_child_step. */
#define KODEX_WIN_HANDOFF_WAIT_FAILED (-1)
#define KODEX_WIN_HANDOFF_WAIT_TIMEOUT 0
#define KODEX_WIN_HANDOFF_WAIT_CHILD_EXITED 1
#define KODEX_WIN_HANDOFF_WAIT_OUTER_PARENT_EXITED 2
#define KODEX_WIN_HANDOFF_WAIT_OUTER_SHUTDOWN 3

/* Step results for kodex_win_handoff_wait_parent_or_shutdown. */
#define KODEX_WIN_HANDOFF_PARENT_WATCH_FAILED (-1)
#define KODEX_WIN_HANDOFF_PARENT_WATCH_TIMEOUT 0
#define KODEX_WIN_HANDOFF_PARENT_WATCH_PARENT_EXITED 1
#define KODEX_WIN_HANDOFF_PARENT_WATCH_SHUTDOWN_EVENT 2

/* Packed environment override opcodes: 'S'<name>\0<value>\0, 'D'<name>\0. */
#define KODEX_WIN_HANDOFF_ENV_OP_SET 'S'
#define KODEX_WIN_HANDOFF_ENV_OP_DELETE 'D'

#define KODEX_WIN_HANDOFF_MAX_WHITELIST_HANDLES 5

static SRWLOCK g_kodex_win_handoff_ctrl_lock = SRWLOCK_INIT;
static HANDLE g_kodex_win_handoff_ctrl_shutdown_event = NULL;
static int g_kodex_win_handoff_ctrl_installed = 0;
static volatile LONG g_kodex_win_handoff_ctrl_signaled = 0;

static inline void kodex_win_handoff_set_err(int *out_err, DWORD err) {
    if (out_err != NULL) {
        *out_err = (int)err;
    }
}

static inline int kodex_win_handoff_is_valid_raw_handle(long long raw) {
    return raw != 0 && raw != -1;
}

static inline HANDLE kodex_win_handoff_from_raw(long long raw) {
    return (HANDLE)(intptr_t)raw;
}

static inline long long kodex_win_handoff_to_raw(HANDLE h) {
    return (long long)(intptr_t)h;
}

static void *kodex_win_handoff_alloc(size_t bytes) {
    if (bytes == 0) {
        bytes = 1;
    }
    return HeapAlloc(GetProcessHeap(), 0, bytes);
}

static void kodex_win_handoff_free(void *ptr) {
    if (ptr != NULL) {
        HeapFree(GetProcessHeap(), 0, ptr);
    }
}

/* Converts a NUL-terminated UTF-8 string into a newly HeapAlloc'd UTF-16 string. */
static int kodex_win_handoff_utf8_to_wide_len(
    const char *utf8,
    size_t utf8_len,
    wchar_t **wide_out,
    size_t *wide_chars_out,
    DWORD *win32_err_out
) {
    int needed;
    wchar_t *buf;
    int written;

    *wide_out = NULL;
    if (wide_chars_out != NULL) {
        *wide_chars_out = 0;
    }
    if (utf8 == NULL) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    if (utf8_len == 0) {
        buf = (wchar_t *)kodex_win_handoff_alloc(sizeof(wchar_t));
        if (buf == NULL) {
            return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
        }
        buf[0] = L'\0';
        *wide_out = buf;
        if (wide_chars_out != NULL) {
            *wide_chars_out = 0;
        }
        return KODEX_WIN_HANDOFF_OK;
    }
    if (utf8_len > (size_t)INT_MAX) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    needed = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, utf8, (int)utf8_len, NULL, 0);
    if (needed <= 0) {
        if (win32_err_out != NULL) {
            *win32_err_out = GetLastError();
        }
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    if ((size_t)needed + 1 > (SIZE_MAX / sizeof(wchar_t))) {
        return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
    }
    buf = (wchar_t *)kodex_win_handoff_alloc(((size_t)needed + 1) * sizeof(wchar_t));
    if (buf == NULL) {
        return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
    }
    written = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, utf8, (int)utf8_len, buf, needed);
    if (written <= 0) {
        DWORD err = GetLastError();
        kodex_win_handoff_free(buf);
        if (win32_err_out != NULL) {
            *win32_err_out = err;
        }
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    buf[written] = L'\0';
    *wide_out = buf;
    if (wide_chars_out != NULL) {
        *wide_chars_out = (size_t)written;
    }
    return KODEX_WIN_HANDOFF_OK;
}

static int kodex_win_handoff_utf8_to_wide(
    const char *utf8,
    wchar_t **wide_out,
    size_t *wide_chars_out,
    DWORD *win32_err_out
) {
    if (utf8 == NULL) {
        *wide_out = NULL;
        if (wide_chars_out != NULL) {
            *wide_chars_out = 0;
        }
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    return kodex_win_handoff_utf8_to_wide_len(utf8, strlen(utf8), wide_out, wide_chars_out, win32_err_out);
}

static int kodex_win_handoff_wide_to_utf8_buf(
    const wchar_t *wide,
    size_t wide_len,
    char *out_buf,
    int out_cap,
    int *out_len,
    DWORD *win32_err_out
) {
    DWORD flags = 0;
    int needed;
    int written;

#ifdef WC_ERR_INVALID_CHARS
    flags = WC_ERR_INVALID_CHARS;
#endif
    if (out_len == NULL) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    *out_len = 0;
    if (wide_len == 0) {
        return KODEX_WIN_HANDOFF_OK;
    }
    if (wide == NULL || wide_len > (size_t)INT_MAX) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    needed = WideCharToMultiByte(CP_UTF8, flags, wide, (int)wide_len, NULL, 0, NULL, NULL);
    if (needed <= 0) {
        if (win32_err_out != NULL) {
            *win32_err_out = GetLastError();
        }
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    *out_len = needed;
    if (out_buf == NULL || out_cap < needed) {
        return KODEX_WIN_HANDOFF_ERR_BUFFER_TOO_SMALL;
    }
    written = WideCharToMultiByte(CP_UTF8, flags, wide, (int)wide_len, out_buf, out_cap, NULL, NULL);
    if (written <= 0) {
        if (win32_err_out != NULL) {
            *win32_err_out = GetLastError();
        }
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    *out_len = written;
    return KODEX_WIN_HANDOFF_OK;
}

/* Clears an environment variable from both the Win32 process block and MSVCRT cache. */
static int kodex_win_handoff_clear_wide_env_both(const wchar_t *wide_name, size_t name_len, DWORD *win32_err_out) {
    wchar_t *crt_assign;
    BOOL win32_ok;

    if (wide_name == NULL || name_len == 0) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    if (name_len + 2 > (SIZE_MAX / sizeof(wchar_t))) {
        return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
    }
    crt_assign = (wchar_t *)kodex_win_handoff_alloc((name_len + 2) * sizeof(wchar_t));
    if (crt_assign == NULL) {
        return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
    }
    memcpy(crt_assign, wide_name, name_len * sizeof(wchar_t));
    crt_assign[name_len] = L'=';
    crt_assign[name_len + 1] = L'\0';
    (void)_wputenv(crt_assign);
    kodex_win_handoff_free(crt_assign);

    win32_ok = SetEnvironmentVariableW(wide_name, NULL);
    if (!win32_ok) {
        DWORD err = GetLastError();
        if (err != ERROR_ENVVAR_NOT_FOUND) {
            if (win32_err_out != NULL) {
                *win32_err_out = err;
            }
            return KODEX_WIN_HANDOFF_ERR_WIN32;
        }
    }
    return KODEX_WIN_HANDOFF_OK;
}

/* Console control handler for the foreground waiting parent.
 * Matches ClientAgentPlatform.mingw.kt: handles CTRL_C, CTRL_BREAK, CTRL_CLOSE, CTRL_SHUTDOWN,
 * and leaves CTRL_LOGOFF_EVENT untouched. Signals the manual-reset shutdown event so the child
 * drains cleanly while the parent keeps waiting for child exit. */
static BOOL WINAPI kodex_win_handoff_ctrl_routine(DWORD ctrl_type) {
    switch (ctrl_type) {
        case CTRL_C_EVENT:
        case CTRL_BREAK_EVENT:
        case CTRL_CLOSE_EVENT:
        case CTRL_SHUTDOWN_EVENT: {
            AcquireSRWLockShared(&g_kodex_win_handoff_ctrl_lock);
            InterlockedExchange(&g_kodex_win_handoff_ctrl_signaled, 1);
            if (g_kodex_win_handoff_ctrl_shutdown_event != NULL) {
                (void)SetEvent(g_kodex_win_handoff_ctrl_shutdown_event);
            }
            ReleaseSRWLockShared(&g_kodex_win_handoff_ctrl_lock);
            return TRUE;
        }
        default:
            return FALSE;
    }
}

static int kodex_win_handoff_create_shutdown_event_impl(
    long long *event_handle_out,
    int *win32_error_out
) {
    HANDLE ev;
    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (event_handle_out == NULL) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    *event_handle_out = 0;
    /* Non-inheritable manual-reset unnamed event; child receives a SYNCHRONIZE-only duplicate. */
    ev = CreateEventW(NULL, TRUE, FALSE, NULL);
    if (ev == NULL) {
        kodex_win_handoff_set_err(win32_error_out, GetLastError());
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    *event_handle_out = kodex_win_handoff_to_raw(ev);
    return KODEX_WIN_HANDOFF_OK;
}

static int kodex_win_handoff_signal_event_impl(
    long long event_handle_raw,
    int *win32_error_out
) {
    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (!kodex_win_handoff_is_valid_raw_handle(event_handle_raw)) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    if (!SetEvent(kodex_win_handoff_from_raw(event_handle_raw))) {
        kodex_win_handoff_set_err(win32_error_out, GetLastError());
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    return KODEX_WIN_HANDOFF_OK;
}

static int kodex_win_handoff_is_handle_signaled_impl(
    long long handle_raw,
    int *signaled_out,
    int *win32_error_out
) {
    DWORD wait_rc;
    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (signaled_out == NULL || !kodex_win_handoff_is_valid_raw_handle(handle_raw)) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    *signaled_out = 0;
    wait_rc = WaitForSingleObject(kodex_win_handoff_from_raw(handle_raw), 0);
    if (wait_rc == WAIT_OBJECT_0) {
        *signaled_out = 1;
        return KODEX_WIN_HANDOFF_OK;
    }
    if (wait_rc == WAIT_TIMEOUT) {
        *signaled_out = 0;
        return KODEX_WIN_HANDOFF_OK;
    }
    kodex_win_handoff_set_err(win32_error_out, wait_rc == WAIT_FAILED ? GetLastError() : ERROR_INVALID_HANDLE);
    return KODEX_WIN_HANDOFF_ERR_WIN32;
}

static int kodex_win_handoff_close_handle_impl(
    long long handle_raw,
    int *win32_error_out
) {
    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (!kodex_win_handoff_is_valid_raw_handle(handle_raw)) {
        return KODEX_WIN_HANDOFF_OK;
    }
    if (!CloseHandle(kodex_win_handoff_from_raw(handle_raw))) {
        kodex_win_handoff_set_err(win32_error_out, GetLastError());
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    return KODEX_WIN_HANDOFF_OK;
}

static int kodex_win_handoff_install_ctrl_handler_impl(
    long long shutdown_event_raw,
    int *win32_error_out
) {
    HANDLE ev;
    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (!kodex_win_handoff_is_valid_raw_handle(shutdown_event_raw)) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    ev = kodex_win_handoff_from_raw(shutdown_event_raw);

    AcquireSRWLockExclusive(&g_kodex_win_handoff_ctrl_lock);
    if (g_kodex_win_handoff_ctrl_installed != 0) {
        ReleaseSRWLockExclusive(&g_kodex_win_handoff_ctrl_lock);
        return KODEX_WIN_HANDOFF_ERR_HANDLER_ALREADY_INSTALLED;
    }
    g_kodex_win_handoff_ctrl_shutdown_event = ev;
    InterlockedExchange(&g_kodex_win_handoff_ctrl_signaled, 0);
    g_kodex_win_handoff_ctrl_installed = 1;
    ReleaseSRWLockExclusive(&g_kodex_win_handoff_ctrl_lock);

    if (!SetConsoleCtrlHandler(kodex_win_handoff_ctrl_routine, TRUE)) {
        DWORD err = GetLastError();
        AcquireSRWLockExclusive(&g_kodex_win_handoff_ctrl_lock);
        g_kodex_win_handoff_ctrl_shutdown_event = NULL;
        g_kodex_win_handoff_ctrl_installed = 0;
        ReleaseSRWLockExclusive(&g_kodex_win_handoff_ctrl_lock);
        kodex_win_handoff_set_err(win32_error_out, err);
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    return KODEX_WIN_HANDOFF_OK;
}

static int kodex_win_handoff_uninstall_ctrl_handler_impl(
    int *signaled_out,
    int *win32_error_out
) {
    int was_installed;
    DWORD err = ERROR_SUCCESS;

    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (signaled_out != NULL) {
        *signaled_out = 0;
    }

    AcquireSRWLockExclusive(&g_kodex_win_handoff_ctrl_lock);
    was_installed = g_kodex_win_handoff_ctrl_installed;
    g_kodex_win_handoff_ctrl_shutdown_event = NULL;
    ReleaseSRWLockExclusive(&g_kodex_win_handoff_ctrl_lock);

    if (was_installed != 0) {
        if (!SetConsoleCtrlHandler(kodex_win_handoff_ctrl_routine, FALSE)) {
            err = GetLastError();
        }
        AcquireSRWLockExclusive(&g_kodex_win_handoff_ctrl_lock);
        g_kodex_win_handoff_ctrl_installed = 0;
        ReleaseSRWLockExclusive(&g_kodex_win_handoff_ctrl_lock);
    }

    if (signaled_out != NULL) {
        *signaled_out = InterlockedCompareExchange(&g_kodex_win_handoff_ctrl_signaled, 0, 0) != 0 ? 1 : 0;
    }
    if (err != ERROR_SUCCESS) {
        kodex_win_handoff_set_err(win32_error_out, err);
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    return KODEX_WIN_HANDOFF_OK;
}

static int kodex_win_handoff_was_ctrl_signaled_impl(void) {
    return InterlockedCompareExchange(&g_kodex_win_handoff_ctrl_signaled, 0, 0) != 0 ? 1 : 0;
}

/* Dynamic list of wide environment "NAME=VALUE" entries for deterministic sorted Unicode env block. */
typedef struct kodex_win_handoff_env_entry {
    wchar_t *text;
    size_t text_len;
    size_t name_len;
} kodex_win_handoff_env_entry;

typedef struct kodex_win_handoff_env_list {
    kodex_win_handoff_env_entry *items;
    size_t count;
    size_t capacity;
} kodex_win_handoff_env_list;

static void kodex_win_handoff_env_list_free(kodex_win_handoff_env_list *list) {
    size_t i;
    if (list->items != NULL) {
        for (i = 0; i < list->count; ++i) {
            kodex_win_handoff_free(list->items[i].text);
        }
        kodex_win_handoff_free(list->items);
    }
    list->items = NULL;
    list->count = 0;
    list->capacity = 0;
}

static int kodex_win_handoff_env_list_ensure(kodex_win_handoff_env_list *list, size_t needed) {
    size_t new_cap;
    kodex_win_handoff_env_entry *new_items;

    if (needed <= list->capacity) {
        return KODEX_WIN_HANDOFF_OK;
    }
    new_cap = list->capacity == 0 ? 64 : list->capacity;
    while (new_cap < needed) {
        if (new_cap > (SIZE_MAX / 2)) {
            return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
        }
        new_cap *= 2;
    }
    if (new_cap > (SIZE_MAX / sizeof(kodex_win_handoff_env_entry))) {
        return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
    }
    new_items = (kodex_win_handoff_env_entry *)kodex_win_handoff_alloc(
        new_cap * sizeof(kodex_win_handoff_env_entry)
    );
    if (new_items == NULL) {
        return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
    }
    if (list->items != NULL && list->count > 0) {
        memcpy(new_items, list->items, list->count * sizeof(kodex_win_handoff_env_entry));
    }
    kodex_win_handoff_free(list->items);
    list->items = new_items;
    list->capacity = new_cap;
    return KODEX_WIN_HANDOFF_OK;
}

static int kodex_win_handoff_env_name_equal(
    const wchar_t *a,
    size_t a_len,
    const wchar_t *b,
    size_t b_len
) {
    if (a_len != b_len) {
        return 0;
    }
    if (a_len > (size_t)INT_MAX) {
        return 0;
    }
    return CompareStringOrdinal(a, (int)a_len, b, (int)b_len, TRUE) == CSTR_EQUAL;
}

static void kodex_win_handoff_env_list_delete(
    kodex_win_handoff_env_list *list,
    const wchar_t *name,
    size_t name_len
) {
    size_t i = 0;
    while (i < list->count) {
        if (kodex_win_handoff_env_name_equal(list->items[i].text, list->items[i].name_len, name, name_len)) {
            kodex_win_handoff_free(list->items[i].text);
            if (i + 1 < list->count) {
                memmove(
                    &list->items[i],
                    &list->items[i + 1],
                    (list->count - i - 1) * sizeof(kodex_win_handoff_env_entry)
                );
            }
            list->count -= 1;
        } else {
            i += 1;
        }
    }
}

static int kodex_win_handoff_env_list_upsert_entry(
    kodex_win_handoff_env_list *list,
    const wchar_t *name,
    size_t name_len,
    const wchar_t *value,
    size_t value_len
) {
    size_t total_len;
    wchar_t *entry_text;
    int rc;

    if (name == NULL || name_len == 0 || name_len > (size_t)INT_MAX) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    if (name_len > SIZE_MAX - value_len - 2) {
        return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
    }
    total_len = name_len + 1 + value_len;
    if ((total_len + 1) > (SIZE_MAX / sizeof(wchar_t))) {
        return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
    }
    entry_text = (wchar_t *)kodex_win_handoff_alloc((total_len + 1) * sizeof(wchar_t));
    if (entry_text == NULL) {
        return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
    }
    memcpy(entry_text, name, name_len * sizeof(wchar_t));
    entry_text[name_len] = L'=';
    if (value_len > 0 && value != NULL) {
        memcpy(entry_text + name_len + 1, value, value_len * sizeof(wchar_t));
    }
    entry_text[total_len] = L'\0';

    kodex_win_handoff_env_list_delete(list, name, name_len);
    rc = kodex_win_handoff_env_list_ensure(list, list->count + 1);
    if (rc != KODEX_WIN_HANDOFF_OK) {
        kodex_win_handoff_free(entry_text);
        return rc;
    }
    list->items[list->count].text = entry_text;
    list->items[list->count].text_len = total_len;
    list->items[list->count].name_len = name_len;
    list->count += 1;
    return KODEX_WIN_HANDOFF_OK;
}

static int kodex_win_handoff_env_list_add_raw_entry(
    kodex_win_handoff_env_list *list,
    const wchar_t *entry,
    size_t entry_len
) {
    size_t eq_pos = 0;
    size_t i;
    int found_eq = 0;
    wchar_t *copy;
    int rc;

    if (entry_len == 0) {
        return KODEX_WIN_HANDOFF_OK;
    }
    /* Leading '=' denotes hidden drive working directory entries such as '=C:=C:\dir'. */
    for (i = 1; i < entry_len; ++i) {
        if (entry[i] == L'=') {
            eq_pos = i;
            found_eq = 1;
            break;
        }
    }
    if (!found_eq || eq_pos > (size_t)INT_MAX) {
        return KODEX_WIN_HANDOFF_OK;
    }
    if ((entry_len + 1) > (SIZE_MAX / sizeof(wchar_t))) {
        return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
    }
    copy = (wchar_t *)kodex_win_handoff_alloc((entry_len + 1) * sizeof(wchar_t));
    if (copy == NULL) {
        return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
    }
    memcpy(copy, entry, entry_len * sizeof(wchar_t));
    copy[entry_len] = L'\0';

    kodex_win_handoff_env_list_delete(list, copy, eq_pos);
    rc = kodex_win_handoff_env_list_ensure(list, list->count + 1);
    if (rc != KODEX_WIN_HANDOFF_OK) {
        kodex_win_handoff_free(copy);
        return rc;
    }
    list->items[list->count].text = copy;
    list->items[list->count].text_len = entry_len;
    list->items[list->count].name_len = eq_pos;
    list->count += 1;
    return KODEX_WIN_HANDOFF_OK;
}

static int __cdecl kodex_win_handoff_env_entry_cmp(const void *lhs_ptr, const void *rhs_ptr) {
    const kodex_win_handoff_env_entry *lhs = (const kodex_win_handoff_env_entry *)lhs_ptr;
    const kodex_win_handoff_env_entry *rhs = (const kodex_win_handoff_env_entry *)rhs_ptr;
    int cmp = CompareStringOrdinal(
        lhs->text,
        (int)lhs->name_len,
        rhs->text,
        (int)rhs->name_len,
        TRUE
    );
    if (cmp == CSTR_LESS_THAN) return -1;
    if (cmp == CSTR_GREATER_THAN) return 1;
    return 0;
}

static void kodex_win_handoff_u64_to_wide(unsigned long long value, wchar_t *buf, size_t *len_out) {
    wchar_t rev[32];
    size_t n = 0;
    size_t i;

    if (value == 0) {
        buf[0] = L'0';
        buf[1] = L'\0';
        *len_out = 1;
        return;
    }
    while (value > 0 && n < 31) {
        rev[n++] = (wchar_t)(L'0' + (value % 10ULL));
        value /= 10ULL;
    }
    for (i = 0; i < n; ++i) {
        buf[i] = rev[n - 1 - i];
    }
    buf[n] = L'\0';
    *len_out = n;
}

static int kodex_win_handoff_build_env_block(
    const char *env_ops_utf8,
    int env_ops_len,
    const wchar_t *parent_handle_env_name,
    size_t parent_handle_env_name_len,
    HANDLE child_parent_sync,
    const wchar_t *shutdown_event_env_name,
    size_t shutdown_event_env_name_len,
    HANDLE child_shutdown_event,
    wchar_t **env_block_out,
    DWORD *win32_err_out
) {
    LPWCH inherited = NULL;
    const wchar_t *cursor;
    kodex_win_handoff_env_list list;
    int rc = KODEX_WIN_HANDOFF_OK;
    int pos = 0;
    wchar_t num_buf[32];
    size_t num_len = 0;
    size_t total_wchars = 1; /* Final trailing NUL of double-NUL terminated block. */
    size_t i;
    wchar_t *block = NULL;
    size_t offset = 0;

    *env_block_out = NULL;
    memset(&list, 0, sizeof(list));

    if (env_ops_len < 0 || (env_ops_len > 0 && env_ops_utf8 == NULL)) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }

    inherited = GetEnvironmentStringsW();
    if (inherited == NULL) {
        if (win32_err_out != NULL) {
            *win32_err_out = GetLastError();
        }
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }

    cursor = inherited;
    while (*cursor != L'\0') {
        size_t len = wcslen(cursor);
        rc = kodex_win_handoff_env_list_add_raw_entry(&list, cursor, len);
        if (rc != KODEX_WIN_HANDOFF_OK) {
            goto cleanup;
        }
        cursor += len + 1;
    }

    while (pos < env_ops_len) {
        char op = env_ops_utf8[pos++];
        int name_start;
        int name_end;
        wchar_t *wname = NULL;
        size_t wname_len = 0;

        if (op == '\0') {
            break;
        }
        if (op != KODEX_WIN_HANDOFF_ENV_OP_SET && op != KODEX_WIN_HANDOFF_ENV_OP_DELETE) {
            rc = KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
            goto cleanup;
        }
        name_start = pos;
        while (pos < env_ops_len && env_ops_utf8[pos] != '\0') {
            pos++;
        }
        if (pos >= env_ops_len) {
            rc = KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
            goto cleanup;
        }
        name_end = pos;
        pos++; /* Skip NUL. */
        if (name_end <= name_start) {
            rc = KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
            goto cleanup;
        }
        rc = kodex_win_handoff_utf8_to_wide_len(
            env_ops_utf8 + name_start,
            (size_t)(name_end - name_start),
            &wname,
            &wname_len,
            win32_err_out
        );
        if (rc != KODEX_WIN_HANDOFF_OK) {
            goto cleanup;
        }
        if (op == KODEX_WIN_HANDOFF_ENV_OP_DELETE) {
            kodex_win_handoff_env_list_delete(&list, wname, wname_len);
            kodex_win_handoff_free(wname);
        } else {
            int val_start = pos;
            int val_end;
            wchar_t *wval = NULL;
            size_t wval_len = 0;

            while (pos < env_ops_len && env_ops_utf8[pos] != '\0') {
                pos++;
            }
            if (pos >= env_ops_len) {
                kodex_win_handoff_free(wname);
                rc = KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
                goto cleanup;
            }
            val_end = pos;
            pos++; /* Skip NUL. */
            rc = kodex_win_handoff_utf8_to_wide_len(
                env_ops_utf8 + val_start,
                (size_t)(val_end - val_start),
                &wval,
                &wval_len,
                win32_err_out
            );
            if (rc != KODEX_WIN_HANDOFF_OK) {
                kodex_win_handoff_free(wname);
                goto cleanup;
            }
            rc = kodex_win_handoff_env_list_upsert_entry(&list, wname, wname_len, wval, wval_len);
            kodex_win_handoff_free(wval);
            kodex_win_handoff_free(wname);
            if (rc != KODEX_WIN_HANDOFF_OK) {
                goto cleanup;
            }
        }
    }

    /* Always authoritatively inject the exact duplicated inheritable handle values last. */
    kodex_win_handoff_u64_to_wide((unsigned long long)(uintptr_t)child_parent_sync, num_buf, &num_len);
    rc = kodex_win_handoff_env_list_upsert_entry(
        &list,
        parent_handle_env_name,
        parent_handle_env_name_len,
        num_buf,
        num_len
    );
    if (rc != KODEX_WIN_HANDOFF_OK) {
        goto cleanup;
    }

    kodex_win_handoff_u64_to_wide((unsigned long long)(uintptr_t)child_shutdown_event, num_buf, &num_len);
    rc = kodex_win_handoff_env_list_upsert_entry(
        &list,
        shutdown_event_env_name,
        shutdown_event_env_name_len,
        num_buf,
        num_len
    );
    if (rc != KODEX_WIN_HANDOFF_OK) {
        goto cleanup;
    }

    if (list.count > 1) {
        qsort(list.items, list.count, sizeof(kodex_win_handoff_env_entry), kodex_win_handoff_env_entry_cmp);
    }

    if (list.count == 0) {
        total_wchars = 2;
    } else {
        for (i = 0; i < list.count; ++i) {
            if (list.items[i].text_len + 1 > SIZE_MAX - total_wchars) {
                rc = KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
                goto cleanup;
            }
            total_wchars += list.items[i].text_len + 1;
        }
    }
    if (total_wchars > (SIZE_MAX / sizeof(wchar_t))) {
        rc = KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
        goto cleanup;
    }
    block = (wchar_t *)kodex_win_handoff_alloc(total_wchars * sizeof(wchar_t));
    if (block == NULL) {
        rc = KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
        goto cleanup;
    }
    if (list.count == 0) {
        block[0] = L'\0';
        block[1] = L'\0';
    } else {
        for (i = 0; i < list.count; ++i) {
            memcpy(block + offset, list.items[i].text, (list.items[i].text_len + 1) * sizeof(wchar_t));
            offset += list.items[i].text_len + 1;
        }
        block[offset] = L'\0';
    }
    *env_block_out = block;
    rc = KODEX_WIN_HANDOFF_OK;

cleanup:
    if (inherited != NULL) {
        (void)FreeEnvironmentStringsW(inherited);
    }
    kodex_win_handoff_env_list_free(&list);
    return rc;
}

static int kodex_win_handoff_open_nul_inheritable(BOOL for_write, HANDLE *handle_out, DWORD *win32_err_out) {
    SECURITY_ATTRIBUTES sa;
    HANDLE h;

    *handle_out = NULL;
    memset(&sa, 0, sizeof(sa));
    sa.nLength = sizeof(sa);
    sa.lpSecurityDescriptor = NULL;
    sa.bInheritHandle = TRUE;

    h = CreateFileW(
        L"NUL",
        for_write ? GENERIC_WRITE : GENERIC_READ,
        FILE_SHARE_READ | FILE_SHARE_WRITE,
        &sa,
        OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL,
        NULL
    );
    if (h == INVALID_HANDLE_VALUE) {
        if (win32_err_out != NULL) {
            *win32_err_out = GetLastError();
        }
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    *handle_out = h;
    return KODEX_WIN_HANDOFF_OK;
}

static int kodex_win_handoff_resolve_std_handle(
    DWORD std_id,
    BOOL for_write,
    HANDLE reuse_orig,
    HANDLE reuse_resolved,
    HANDLE reuse_nul,
    HANDLE *orig_out,
    HANDLE *resolved_out,
    BOOL *owned_out,
    BOOL *is_nul_out,
    DWORD *win32_err_out
) {
    HANDLE orig;
    DWORD flags = 0;
    DWORD ftype;

    if (orig_out != NULL) *orig_out = NULL;
    *resolved_out = NULL;
    *owned_out = FALSE;
    if (is_nul_out != NULL) *is_nul_out = FALSE;

    orig = GetStdHandle(std_id);
    if (orig != NULL && orig != INVALID_HANDLE_VALUE) {
        DWORD info_ok = GetHandleInformation(orig, &flags);
        if (info_ok != 0) {
            SetLastError(NO_ERROR);
            ftype = GetFileType(orig);
            if (ftype != FILE_TYPE_UNKNOWN || GetLastError() == NO_ERROR) {
                if (orig_out != NULL) *orig_out = orig;
                if ((flags & HANDLE_FLAG_INHERIT) != 0) {
                    *resolved_out = orig;
                    *owned_out = FALSE;
                    return KODEX_WIN_HANDOFF_OK;
                }
                if (reuse_orig != NULL && reuse_orig == orig && reuse_resolved != NULL) {
                    *resolved_out = reuse_resolved;
                    *owned_out = FALSE;
                    return KODEX_WIN_HANDOFF_OK;
                }
                {
                    HANDLE dup = NULL;
                    if (DuplicateHandle(
                        GetCurrentProcess(),
                        orig,
                        GetCurrentProcess(),
                        &dup,
                        0,
                        TRUE,
                        DUPLICATE_SAME_ACCESS
                    )) {
                        *resolved_out = dup;
                        *owned_out = TRUE;
                        return KODEX_WIN_HANDOFF_OK;
                    }
                }
            }
        }
    }

    /* Missing, invalid, or non-duplicable stream (e.g. hidden launch): bind inheritable NUL. */
    if (for_write && reuse_nul != NULL) {
        *resolved_out = reuse_nul;
        *owned_out = FALSE;
        if (is_nul_out != NULL) *is_nul_out = TRUE;
        return KODEX_WIN_HANDOFF_OK;
    }
    {
        HANDLE nul_h = NULL;
        int rc = kodex_win_handoff_open_nul_inheritable(for_write, &nul_h, win32_err_out);
        if (rc != KODEX_WIN_HANDOFF_OK) {
            return rc;
        }
        *resolved_out = nul_h;
        *owned_out = TRUE;
        if (is_nul_out != NULL) *is_nul_out = TRUE;
        return KODEX_WIN_HANDOFF_OK;
    }
}

static int kodex_win_handoff_append_unique_inheritable(
    HANDLE *list,
    DWORD *count,
    HANDLE h,
    DWORD *win32_err_out
) {
    DWORD i;
    DWORD flags = 0;

    if (h == NULL || h == INVALID_HANDLE_VALUE) {
        if (win32_err_out != NULL) {
            *win32_err_out = ERROR_INVALID_HANDLE;
        }
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    for (i = 0; i < *count; ++i) {
        if (list[i] == h) {
            return KODEX_WIN_HANDOFF_OK;
        }
    }
    if (!GetHandleInformation(h, &flags) || (flags & HANDLE_FLAG_INHERIT) == 0) {
        if (win32_err_out != NULL) {
            DWORD err = GetLastError();
            *win32_err_out = err != ERROR_SUCCESS ? err : ERROR_INVALID_PARAMETER;
        }
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    if (*count >= KODEX_WIN_HANDOFF_MAX_WHITELIST_HANDLES) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    list[*count] = h;
    *count = *count + 1;
    return KODEX_WIN_HANDOFF_OK;
}

/* Spawns the same-exe Windows foreground child with:
 * - Explicit lpApplicationName (verified entry path, no PATH search)
 * - Explicit deduplicated PROC_THREAD_ATTRIBUTE_HANDLE_LIST containing ONLY:
 *   parent SYNCHRONIZE handle, child SYNCHRONIZE shutdown event, and valid/NUL stdio handles
 * - Clean merged Unicode environment block with one-shot handle vars injected authoritatively
 * - Original console/window preserved and host Job object completely untouched */
static int kodex_win_handoff_spawn_child_impl(
    const char *executable_utf8,
    const char *command_line_utf8,
    const char *working_dir_utf8,
    const char *env_ops_utf8,
    int env_ops_len,
    long long parent_shutdown_event_raw,
    const char *parent_handle_env_name_utf8,
    const char *shutdown_event_env_name_utf8,
    long long *child_process_handle_out,
    int *child_pid_out,
    int *win32_error_out
) {
    DWORD werr = ERROR_SUCCESS;
    int rc = KODEX_WIN_HANDOFF_OK;
    wchar_t *wide_exe = NULL;
    wchar_t *wide_cmdline = NULL;
    wchar_t *wide_workdir = NULL;
    wchar_t *wide_parent_env_name = NULL;
    size_t wide_parent_env_name_len = 0;
    wchar_t *wide_shutdown_env_name = NULL;
    size_t wide_shutdown_env_name_len = 0;
    wchar_t *env_block = NULL;

    HANDLE child_parent_sync = NULL;
    HANDLE child_shutdown_event = NULL;

    HANDLE resolved_in = NULL;
    BOOL owned_in = FALSE;

    HANDLE orig_out = NULL;
    HANDLE resolved_out = NULL;
    BOOL owned_out = FALSE;
    BOOL nul_out = FALSE;

    HANDLE resolved_err = NULL;
    BOOL owned_err = FALSE;

    HANDLE whitelist[KODEX_WIN_HANDOFF_MAX_WHITELIST_HANDLES];
    DWORD whitelist_count = 0;
    SIZE_T attr_size = 0;
    LPPROC_THREAD_ATTRIBUTE_LIST attr_list = NULL;
    BOOL attr_initialized = FALSE;
    STARTUPINFOEXW startup;
    PROCESS_INFORMATION proc_info;

    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (child_process_handle_out != NULL) {
        *child_process_handle_out = 0;
    }
    if (child_pid_out != NULL) {
        *child_pid_out = 0;
    }
    if (executable_utf8 == NULL || executable_utf8[0] == '\0' ||
        command_line_utf8 == NULL || command_line_utf8[0] == '\0' ||
        parent_handle_env_name_utf8 == NULL || parent_handle_env_name_utf8[0] == '\0' ||
        shutdown_event_env_name_utf8 == NULL || shutdown_event_env_name_utf8[0] == '\0' ||
        child_process_handle_out == NULL || child_pid_out == NULL ||
        !kodex_win_handoff_is_valid_raw_handle(parent_shutdown_event_raw)) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }

    rc = kodex_win_handoff_utf8_to_wide(executable_utf8, &wide_exe, NULL, &werr);
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;

    rc = kodex_win_handoff_utf8_to_wide(command_line_utf8, &wide_cmdline, NULL, &werr);
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;

    if (working_dir_utf8 != NULL && working_dir_utf8[0] != '\0') {
        rc = kodex_win_handoff_utf8_to_wide(working_dir_utf8, &wide_workdir, NULL, &werr);
        if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;
    }

    rc = kodex_win_handoff_utf8_to_wide(
        parent_handle_env_name_utf8,
        &wide_parent_env_name,
        &wide_parent_env_name_len,
        &werr
    );
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;

    rc = kodex_win_handoff_utf8_to_wide(
        shutdown_event_env_name_utf8,
        &wide_shutdown_env_name,
        &wide_shutdown_env_name_len,
        &werr
    );
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;

    /* Create real inheritable SYNCHRONIZE-only parent process handle for child death detection. */
    if (!DuplicateHandle(
        GetCurrentProcess(),
        GetCurrentProcess(),
        GetCurrentProcess(),
        &child_parent_sync,
        SYNCHRONIZE,
        TRUE,
        0
    )) {
        werr = GetLastError();
        rc = KODEX_WIN_HANDOFF_ERR_WIN32;
        goto cleanup;
    }

    /* Create inheritable SYNCHRONIZE-only duplicate of parent's manual-reset shutdown event. */
    if (!DuplicateHandle(
        GetCurrentProcess(),
        kodex_win_handoff_from_raw(parent_shutdown_event_raw),
        GetCurrentProcess(),
        &child_shutdown_event,
        SYNCHRONIZE,
        TRUE,
        0
    )) {
        werr = GetLastError();
        rc = KODEX_WIN_HANDOFF_ERR_WIN32;
        goto cleanup;
    }

    rc = kodex_win_handoff_build_env_block(
        env_ops_utf8,
        env_ops_len,
        wide_parent_env_name,
        wide_parent_env_name_len,
        child_parent_sync,
        wide_shutdown_env_name,
        wide_shutdown_env_name_len,
        child_shutdown_event,
        &env_block,
        &werr
    );
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;

    rc = kodex_win_handoff_resolve_std_handle(
        STD_INPUT_HANDLE,
        FALSE,
        NULL,
        NULL,
        NULL,
        NULL,
        &resolved_in,
        &owned_in,
        NULL,
        &werr
    );
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;

    rc = kodex_win_handoff_resolve_std_handle(
        STD_OUTPUT_HANDLE,
        TRUE,
        NULL,
        NULL,
        NULL,
        &orig_out,
        &resolved_out,
        &owned_out,
        &nul_out,
        &werr
    );
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;

    rc = kodex_win_handoff_resolve_std_handle(
        STD_ERROR_HANDLE,
        TRUE,
        orig_out,
        resolved_out,
        nul_out ? resolved_out : NULL,
        NULL,
        &resolved_err,
        &owned_err,
        NULL,
        &werr
    );
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;

    /* Build strictly deduplicated inheritable handle whitelist. */
    rc = kodex_win_handoff_append_unique_inheritable(whitelist, &whitelist_count, child_parent_sync, &werr);
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;
    rc = kodex_win_handoff_append_unique_inheritable(whitelist, &whitelist_count, child_shutdown_event, &werr);
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;
    rc = kodex_win_handoff_append_unique_inheritable(whitelist, &whitelist_count, resolved_in, &werr);
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;
    rc = kodex_win_handoff_append_unique_inheritable(whitelist, &whitelist_count, resolved_out, &werr);
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;
    rc = kodex_win_handoff_append_unique_inheritable(whitelist, &whitelist_count, resolved_err, &werr);
    if (rc != KODEX_WIN_HANDOFF_OK) goto cleanup;

    InitializeProcThreadAttributeList(NULL, 1, 0, &attr_size);
    if (attr_size == 0) {
        werr = GetLastError();
        if (werr == ERROR_SUCCESS) werr = ERROR_GEN_FAILURE;
        rc = KODEX_WIN_HANDOFF_ERR_WIN32;
        goto cleanup;
    }
    attr_list = (LPPROC_THREAD_ATTRIBUTE_LIST)kodex_win_handoff_alloc(attr_size);
    if (attr_list == NULL) {
        rc = KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
        goto cleanup;
    }
    if (!InitializeProcThreadAttributeList(attr_list, 1, 0, &attr_size)) {
        werr = GetLastError();
        rc = KODEX_WIN_HANDOFF_ERR_WIN32;
        goto cleanup;
    }
    attr_initialized = TRUE;

    if (!UpdateProcThreadAttribute(
        attr_list,
        0,
        PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
        whitelist,
        (SIZE_T)whitelist_count * sizeof(HANDLE),
        NULL,
        NULL
    )) {
        werr = GetLastError();
        rc = KODEX_WIN_HANDOFF_ERR_WIN32;
        goto cleanup;
    }

    memset(&startup, 0, sizeof(startup));
    startup.StartupInfo.cb = sizeof(startup);
    startup.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
    startup.StartupInfo.hStdInput = resolved_in;
    startup.StartupInfo.hStdOutput = resolved_out;
    startup.StartupInfo.hStdError = resolved_err;
    startup.lpAttributeList = attr_list;

    memset(&proc_info, 0, sizeof(proc_info));
    if (!CreateProcessW(
        wide_exe,
        wide_cmdline,
        NULL,
        NULL,
        TRUE,
        EXTENDED_STARTUPINFO_PRESENT | CREATE_UNICODE_ENVIRONMENT,
        env_block,
        wide_workdir,
        &startup.StartupInfo,
        &proc_info
    )) {
        werr = GetLastError();
        rc = KODEX_WIN_HANDOFF_ERR_SPAWN_FAILED;
        goto cleanup;
    }

    (void)CloseHandle(proc_info.hThread);
    if (proc_info.hProcess == NULL || proc_info.hProcess == INVALID_HANDLE_VALUE) {
        werr = ERROR_GEN_FAILURE;
        rc = KODEX_WIN_HANDOFF_ERR_WAIT_UNKNOWN;
        goto cleanup;
    }
    *child_process_handle_out = kodex_win_handoff_to_raw(proc_info.hProcess);
    *child_pid_out = (int)proc_info.dwProcessId;
    rc = KODEX_WIN_HANDOFF_OK;

cleanup:
    if (attr_initialized) {
        DeleteProcThreadAttributeList(attr_list);
    }
    kodex_win_handoff_free(attr_list);
    kodex_win_handoff_free(env_block);
    kodex_win_handoff_free(wide_shutdown_env_name);
    kodex_win_handoff_free(wide_parent_env_name);
    kodex_win_handoff_free(wide_workdir);
    kodex_win_handoff_free(wide_cmdline);
    kodex_win_handoff_free(wide_exe);

    if (owned_err && resolved_err != NULL) (void)CloseHandle(resolved_err);
    if (owned_out && resolved_out != NULL) (void)CloseHandle(resolved_out);
    if (owned_in && resolved_in != NULL) (void)CloseHandle(resolved_in);
    if (child_shutdown_event != NULL) (void)CloseHandle(child_shutdown_event);
    if (child_parent_sync != NULL) (void)CloseHandle(child_parent_sync);

    if (rc != KODEX_WIN_HANDOFF_OK) {
        kodex_win_handoff_set_err(win32_error_out, werr);
    }
    return rc;
}

static int kodex_win_handoff_wait_child_step_impl(
    long long child_process_raw,
    long long local_shutdown_event_raw,
    long long outer_parent_sync_raw,
    int watch_outer_parent,
    long long outer_shutdown_event_raw,
    int watch_outer_shutdown,
    int timeout_ms,
    int *exit_code_out,
    int *shutdown_observed_out,
    int *win32_error_out
) {
    HANDLE handles[3];
    int kinds[3];
    DWORD count = 0;
    DWORD wait_rc;
    DWORD timeout_dword;

    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (exit_code_out != NULL) {
        *exit_code_out = 0;
    }
    if (shutdown_observed_out != NULL) {
        *shutdown_observed_out = 0;
    }
    if (!kodex_win_handoff_is_valid_raw_handle(child_process_raw) || exit_code_out == NULL) {
        kodex_win_handoff_set_err(win32_error_out, ERROR_INVALID_PARAMETER);
        return KODEX_WIN_HANDOFF_WAIT_FAILED;
    }

    handles[count] = kodex_win_handoff_from_raw(child_process_raw);
    kinds[count] = KODEX_WIN_HANDOFF_WAIT_CHILD_EXITED;
    count++;

    if (watch_outer_parent != 0 && kodex_win_handoff_is_valid_raw_handle(outer_parent_sync_raw)) {
        handles[count] = kodex_win_handoff_from_raw(outer_parent_sync_raw);
        kinds[count] = KODEX_WIN_HANDOFF_WAIT_OUTER_PARENT_EXITED;
        count++;
    }
    if (watch_outer_shutdown != 0 && kodex_win_handoff_is_valid_raw_handle(outer_shutdown_event_raw)) {
        handles[count] = kodex_win_handoff_from_raw(outer_shutdown_event_raw);
        kinds[count] = KODEX_WIN_HANDOFF_WAIT_OUTER_SHUTDOWN;
        count++;
    }

    timeout_dword = timeout_ms < 0 ? INFINITE : (DWORD)timeout_ms;
    wait_rc = WaitForMultipleObjects(count, handles, FALSE, timeout_dword);
    if (wait_rc == WAIT_TIMEOUT) {
        if (shutdown_observed_out != NULL &&
            (kodex_win_handoff_was_ctrl_signaled_impl() != 0 ||
                (kodex_win_handoff_is_valid_raw_handle(local_shutdown_event_raw) &&
                    WaitForSingleObject(kodex_win_handoff_from_raw(local_shutdown_event_raw), 0) == WAIT_OBJECT_0))) {
            *shutdown_observed_out = 1;
        }
        return KODEX_WIN_HANDOFF_WAIT_TIMEOUT;
    }
    if (wait_rc >= WAIT_OBJECT_0 && wait_rc < WAIT_OBJECT_0 + count) {
        DWORD idx = wait_rc - WAIT_OBJECT_0;
        int kind = kinds[idx];
        if (kind == KODEX_WIN_HANDOFF_WAIT_OUTER_PARENT_EXITED ||
            kind == KODEX_WIN_HANDOFF_WAIT_OUTER_SHUTDOWN) {
            /* Forward outer parent-death / shutdown immediately to the child's shutdown event. */
            if (kodex_win_handoff_is_valid_raw_handle(local_shutdown_event_raw)) {
                (void)SetEvent(kodex_win_handoff_from_raw(local_shutdown_event_raw));
            }
            if (shutdown_observed_out != NULL) {
                *shutdown_observed_out = 1;
            }
            return kind;
        }
        /* Child process exited: read real exit code and check for concurrent shutdown signal. */
        {
            DWORD code = 0;
            if (!GetExitCodeProcess(kodex_win_handoff_from_raw(child_process_raw), &code)) {
                kodex_win_handoff_set_err(win32_error_out, GetLastError());
                return KODEX_WIN_HANDOFF_WAIT_FAILED;
            }
            *exit_code_out = (int)code;
            if (shutdown_observed_out != NULL) {
                int shut = kodex_win_handoff_was_ctrl_signaled_impl() != 0 ? 1 : 0;
                if (shut == 0 && kodex_win_handoff_is_valid_raw_handle(local_shutdown_event_raw) &&
                    WaitForSingleObject(kodex_win_handoff_from_raw(local_shutdown_event_raw), 0) == WAIT_OBJECT_0) {
                    shut = 1;
                }
                if (shut == 0 && watch_outer_parent != 0 &&
                    kodex_win_handoff_is_valid_raw_handle(outer_parent_sync_raw) &&
                    WaitForSingleObject(kodex_win_handoff_from_raw(outer_parent_sync_raw), 0) == WAIT_OBJECT_0) {
                    shut = 1;
                }
                if (shut == 0 && watch_outer_shutdown != 0 &&
                    kodex_win_handoff_is_valid_raw_handle(outer_shutdown_event_raw) &&
                    WaitForSingleObject(kodex_win_handoff_from_raw(outer_shutdown_event_raw), 0) == WAIT_OBJECT_0) {
                    shut = 1;
                }
                *shutdown_observed_out = shut;
            }
            return KODEX_WIN_HANDOFF_WAIT_CHILD_EXITED;
        }
    }

    kodex_win_handoff_set_err(win32_error_out, wait_rc == WAIT_FAILED ? GetLastError() : ERROR_INVALID_HANDLE);
    return KODEX_WIN_HANDOFF_WAIT_FAILED;
}

/* Validates that raw_handle is an open inheritable kernel handle inherited from the waiting parent,
 * then immediately clears HANDLE_FLAG_INHERIT so grandchildren never inherit it. */
static int kodex_win_handoff_adopt_inherited_handle_impl(
    long long raw_handle,
    int *win32_error_out
) {
    HANDLE h;
    DWORD flags = 0;

    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (!kodex_win_handoff_is_valid_raw_handle(raw_handle)) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    h = kodex_win_handoff_from_raw(raw_handle);
    if (!GetHandleInformation(h, &flags)) {
        kodex_win_handoff_set_err(win32_error_out, GetLastError());
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    if ((flags & HANDLE_FLAG_INHERIT) == 0) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    if (!SetHandleInformation(h, HANDLE_FLAG_INHERIT, 0)) {
        kodex_win_handoff_set_err(win32_error_out, GetLastError());
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }
    return KODEX_WIN_HANDOFF_OK;
}

static int kodex_win_handoff_wait_parent_or_shutdown_impl(
    long long parent_sync_raw,
    long long shutdown_event_raw,
    int timeout_ms,
    int *win32_error_out
) {
    HANDLE handles[2];
    DWORD wait_rc;
    DWORD timeout_dword;

    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (!kodex_win_handoff_is_valid_raw_handle(parent_sync_raw) ||
        !kodex_win_handoff_is_valid_raw_handle(shutdown_event_raw)) {
        kodex_win_handoff_set_err(win32_error_out, ERROR_INVALID_PARAMETER);
        return KODEX_WIN_HANDOFF_PARENT_WATCH_FAILED;
    }
    handles[0] = kodex_win_handoff_from_raw(parent_sync_raw);
    handles[1] = kodex_win_handoff_from_raw(shutdown_event_raw);
    timeout_dword = timeout_ms < 0 ? INFINITE : (DWORD)timeout_ms;

    wait_rc = WaitForMultipleObjects(2, handles, FALSE, timeout_dword);
    if (wait_rc == WAIT_TIMEOUT) {
        return KODEX_WIN_HANDOFF_PARENT_WATCH_TIMEOUT;
    }
    if (wait_rc == WAIT_OBJECT_0) {
        return KODEX_WIN_HANDOFF_PARENT_WATCH_PARENT_EXITED;
    }
    if (wait_rc == WAIT_OBJECT_0 + 1) {
        return KODEX_WIN_HANDOFF_PARENT_WATCH_SHUTDOWN_EVENT;
    }
    kodex_win_handoff_set_err(win32_error_out, wait_rc == WAIT_FAILED ? GetLastError() : ERROR_INVALID_HANDLE);
    return KODEX_WIN_HANDOFF_PARENT_WATCH_FAILED;
}

/* Reads a one-shot environment variable into value_buf and clears it from both Win32 and CRT.
 * If value_buf_cap is too small, returns ERR_BUFFER_TOO_SMALL with required byte count in
 * value_len_out WITHOUT clearing the variable yet so the caller can retry immediately. */
static int kodex_win_handoff_take_env_var_impl(
    const char *name_utf8,
    char *value_buf,
    int value_buf_cap,
    int *value_len_out,
    int *win32_error_out
) {
    DWORD werr = ERROR_SUCCESS;
    wchar_t *wide_name = NULL;
    size_t wide_name_len = 0;
    wchar_t *wide_val = NULL;
    DWORD cap = 0;
    DWORD written = 0;
    int attempt;
    int rc;

    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (value_len_out == NULL || name_utf8 == NULL || name_utf8[0] == '\0' || value_buf_cap < 0) {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    *value_len_out = 0;

    rc = kodex_win_handoff_utf8_to_wide(name_utf8, &wide_name, &wide_name_len, &werr);
    if (rc != KODEX_WIN_HANDOFF_OK) {
        kodex_win_handoff_set_err(win32_error_out, werr);
        return rc;
    }

    for (attempt = 0; attempt < 4; ++attempt) {
        SetLastError(ERROR_SUCCESS);
        cap = GetEnvironmentVariableW(wide_name, NULL, 0);
        if (cap == 0) {
            DWORD err = GetLastError();
            if (err == ERROR_ENVVAR_NOT_FOUND) {
                (void)kodex_win_handoff_clear_wide_env_both(wide_name, wide_name_len, NULL);
                kodex_win_handoff_free(wide_name);
                return KODEX_WIN_HANDOFF_ERR_NOT_FOUND;
            }
            if (err == ERROR_SUCCESS) {
                /* Variable exists with empty value. */
                *value_len_out = 0;
                rc = kodex_win_handoff_clear_wide_env_both(wide_name, wide_name_len, &werr);
                kodex_win_handoff_free(wide_name);
                if (rc != KODEX_WIN_HANDOFF_OK) {
                    kodex_win_handoff_set_err(win32_error_out, werr);
                }
                return rc;
            }
            kodex_win_handoff_free(wide_name);
            kodex_win_handoff_set_err(win32_error_out, err);
            return KODEX_WIN_HANDOFF_ERR_WIN32;
        }

        if ((size_t)cap > (SIZE_MAX / sizeof(wchar_t))) {
            kodex_win_handoff_free(wide_name);
            return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
        }
        wide_val = (wchar_t *)kodex_win_handoff_alloc((size_t)cap * sizeof(wchar_t));
        if (wide_val == NULL) {
            kodex_win_handoff_free(wide_name);
            return KODEX_WIN_HANDOFF_ERR_NO_MEMORY;
        }
        SetLastError(ERROR_SUCCESS);
        written = GetEnvironmentVariableW(wide_name, wide_val, cap);
        if (written == 0) {
            DWORD err = GetLastError();
            kodex_win_handoff_free(wide_val);
            wide_val = NULL;
            if (err == ERROR_ENVVAR_NOT_FOUND) {
                (void)kodex_win_handoff_clear_wide_env_both(wide_name, wide_name_len, NULL);
                kodex_win_handoff_free(wide_name);
                return KODEX_WIN_HANDOFF_ERR_NOT_FOUND;
            }
            if (err == ERROR_SUCCESS) {
                *value_len_out = 0;
                rc = kodex_win_handoff_clear_wide_env_both(wide_name, wide_name_len, &werr);
                kodex_win_handoff_free(wide_name);
                if (rc != KODEX_WIN_HANDOFF_OK) {
                    kodex_win_handoff_set_err(win32_error_out, werr);
                }
                return rc;
            }
            kodex_win_handoff_free(wide_name);
            kodex_win_handoff_set_err(win32_error_out, err);
            return KODEX_WIN_HANDOFF_ERR_WIN32;
        }
        if (written < cap) {
            break;
        }
        kodex_win_handoff_free(wide_val);
        wide_val = NULL;
    }

    if (wide_val == NULL) {
        kodex_win_handoff_free(wide_name);
        kodex_win_handoff_set_err(win32_error_out, ERROR_INSUFFICIENT_BUFFER);
        return KODEX_WIN_HANDOFF_ERR_WIN32;
    }

    rc = kodex_win_handoff_wide_to_utf8_buf(
        wide_val,
        (size_t)written,
        value_buf,
        value_buf_cap,
        value_len_out,
        &werr
    );
    kodex_win_handoff_free(wide_val);
    if (rc != KODEX_WIN_HANDOFF_OK) {
        kodex_win_handoff_free(wide_name);
        if (rc == KODEX_WIN_HANDOFF_ERR_WIN32) {
            kodex_win_handoff_set_err(win32_error_out, werr);
        }
        return rc;
    }

    rc = kodex_win_handoff_clear_wide_env_both(wide_name, wide_name_len, &werr);
    kodex_win_handoff_free(wide_name);
    if (rc != KODEX_WIN_HANDOFF_OK) {
        kodex_win_handoff_set_err(win32_error_out, werr);
    }
    return rc;
}

static int kodex_win_handoff_clear_env_var_impl(
    const char *name_utf8,
    int *win32_error_out
) {
    DWORD werr = ERROR_SUCCESS;
    wchar_t *wide_name = NULL;
    size_t wide_name_len = 0;
    int rc;

    kodex_win_handoff_set_err(win32_error_out, ERROR_SUCCESS);
    if (name_utf8 == NULL || name_utf8[0] == '\0') {
        return KODEX_WIN_HANDOFF_ERR_INVALID_ARG;
    }
    rc = kodex_win_handoff_utf8_to_wide(name_utf8, &wide_name, &wide_name_len, &werr);
    if (rc != KODEX_WIN_HANDOFF_OK) {
        kodex_win_handoff_set_err(win32_error_out, werr);
        return rc;
    }
    rc = kodex_win_handoff_clear_wide_env_both(wide_name, wide_name_len, &werr);
    kodex_win_handoff_free(wide_name);
    if (rc != KODEX_WIN_HANDOFF_OK) {
        kodex_win_handoff_set_err(win32_error_out, werr);
    }
    return rc;
}

#endif /* KODEX_DAEMON_WINDOWS_HANDOFF_H */
