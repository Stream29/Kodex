#ifndef KODEX_INSTALL_WINDOWS_H
#define KODEX_INSTALL_WINDOWS_H

#ifndef _WIN32
#error "kodex_install_windows.h is only valid on Windows targets."
#endif

#if !defined(_WIN32_WINNT) || (_WIN32_WINNT < 0x0A00)
#undef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif

#if !defined(WINVER) || (WINVER < 0x0A00)
#undef WINVER
#define WINVER 0x0A00
#endif

#ifndef NTDDI_VERSION
#define NTDDI_VERSION 0x0A000006
#endif

#include <windows.h>
#include <aclapi.h>
#include <sddl.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

/*
 * Eligibility & rejection status codes shared with KodexInstallationPlatform.mingw.kt.
 * Values mirror KodexInstallationEligibility and KodexEligibilityRejectionReason.
 */
#define KODEX_WIN_ELIG_READY                   0
#define KODEX_WIN_ELIG_CREATABLE               1
#define KODEX_WIN_REJECT_UNSUPPORTED_PLATFORM  10
#define KODEX_WIN_REJECT_READ_ONLY_UNWRITABLE  11
#define KODEX_WIN_REJECT_ELEVATED_PROCESS      12
#define KODEX_WIN_REJECT_TEMP_OR_SHARED        13
#define KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED 14
#define KODEX_WIN_REJECT_SYMLINK_OR_REPARSE    15
#define KODEX_WIN_REJECT_OWNER_OR_ACL          16
#define KODEX_WIN_REJECT_NON_REGULAR           17
#define KODEX_WIN_REJECT_PATH_RESOLUTION       18

/* Atomic replace single-attempt outcomes. */
#define KODEX_WIN_REPLACE_OK     0
#define KODEX_WIN_REPLACE_BUSY   1
#define KODEX_WIN_REPLACE_FAILED (-1)

/* Owned regular file deletion outcomes. */
#define KODEX_WIN_DELETE_DELETED        0
#define KODEX_WIN_DELETE_ALREADY_ABSENT 1
#define KODEX_WIN_DELETE_BUSY           2
#define KODEX_WIN_DELETE_FAILED         (-1)

/* Windows 10 1809 (RS5 / build 17763) minimum build for FileRenameInfoEx POSIX semantics. */
#define KODEX_WIN_MIN_MAJOR_VERSION 10UL
#define KODEX_WIN_MIN_MINOR_VERSION 0UL
#define KODEX_WIN_MIN_BUILD_NUMBER  17763UL

/*
 * MinGW-w64 headers bundled with older sysroots omit the Windows 10 1809 POSIX rename/disposition
 * constants and gate FileRenameInfoEx behind _WIN32_WINNT >= 0x0A000002 (NTDDI typo).
 * Define ABI-verified equivalents explicitly.
 */
#define KODEX_WIN_FILE_INFO_DISPOSITION_EX ((FILE_INFO_BY_HANDLE_CLASS)21)
#define KODEX_WIN_FILE_INFO_RENAME_EX      ((FILE_INFO_BY_HANDLE_CLASS)22)

#define KODEX_WIN_FILE_SUPPORTS_POSIX_UNLINK_RENAME 0x00000400UL

#define KODEX_WIN_FILE_RENAME_FLAG_REPLACE_IF_EXISTS 0x00000001UL
#define KODEX_WIN_FILE_RENAME_FLAG_POSIX_SEMANTICS   0x00000002UL

#define KODEX_WIN_FILE_DISPOSITION_FLAG_DELETE          0x00000001UL
#define KODEX_WIN_FILE_DISPOSITION_FLAG_POSIX_SEMANTICS 0x00000002UL

/* Cloud placeholder attributes introduced in Windows 10 1709+ (absent in older headers). */
#define KODEX_WIN_FILE_ATTRIBUTE_RECALL_ON_OPEN        0x00040000UL
#define KODEX_WIN_FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS 0x00400000UL

/* Explicit unique release identity record embedded in read-only PE32+ section ".kdxrel". */
#define KODEX_WIN_RELEASE_SECTION_NAME ".kdxrel"
#define KODEX_WIN_RELEASE_MAGIC_LEN    8U
#define KODEX_WIN_RELEASE_FORMAT_V1    1U
#define KODEX_WIN_RELEASE_ID_MIN_LEN   16U
#define KODEX_WIN_RELEASE_ID_MAX_LEN   127U
#define KODEX_WIN_RELEASE_ID_SLOT_LEN  128U
#define KODEX_WIN_RELEASE_MAX_SECTION  4096U

#define KODEX_WIN_MAX_PATH_CHARS 32768

typedef struct kodex_win_file_rename_info_ex {
    DWORD Flags;
    HANDLE RootDirectory;
    DWORD FileNameLength;
    WCHAR FileName[1];
} kodex_win_file_rename_info_ex;

typedef struct kodex_win_file_disposition_info_ex {
    DWORD Flags;
} kodex_win_file_disposition_info_ex;

#pragma pack(push, 1)
typedef struct kodex_win_release_id_record {
    uint8_t magic[8];
    uint32_t format_version;
    uint32_t id_length;
    char id[128];
} kodex_win_release_id_record;
#pragma pack(pop)

typedef char kodex_assert_rename_flags_offset[(offsetof(kodex_win_file_rename_info_ex, Flags) == 0) ? 1 : -1];
typedef char kodex_assert_rename_root_offset[(offsetof(kodex_win_file_rename_info_ex, RootDirectory) == sizeof(HANDLE)) ? 1 : -1];
typedef char kodex_assert_rename_len_offset[(offsetof(kodex_win_file_rename_info_ex, FileNameLength) == sizeof(HANDLE) * 2) ? 1 : -1];
typedef char kodex_assert_rename_name_offset[(offsetof(kodex_win_file_rename_info_ex, FileName) == sizeof(HANDLE) * 2 + sizeof(DWORD)) ? 1 : -1];
typedef char kodex_assert_disp_ex_size[(sizeof(kodex_win_file_disposition_info_ex) == sizeof(DWORD)) ? 1 : -1];
typedef char kodex_assert_relid_record_size[(sizeof(kodex_win_release_id_record) == 144) ? 1 : -1];

#if defined(KODEX_WINDOWS_RELEASE_ID_TOKEN) || defined(KODEX_WINDOWS_RELEASE_ID)
#if defined(KODEX_WINDOWS_RELEASE_ID_TOKEN)
#define KODEX_WIN_RELID_STR_IMPL(x) #x
#define KODEX_WIN_RELID_STR(x) KODEX_WIN_RELID_STR_IMPL(x)
#define KODEX_WIN_RELID_LITERAL KODEX_WIN_RELID_STR(KODEX_WINDOWS_RELEASE_ID_TOKEN)
#else
#define KODEX_WIN_RELID_LITERAL KODEX_WINDOWS_RELEASE_ID
#endif
typedef char kodex_assert_relid_min[(sizeof(KODEX_WIN_RELID_LITERAL) - 1U >= KODEX_WIN_RELEASE_ID_MIN_LEN) ? 1 : -1];
typedef char kodex_assert_relid_max[(sizeof(KODEX_WIN_RELID_LITERAL) - 1U <= KODEX_WIN_RELEASE_ID_MAX_LEN) ? 1 : -1];
__attribute__((section(KODEX_WIN_RELEASE_SECTION_NAME), used, aligned(4)))
static const kodex_win_release_id_record kodex_win_embedded_release_record = {
    { 'K', 'D', 'X', 'R', 'E', 'L', 'I', 'D' },
    KODEX_WIN_RELEASE_FORMAT_V1,
    (uint32_t)(sizeof(KODEX_WIN_RELID_LITERAL) - 1U),
    KODEX_WIN_RELID_LITERAL
};
#else
/*
 * Unstamped 144-byte placeholder in read-only ".kdxrel" section.
 * Magic "KDXPLACE", format_version 0, and id_length 0 are strictly rejected by
 * kodex_win_validate_release_id_buffer so unstamped binaries fail closed (Unavailable).
 * The app-cli mingwX64 executable link step deterministically stamps this slot with magic
 * "KDXRELID", version 1, and a content-derived unique release identifier.
 */
__attribute__((section(KODEX_WIN_RELEASE_SECTION_NAME), used, aligned(4)))
static const kodex_win_release_id_record kodex_win_embedded_release_record = {
    { 'K', 'D', 'X', 'P', 'L', 'A', 'C', 'E' },
    0U,
    0U,
    { 0 }
};
#endif

/* ACL write/modify/takeover bit masks. */
#define KODEX_WIN_DIR_MUTATE_MASK ( \
    FILE_ADD_FILE | FILE_ADD_SUBDIRECTORY | FILE_WRITE_EA | \
    FILE_DELETE_CHILD | FILE_WRITE_ATTRIBUTES | \
    DELETE | WRITE_DAC | WRITE_OWNER | \
    GENERIC_WRITE | GENERIC_ALL | MAXIMUM_ALLOWED \
)

/*
 * On stock Windows 10/11 volume roots (e.g. C:\), BUILTIN\Users and Authenticated Users hold
 * FILE_ADD_SUBDIRECTORY (create new top-level folder) without FILE_DELETE_CHILD, DELETE,
 * FILE_ADD_FILE, WRITE_DAC, or WRITE_OWNER. Existing subdirectories such as C:\Users cannot
 * be deleted, renamed, or replaced with FILE_ADD_SUBDIRECTORY alone.
 */
#define KODEX_WIN_ROOT_ANCESTOR_FORBIDDEN_MASK (KODEX_WIN_DIR_MUTATE_MASK & ~((DWORD)FILE_ADD_SUBDIRECTORY))

#define KODEX_WIN_FILE_MUTATE_MASK ( \
    FILE_WRITE_DATA | FILE_APPEND_DATA | FILE_WRITE_EA | \
    FILE_WRITE_ATTRIBUTES | DELETE | WRITE_DAC | WRITE_OWNER | \
    GENERIC_WRITE | GENERIC_ALL | MAXIMUM_ALLOWED \
)

#define KODEX_WIN_PRIVATE_FILE_FORBIDDEN_MASK ( \
    KODEX_WIN_FILE_MUTATE_MASK | FILE_READ_DATA | FILE_READ_EA | GENERIC_READ \
)

#define KODEX_WIN_DIR_REQUIRED_USER_ACCESS ( \
    FILE_LIST_DIRECTORY | FILE_ADD_FILE | FILE_ADD_SUBDIRECTORY | \
    FILE_DELETE_CHILD | FILE_TRAVERSE | FILE_READ_ATTRIBUTES | READ_CONTROL \
)

#define KODEX_WIN_CREATABLE_PARENT_USER_ACCESS ( \
    FILE_ADD_SUBDIRECTORY | FILE_TRAVERSE | FILE_READ_ATTRIBUTES | READ_CONTROL \
)

typedef enum kodex_win_acl_role {
    KODEX_WIN_ACL_ROOT_ANCESTOR = 0,
    KODEX_WIN_ACL_EXISTING_ANCESTOR = 1,
    KODEX_WIN_ACL_CREATABLE_PARENT = 2,
    KODEX_WIN_ACL_TARGET_INSTALL_DIR = 3,
    KODEX_WIN_ACL_REGULAR_FILE = 4,
    KODEX_WIN_ACL_PRIVATE_FILE = 5
} kodex_win_acl_role;

typedef LONG (WINAPI *kodex_win_rtl_get_version_fn)(PRTL_OSVERSIONINFOW);

typedef struct kodex_win_user_context {
    HANDLE process_token;
    HANDLE imp_token;
    TOKEN_USER *token_user;
    PSID user_sid;
    PSID trusted_installer_sid;
} kodex_win_user_context;

typedef struct kodex_win_dir_iter {
    HANDLE find_handle;
    WIN32_FIND_DATAW data;
    int has_current;
} kodex_win_dir_iter;

/* ---- Utility helpers ---- */

static inline void kodex_win_set_detail(char *buf, int cap, const char *msg) {
    if (buf == NULL || cap <= 0) return;
    if (msg == NULL) {
        buf[0] = '\0';
        return;
    }
    size_t len = strlen(msg);
    if (len >= (size_t)cap) len = (size_t)cap - 1;
    memcpy(buf, msg, len);
    buf[len] = '\0';
}

static inline void kodex_win_set_detail_err(char *buf, int cap, const char *prefix, DWORD err) {
    if (buf == NULL || cap <= 0) return;
    int n = snprintf(buf, (size_t)cap, "%s (Windows error %lu)", prefix, (unsigned long)err);
    if (n < 0) buf[0] = '\0';
}

static inline WCHAR *kodex_win_utf8_to_wide(const char *utf8) {
    if (utf8 == NULL || utf8[0] == '\0') return NULL;
    int count = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, utf8, -1, NULL, 0);
    if (count <= 0 || count > KODEX_WIN_MAX_PATH_CHARS) return NULL;
    WCHAR *wide = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, (size_t)count * sizeof(WCHAR));
    if (wide == NULL) return NULL;
    if (MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, utf8, -1, wide, count) <= 0) {
        HeapFree(GetProcessHeap(), 0, wide);
        return NULL;
    }
    return wide;
}

static inline int kodex_win_wide_to_utf8_buf(const WCHAR *wide, char *out, int cap) {
    if (wide == NULL || out == NULL || cap <= 0) return 0;
    if (wide[0] == L'\0') {
        out[0] = '\0';
        return 1;
    }
#ifdef WC_ERR_INVALID_CHARS
    DWORD flags = WC_ERR_INVALID_CHARS;
#else
    DWORD flags = 0;
#endif
    int needed = WideCharToMultiByte(CP_UTF8, flags, wide, -1, NULL, 0, NULL, NULL);
    if (needed <= 0 || needed > cap) return 0;
    if (WideCharToMultiByte(CP_UTF8, flags, wide, -1, out, cap, NULL, NULL) <= 0) return 0;
    return 1;
}

static inline int kodex_win_is_ascii_alpha(WCHAR c) {
    return (c >= L'A' && c <= L'Z') || (c >= L'a' && c <= L'z');
}

static inline WCHAR kodex_win_ascii_upper(WCHAR c) {
    return (c >= L'a' && c <= L'z') ? (WCHAR)(c - (L'a' - L'A')) : c;
}

static inline WCHAR kodex_win_ascii_lower(WCHAR c) {
    return (c >= L'A' && c <= L'Z') ? (WCHAR)(c + (L'a' - L'A')) : c;
}

static inline int kodex_win_is_drive_root_path(const WCHAR *p) {
    return p != NULL && kodex_win_is_ascii_alpha(p[0]) && p[1] == L':' && p[2] == L'\\' && p[3] == L'\0';
}

static inline int kodex_win_is_reserved_component(const WCHAR *seg, size_t len) {
    if (len == 0) return 1;
    if ((len == 1 && seg[0] == L'.') || (len == 2 && seg[0] == L'.' && seg[1] == L'.')) return 1;
    if (seg[len - 1] == L' ' || seg[len - 1] == L'.') return 1;
    for (size_t i = 0; i < len; i++) {
        WCHAR c = seg[i];
        if (c < 0x20 || c == L'\\' || c == L'/' || c == L':' || c == L'*' ||
            c == L'?' || c == L'"' || c == L'<' || c == L'>' || c == L'|') {
            return 1;
        }
    }
    /* Reject DOS device names (CON, PRN, AUX, NUL, COM1..COM9, LPT1..LPT9) with or without extension. */
    size_t base_len = 0;
    while (base_len < len && seg[base_len] != L'.') base_len++;
    if (base_len == 3) {
        WCHAR a = kodex_win_ascii_upper(seg[0]);
        WCHAR b = kodex_win_ascii_upper(seg[1]);
        WCHAR c = kodex_win_ascii_upper(seg[2]);
        if ((a == L'C' && b == L'O' && c == L'N') ||
            (a == L'P' && b == L'R' && c == L'N') ||
            (a == L'A' && b == L'U' && c == L'X') ||
            (a == L'N' && b == L'U' && c == L'L')) {
            return 1;
        }
    } else if (base_len == 4) {
        WCHAR a = kodex_win_ascii_upper(seg[0]);
        WCHAR b = kodex_win_ascii_upper(seg[1]);
        WCHAR c = kodex_win_ascii_upper(seg[2]);
        WCHAR d = seg[3];
        if (d >= L'1' && d <= L'9') {
            if ((a == L'C' && b == L'O' && c == L'M') ||
                (a == L'L' && b == L'P' && c == L'T')) {
                return 1;
            }
        }
    }
    return 0;
}

/*
 * Builds an API-ready wide path, adding the extended-length prefix \\?\ only when needed (>= 248 chars)
 * on normalized local drive paths X:\... . Caller frees via HeapFree.
 */
static inline WCHAR *kodex_win_to_api_path(const WCHAR *normalized) {
    if (normalized == NULL) return NULL;
    size_t len = wcslen(normalized);
    int need_prefix = (len >= 248 && kodex_win_is_ascii_alpha(normalized[0]) &&
                       normalized[1] == L':' && normalized[2] == L'\\');
    size_t total = (need_prefix ? 4U : 0U) + len + 1U;
    WCHAR *out = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, total * sizeof(WCHAR));
    if (out == NULL) return NULL;
    if (need_prefix) {
        memcpy(out, L"\\\\?\\", 4U * sizeof(WCHAR));
        memcpy(out + 4U, normalized, (len + 1U) * sizeof(WCHAR));
    } else {
        memcpy(out, normalized, (len + 1U) * sizeof(WCHAR));
    }
    return out;
}

/*
 * Validates and normalizes an input UTF-8 path to a local Windows drive path X:\... without
 * trailing backslash (except X:\). Rejects UNC, device paths, ADS, control characters, and wildcards.
 */
static inline WCHAR *kodex_win_normalize_local_path(const char *utf8, int *reject_reason_out, char *detail_out, int detail_cap) {
    WCHAR *raw = kodex_win_utf8_to_wide(utf8);
    if (raw == NULL) {
        if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
        kodex_win_set_detail(detail_out, detail_cap, "Path is empty or not valid UTF-8.");
        return NULL;
    }
    size_t raw_len = wcslen(raw);
    if (raw_len >= 2 && ((raw[0] == L'\\' && raw[1] == L'\\') || (raw[0] == L'/' && raw[1] == L'/'))) {
        HeapFree(GetProcessHeap(), 0, raw);
        if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
        kodex_win_set_detail(detail_out, detail_cap, "UNC and device-namespace paths are not supported for managed installations.");
        return NULL;
    }
    if (raw_len >= 4 && raw[0] == L'\\' && raw[1] == L'?' && raw[2] == L'?' && raw[3] == L'\\') {
        HeapFree(GetProcessHeap(), 0, raw);
        if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
        kodex_win_set_detail(detail_out, detail_cap, "NT object namespace paths are not supported.");
        return NULL;
    }
    for (size_t i = 0; i < raw_len; i++) {
        WCHAR c = raw[i];
        if (c == L'/') {
            raw[i] = L'\\';
            c = L'\\';
        }
        if (c < 0x20 || c == L'*' || c == L'?' || c == L'"' || c == L'<' || c == L'>' || c == L'|') {
            HeapFree(GetProcessHeap(), 0, raw);
            if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
            kodex_win_set_detail(detail_out, detail_cap, "Path contains illegal Windows filename characters.");
            return NULL;
        }
        if (c == L':' && i != 1) {
            HeapFree(GetProcessHeap(), 0, raw);
            if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
            kodex_win_set_detail(detail_out, detail_cap, "Alternate data streams and non-drive colons are rejected.");
            return NULL;
        }
    }

    DWORD needed = GetFullPathNameW(raw, 0, NULL, NULL);
    if (needed == 0 || needed > KODEX_WIN_MAX_PATH_CHARS) {
        DWORD err = GetLastError();
        HeapFree(GetProcessHeap(), 0, raw);
        if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
        kodex_win_set_detail_err(detail_out, detail_cap, "GetFullPathNameW failed", err);
        return NULL;
    }
    WCHAR *full = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, ((size_t)needed + 4U) * sizeof(WCHAR));
    if (full == NULL) {
        HeapFree(GetProcessHeap(), 0, raw);
        if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory normalizing path.");
        return NULL;
    }
    DWORD written = GetFullPathNameW(raw, needed + 2U, full, NULL);
    DWORD err = GetLastError();
    HeapFree(GetProcessHeap(), 0, raw);
    if (written == 0 || written >= needed + 2U) {
        HeapFree(GetProcessHeap(), 0, full);
        if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
        kodex_win_set_detail_err(detail_out, detail_cap, "GetFullPathNameW failed", err);
        return NULL;
    }

    /* Require a drive-rooted local DOS path X:\... */
    if (written < 3 || !kodex_win_is_ascii_alpha(full[0]) || full[1] != L':' || full[2] != L'\\') {
        HeapFree(GetProcessHeap(), 0, full);
        if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
        kodex_win_set_detail(detail_out, detail_cap, "Resolved path is not a local Windows drive-rooted path.");
        return NULL;
    }
    full[0] = kodex_win_ascii_upper(full[0]);
    while (written > 3 && full[written - 1] == L'\\') {
        full[--written] = L'\0';
    }
    for (size_t i = 2; i < (size_t)written; i++) {
        if (full[i] == L':') {
            HeapFree(GetProcessHeap(), 0, full);
            if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
            kodex_win_set_detail(detail_out, detail_cap, "Resolved path contains unexpected colon.");
            return NULL;
        }
    }
    return full;
}

static inline int kodex_win_extract_parent_and_name(const WCHAR *full_path, WCHAR **parent_out, const WCHAR **name_out) {
    size_t len = wcslen(full_path);
    if (len <= 3) return 0;
    size_t sep = len;
    while (sep > 2 && full_path[sep - 1] != L'\\') sep--;
    if (sep <= 2 || sep >= len) return 0;
    const WCHAR *name = full_path + sep;
    if (kodex_win_is_reserved_component(name, len - sep)) return 0;
    size_t parent_len = (sep == 3) ? 3U : (sep - 1U);
    WCHAR *parent = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, (parent_len + 1U) * sizeof(WCHAR));
    if (parent == NULL) return 0;
    memcpy(parent, full_path, parent_len * sizeof(WCHAR));
    parent[parent_len] = L'\0';
    *parent_out = parent;
    *name_out = name;
    return 1;
}

static inline WCHAR *kodex_win_join_child(const WCHAR *dir, const WCHAR *name) {
    size_t dlen = wcslen(dir);
    size_t nlen = wcslen(name);
    if (nlen == 0 || kodex_win_is_reserved_component(name, nlen)) return NULL;
    int need_sep = (dlen > 0 && dir[dlen - 1] != L'\\');
    size_t total = dlen + (need_sep ? 1U : 0U) + nlen + 1U;
    if (total > KODEX_WIN_MAX_PATH_CHARS) return NULL;
    WCHAR *out = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, total * sizeof(WCHAR));
    if (out == NULL) return NULL;
    memcpy(out, dir, dlen * sizeof(WCHAR));
    size_t pos = dlen;
    if (need_sep) out[pos++] = L'\\';
    memcpy(out + pos, name, (nlen + 1U) * sizeof(WCHAR));
    return out;
}

/*
 * Returns normalized final DOS path (stripped of leading \\?\), or NULL if UNC/device/failed.
 */
static inline WCHAR *kodex_win_get_final_dos_path(HANDLE h, int *is_remote_out) {
    if (is_remote_out) *is_remote_out = 0;
    DWORD cap = 512;
    while (cap <= KODEX_WIN_MAX_PATH_CHARS) {
        WCHAR *buf = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, ((size_t)cap + 2U) * sizeof(WCHAR));
        if (buf == NULL) return NULL;
        DWORD len = GetFinalPathNameByHandleW(h, buf, cap, VOLUME_NAME_DOS | FILE_NAME_NORMALIZED);
        if (len == 0) {
            HeapFree(GetProcessHeap(), 0, buf);
            return NULL;
        }
        if (len >= cap) {
            HeapFree(GetProcessHeap(), 0, buf);
            if (len >= KODEX_WIN_MAX_PATH_CHARS) return NULL;
            cap = len + 1U;
            continue;
        }
        if (len >= 8 && _wcsnicmp(buf, L"\\\\?\\UNC\\", 8) == 0) {
            HeapFree(GetProcessHeap(), 0, buf);
            if (is_remote_out) *is_remote_out = 1;
            return NULL;
        }
        if (len >= 7 && wcsncmp(buf, L"\\\\?\\", 4) == 0 &&
            kodex_win_is_ascii_alpha(buf[4]) && buf[5] == L':' && buf[6] == L'\\') {
            size_t out_len = (size_t)len - 4U;
            memmove(buf, buf + 4, (out_len + 1U) * sizeof(WCHAR));
            buf[0] = kodex_win_ascii_upper(buf[0]);
            while (out_len > 3 && buf[out_len - 1] == L'\\') {
                buf[--out_len] = L'\0';
            }
            return buf;
        }
        HeapFree(GetProcessHeap(), 0, buf);
        return NULL;
    }
    return NULL;
}

static inline int kodex_win_count_path_segments(const WCHAR *path) {
    if (path == NULL || !kodex_win_is_ascii_alpha(path[0]) || path[1] != L':' || path[2] != L'\\') return 0;
    int count = 1; /* drive root */
    const WCHAR *p = path + 3;
    while (*p != L'\0') {
        if (*p == L'\\') {
            p++;
            continue;
        }
        count++;
        while (*p != L'\0' && *p != L'\\') p++;
    }
    return count;
}

static inline int kodex_win_path_is_same_or_under(const WCHAR *candidate, const WCHAR *root) {
    if (candidate == NULL || root == NULL) return 0;
    size_t rlen = wcslen(root);
    while (rlen > 3 && root[rlen - 1] == L'\\') rlen--;
    if (rlen == 0) return 0;
    size_t clen = wcslen(candidate);
    if (clen < rlen) return 0;
    if (_wcsnicmp(candidate, root, rlen) != 0) return 0;
    if (clen == rlen) return 1;
    if (rlen == 3 && root[2] == L'\\') return 1;
    return candidate[rlen] == L'\\';
}

/* ---- OS version & elevation checks ---- */

static inline int kodex_win_check_os_1809_plus(char *detail_out, int detail_cap) {
    HMODULE ntdll = GetModuleHandleW(L"ntdll.dll");
    if (ntdll == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Unable to locate ntdll.dll for Windows version verification.");
        return 0;
    }
    kodex_win_rtl_get_version_fn rtl_get_version =
        (kodex_win_rtl_get_version_fn)(intptr_t)GetProcAddress(ntdll, "RtlGetVersion");
    if (rtl_get_version == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Unable to resolve RtlGetVersion from ntdll.dll.");
        return 0;
    }
    RTL_OSVERSIONINFOW ver;
    ZeroMemory(&ver, sizeof(ver));
    ver.dwOSVersionInfoSize = sizeof(ver);
    if (rtl_get_version(&ver) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "RtlGetVersion failed.");
        return 0;
    }
    int supported =
        (ver.dwMajorVersion > KODEX_WIN_MIN_MAJOR_VERSION) ||
        (ver.dwMajorVersion == KODEX_WIN_MIN_MAJOR_VERSION && ver.dwMinorVersion > KODEX_WIN_MIN_MINOR_VERSION) ||
        (ver.dwMajorVersion == KODEX_WIN_MIN_MAJOR_VERSION && ver.dwMinorVersion == KODEX_WIN_MIN_MINOR_VERSION &&
         ver.dwBuildNumber >= KODEX_WIN_MIN_BUILD_NUMBER);
    if (!supported) {
        snprintf(
            detail_out,
            detail_cap > 0 ? (size_t)detail_cap : 0U,
            "Windows 10 1809 (build 17763) or newer is required; host reports %lu.%lu.%lu.",
            (unsigned long)ver.dwMajorVersion,
            (unsigned long)ver.dwMinorVersion,
            (unsigned long)ver.dwBuildNumber
        );
        return 0;
    }
    return 1;
}

static inline void kodex_win_free_user_context(kodex_win_user_context *ctx) {
    if (ctx == NULL) return;
    if (ctx->trusted_installer_sid != NULL) {
        LocalFree(ctx->trusted_installer_sid);
        ctx->trusted_installer_sid = NULL;
    }
    if (ctx->token_user != NULL) {
        HeapFree(GetProcessHeap(), 0, ctx->token_user);
        ctx->token_user = NULL;
    }
    if (ctx->imp_token != NULL) {
        CloseHandle(ctx->imp_token);
        ctx->imp_token = NULL;
    }
    if (ctx->process_token != NULL) {
        CloseHandle(ctx->process_token);
        ctx->process_token = NULL;
    }
    ctx->user_sid = NULL;
}

static inline int kodex_win_init_user_context(kodex_win_user_context *ctx, char *detail_out, int detail_cap) {
    ZeroMemory(ctx, sizeof(*ctx));
    if (!OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY | TOKEN_DUPLICATE, &ctx->process_token)) {
        kodex_win_set_detail_err(detail_out, detail_cap, "OpenProcessToken failed", GetLastError());
        return 0;
    }
    DWORD size = 0;
    if (GetTokenInformation(ctx->process_token, TokenUser, NULL, 0, &size) ||
        GetLastError() != ERROR_INSUFFICIENT_BUFFER || size == 0) {
        kodex_win_set_detail_err(detail_out, detail_cap, "GetTokenInformation(TokenUser) size query failed", GetLastError());
        kodex_win_free_user_context(ctx);
        return 0;
    }
    ctx->token_user = (TOKEN_USER *)HeapAlloc(GetProcessHeap(), 0, size);
    if (ctx->token_user == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory allocating TokenUser.");
        kodex_win_free_user_context(ctx);
        return 0;
    }
    if (!GetTokenInformation(ctx->process_token, TokenUser, ctx->token_user, size, &size) ||
        ctx->token_user->User.Sid == NULL || !IsValidSid(ctx->token_user->User.Sid)) {
        kodex_win_set_detail_err(detail_out, detail_cap, "GetTokenInformation(TokenUser) failed", GetLastError());
        kodex_win_free_user_context(ctx);
        return 0;
    }
    ctx->user_sid = ctx->token_user->User.Sid;
    if (!DuplicateToken(ctx->process_token, SecurityImpersonation, &ctx->imp_token)) {
        kodex_win_set_detail_err(detail_out, detail_cap, "DuplicateToken(SecurityImpersonation) failed", GetLastError());
        kodex_win_free_user_context(ctx);
        return 0;
    }
    /* Optional NT SERVICE\TrustedInstaller SID for stock Windows OS ancestor directories (C:\, C:\Users). */
    ConvertStringSidToSidW(
        L"S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464",
        &ctx->trusted_installer_sid
    );
    return 1;
}

static inline int kodex_win_check_not_elevated(const kodex_win_user_context *ctx, char *detail_out, int detail_cap) {
    if (IsWellKnownSid(ctx->user_sid, WinLocalSystemSid) ||
        IsWellKnownSid(ctx->user_sid, WinLocalServiceSid) ||
        IsWellKnownSid(ctx->user_sid, WinNetworkServiceSid) ||
        IsWellKnownSid(ctx->user_sid, WinBuiltinAdministratorsSid)) {
        kodex_win_set_detail(detail_out, detail_cap, "Managed self-update refuses built-in system or administrator accounts.");
        return 0;
    }

    TOKEN_ELEVATION elev;
    DWORD out_len = 0;
    if (!GetTokenInformation(ctx->process_token, TokenElevation, &elev, sizeof(elev), &out_len)) {
        kodex_win_set_detail_err(detail_out, detail_cap, "GetTokenInformation(TokenElevation) failed", GetLastError());
        return 0;
    }
    if (elev.TokenIsElevated != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Managed self-update is rejected in elevated Windows processes.");
        return 0;
    }

    TOKEN_ELEVATION_TYPE elev_type = TokenElevationTypeDefault;
    if (!GetTokenInformation(ctx->process_token, TokenElevationType, &elev_type, sizeof(elev_type), &out_len)) {
        kodex_win_set_detail_err(detail_out, detail_cap, "GetTokenInformation(TokenElevationType) failed", GetLastError());
        return 0;
    }
    if (elev_type == TokenElevationTypeFull) {
        kodex_win_set_detail(detail_out, detail_cap, "Managed self-update is rejected for full-elevation tokens.");
        return 0;
    }

    /* Check active Administrators group membership (catches UAC-disabled admin tokens). */
    BYTE admin_sid_buf[SECURITY_MAX_SID_SIZE];
    DWORD admin_sid_len = sizeof(admin_sid_buf);
    if (!CreateWellKnownSid(WinBuiltinAdministratorsSid, NULL, (PSID)admin_sid_buf, &admin_sid_len)) {
        kodex_win_set_detail_err(detail_out, detail_cap, "CreateWellKnownSid(Administrators) failed", GetLastError());
        return 0;
    }
    BOOL is_admin = TRUE;
    if (!CheckTokenMembership(ctx->imp_token, (PSID)admin_sid_buf, &is_admin)) {
        kodex_win_set_detail_err(detail_out, detail_cap, "CheckTokenMembership(Administrators) failed", GetLastError());
        return 0;
    }
    if (is_admin != FALSE) {
        kodex_win_set_detail(detail_out, detail_cap, "Managed self-update refuses active Administrators membership.");
        return 0;
    }

    /* Check token integrity level: reject High/System (>= 0x3000) and Low/Untrusted (< 0x2000). */
    DWORD il_size = 0;
    if (GetTokenInformation(ctx->process_token, TokenIntegrityLevel, NULL, 0, &il_size) ||
        GetLastError() != ERROR_INSUFFICIENT_BUFFER || il_size == 0) {
        kodex_win_set_detail_err(detail_out, detail_cap, "GetTokenInformation(TokenIntegrityLevel) size query failed", GetLastError());
        return 0;
    }
    TOKEN_MANDATORY_LABEL *label = (TOKEN_MANDATORY_LABEL *)HeapAlloc(GetProcessHeap(), 0, il_size);
    if (label == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory querying token integrity level.");
        return 0;
    }
    int il_ok = 0;
    if (GetTokenInformation(ctx->process_token, TokenIntegrityLevel, label, il_size, &il_size) &&
        label->Label.Sid != NULL && IsValidSid(label->Label.Sid)) {
        PUCHAR count_ptr = GetSidSubAuthorityCount(label->Label.Sid);
        if (count_ptr != NULL && *count_ptr > 0) {
            DWORD rid = *GetSidSubAuthority(label->Label.Sid, (DWORD)(*count_ptr - 1));
            if (rid >= (DWORD)SECURITY_MANDATORY_HIGH_RID) {
                kodex_win_set_detail(detail_out, detail_cap, "Managed self-update is rejected at High or System integrity level.");
            } else if (rid < (DWORD)SECURITY_MANDATORY_MEDIUM_RID) {
                kodex_win_set_detail(detail_out, detail_cap, "Managed self-update requires at least Medium integrity level.");
            } else {
                il_ok = 1;
            }
        } else {
            kodex_win_set_detail(detail_out, detail_cap, "Token integrity SID has no sub-authorities.");
        }
    } else {
        kodex_win_set_detail_err(detail_out, detail_cap, "GetTokenInformation(TokenIntegrityLevel) failed", GetLastError());
    }
    HeapFree(GetProcessHeap(), 0, label);
    return il_ok;
}

/* ---- ACL inspection & restricted DACL creation ---- */

static inline int kodex_win_sid_is_trusted(
    const kodex_win_user_context *ctx,
    PSID sid,
    int allow_trusted_installer
) {
    if (sid == NULL || !IsValidSid(sid)) return 0;
    if (EqualSid(sid, ctx->user_sid)) return 1;
    if (IsWellKnownSid(sid, WinLocalSystemSid)) return 1;
    if (IsWellKnownSid(sid, WinBuiltinAdministratorsSid)) return 1;
    if (allow_trusted_installer && ctx->trusted_installer_sid != NULL &&
        EqualSid(sid, ctx->trusted_installer_sid)) {
        return 1;
    }
    return 0;
}

static inline int kodex_win_access_check(
    PSECURITY_DESCRIPTOR sd,
    HANDLE imp_token,
    DWORD desired_access
) {
    GENERIC_MAPPING mapping;
    mapping.GenericRead = FILE_GENERIC_READ;
    mapping.GenericWrite = FILE_GENERIC_WRITE;
    mapping.GenericExecute = FILE_GENERIC_EXECUTE;
    mapping.GenericAll = FILE_ALL_ACCESS;

    DWORD mapped_desired = desired_access;
    MapGenericMask(&mapped_desired, &mapping);

    BYTE priv_buf[sizeof(PRIVILEGE_SET) + 32U * sizeof(LUID_AND_ATTRIBUTES)];
    DWORD priv_len = sizeof(priv_buf);
    DWORD granted = 0;
    BOOL access_status = FALSE;
    if (!AccessCheck(
            sd,
            imp_token,
            mapped_desired,
            &mapping,
            (PPRIVILEGE_SET)priv_buf,
            &priv_len,
            &granted,
            &access_status)) {
        return 0;
    }
    return access_status != FALSE && ((granted & mapped_desired) == mapped_desired);
}

/*
 * Inspects owner, DACL, and optional AccessCheck directly on an open file/directory handle.
 * Returns 0 if verified, or a KODEX_WIN_REJECT_* code on violation.
 */
static inline int kodex_win_verify_handle_security(
    HANDLE h,
    const kodex_win_user_context *ctx,
    kodex_win_acl_role role,
    DWORD required_user_access,
    int *executable_out,
    char *detail_out,
    int detail_cap
) {
    PSID owner_sid = NULL;
    PACL dacl = NULL;
    PSECURITY_DESCRIPTOR sd = NULL;
    DWORD sec_err = GetSecurityInfo(
        h,
        SE_FILE_OBJECT,
        OWNER_SECURITY_INFORMATION | GROUP_SECURITY_INFORMATION | DACL_SECURITY_INFORMATION,
        &owner_sid,
        NULL,
        &dacl,
        NULL,
        &sd
    );
    if (sec_err != ERROR_SUCCESS || sd == NULL) {
        if (sd != NULL) LocalFree(sd);
        kodex_win_set_detail_err(detail_out, detail_cap, "GetSecurityInfo failed", sec_err);
        return KODEX_WIN_REJECT_OWNER_OR_ACL;
    }

    int allow_os_owner = (role == KODEX_WIN_ACL_ROOT_ANCESTOR ||
                          role == KODEX_WIN_ACL_EXISTING_ANCESTOR ||
                          role == KODEX_WIN_ACL_CREATABLE_PARENT);
    if (owner_sid == NULL || !IsValidSid(owner_sid)) {
        LocalFree(sd);
        kodex_win_set_detail(detail_out, detail_cap, "Object has missing or invalid owner SID.");
        return KODEX_WIN_REJECT_OWNER_OR_ACL;
    }
    if (allow_os_owner) {
        if (!kodex_win_sid_is_trusted(ctx, owner_sid, 1)) {
            LocalFree(sd);
            kodex_win_set_detail(detail_out, detail_cap, "Ancestor directory is owned by an untrusted account.");
            return KODEX_WIN_REJECT_OWNER_OR_ACL;
        }
    } else {
        if (!EqualSid(owner_sid, ctx->user_sid)) {
            LocalFree(sd);
            kodex_win_set_detail(detail_out, detail_cap, "Installation directory or file is not owned by the current user.");
            return KODEX_WIN_REJECT_OWNER_OR_ACL;
        }
    }

    /* A NULL or absent DACL grants Everyone Full Control on Windows -> always reject. */
    BOOL dacl_present = FALSE;
    BOOL dacl_defaulted = FALSE;
    PACL sd_dacl = NULL;
    if (!GetSecurityDescriptorDacl(sd, &dacl_present, &sd_dacl, &dacl_defaulted) ||
        !dacl_present || sd_dacl == NULL || dacl == NULL) {
        LocalFree(sd);
        kodex_win_set_detail(detail_out, detail_cap, "Object lacks an explicit DACL (NULL DACL grants universal access).");
        return KODEX_WIN_REJECT_OWNER_OR_ACL;
    }

    ACL_SIZE_INFORMATION acl_info;
    ZeroMemory(&acl_info, sizeof(acl_info));
    if (!GetAclInformation(dacl, &acl_info, sizeof(acl_info), AclSizeInformation)) {
        DWORD err = GetLastError();
        LocalFree(sd);
        kodex_win_set_detail_err(detail_out, detail_cap, "GetAclInformation failed", err);
        return KODEX_WIN_REJECT_OWNER_OR_ACL;
    }

    DWORD forbidden_mask;
    switch (role) {
        case KODEX_WIN_ACL_ROOT_ANCESTOR:
            forbidden_mask = KODEX_WIN_ROOT_ANCESTOR_FORBIDDEN_MASK;
            break;
        case KODEX_WIN_ACL_EXISTING_ANCESTOR:
        case KODEX_WIN_ACL_CREATABLE_PARENT:
        case KODEX_WIN_ACL_TARGET_INSTALL_DIR:
            forbidden_mask = KODEX_WIN_DIR_MUTATE_MASK;
            break;
        case KODEX_WIN_ACL_PRIVATE_FILE:
            forbidden_mask = KODEX_WIN_PRIVATE_FILE_FORBIDDEN_MASK;
            break;
        case KODEX_WIN_ACL_REGULAR_FILE:
        default:
            forbidden_mask = KODEX_WIN_FILE_MUTATE_MASK;
            break;
    }

    for (DWORD i = 0; i < acl_info.AceCount; i++) {
        LPVOID ace_ptr = NULL;
        if (!GetAce(dacl, i, &ace_ptr) || ace_ptr == NULL) {
            LocalFree(sd);
            kodex_win_set_detail(detail_out, detail_cap, "Failed to inspect DACL ACE.");
            return KODEX_WIN_REJECT_OWNER_OR_ACL;
        }
        ACE_HEADER *hdr = (ACE_HEADER *)ace_ptr;
        int is_inherit_only = (hdr->AceFlags & INHERIT_ONLY_ACE) != 0;

        /* Deny ACEs never grant untrusted permissions; effective user rights are verified via AccessCheck below. */
        if (hdr->AceType == ACCESS_DENIED_ACE_TYPE ||
            hdr->AceType == ACCESS_DENIED_OBJECT_ACE_TYPE ||
            hdr->AceType == ACCESS_DENIED_CALLBACK_ACE_TYPE ||
            hdr->AceType == ACCESS_DENIED_CALLBACK_OBJECT_ACE_TYPE) {
            continue;
        }

        PSID ace_sid = NULL;
        DWORD ace_mask = 0;
        if (hdr->AceType == ACCESS_ALLOWED_ACE_TYPE || hdr->AceType == ACCESS_ALLOWED_CALLBACK_ACE_TYPE) {
            if (hdr->AceSize < offsetof(ACCESS_ALLOWED_ACE, SidStart) + sizeof(DWORD)) {
                LocalFree(sd);
                kodex_win_set_detail(detail_out, detail_cap, "Malformed ACCESS_ALLOWED ACE in DACL.");
                return KODEX_WIN_REJECT_OWNER_OR_ACL;
            }
            ACCESS_ALLOWED_ACE *a = (ACCESS_ALLOWED_ACE *)hdr;
            ace_mask = a->Mask;
            ace_sid = (PSID)&a->SidStart;
        } else if (hdr->AceType == ACCESS_ALLOWED_OBJECT_ACE_TYPE ||
                   hdr->AceType == ACCESS_ALLOWED_CALLBACK_OBJECT_ACE_TYPE) {
            size_t off = sizeof(ACE_HEADER) + sizeof(ACCESS_MASK) + sizeof(DWORD);
            if (hdr->AceSize < off) {
                LocalFree(sd);
                kodex_win_set_detail(detail_out, detail_cap, "Malformed ACCESS_ALLOWED_OBJECT ACE in DACL.");
                return KODEX_WIN_REJECT_OWNER_OR_ACL;
            }
            ACCESS_ALLOWED_OBJECT_ACE *oa = (ACCESS_ALLOWED_OBJECT_ACE *)hdr;
            ace_mask = oa->Mask;
            if (oa->Flags & ACE_OBJECT_TYPE_PRESENT) off += sizeof(GUID);
            if (oa->Flags & ACE_INHERITED_OBJECT_TYPE_PRESENT) off += sizeof(GUID);
            if (hdr->AceSize <= off) {
                LocalFree(sd);
                kodex_win_set_detail(detail_out, detail_cap, "Truncated ACCESS_ALLOWED_OBJECT ACE SID in DACL.");
                return KODEX_WIN_REJECT_OWNER_OR_ACL;
            }
            ace_sid = (PSID)((uint8_t *)hdr + off);
        } else {
            LocalFree(sd);
            kodex_win_set_detail(detail_out, detail_cap, "Unsupported or unknown DACL ACE type.");
            return KODEX_WIN_REJECT_OWNER_OR_ACL;
        }

        if (!IsValidSid(ace_sid)) {
            LocalFree(sd);
            kodex_win_set_detail(detail_out, detail_cap, "Invalid SID in DACL ACE.");
            return KODEX_WIN_REJECT_OWNER_OR_ACL;
        }

        if (is_inherit_only) {
            /*
             * Inherit-only ACEs do not apply to the object itself. On the target installation
             * directory, reject untrusted inheritable write ACEs (except CREATOR OWNER) so future
             * children cannot inherit unsafe write permissions.
             */
            if (role == KODEX_WIN_ACL_TARGET_INSTALL_DIR &&
                !IsWellKnownSid(ace_sid, WinCreatorOwnerSid) &&
                !kodex_win_sid_is_trusted(ctx, ace_sid, 0) &&
                (ace_mask & forbidden_mask) != 0) {
                LocalFree(sd);
                kodex_win_set_detail(detail_out, detail_cap, "Installation directory has untrusted inheritable write ACE.");
                return KODEX_WIN_REJECT_OWNER_OR_ACL;
            }
            continue;
        }

        if (!kodex_win_sid_is_trusted(ctx, ace_sid, allow_os_owner)) {
            if ((ace_mask & forbidden_mask) != 0) {
                LocalFree(sd);
                kodex_win_set_detail(
                    detail_out,
                    detail_cap,
                    role == KODEX_WIN_ACL_PRIVATE_FILE
                        ? "Private installation file grants read or write access to an untrusted principal."
                        : "Directory or file grants modify/replace access to an untrusted principal."
                );
                return KODEX_WIN_REJECT_OWNER_OR_ACL;
            }
        }
    }

    if (executable_out != NULL) {
        *executable_out = kodex_win_access_check(sd, ctx->imp_token, FILE_READ_DATA | FILE_EXECUTE) ? 1 : 0;
    }

    if (required_user_access != 0) {
        if (!kodex_win_access_check(sd, ctx->imp_token, required_user_access)) {
            LocalFree(sd);
            kodex_win_set_detail(detail_out, detail_cap, "Current user lacks required local write/manage permissions.");
            return KODEX_WIN_REJECT_READ_ONLY_UNWRITABLE;
        }
    }

    LocalFree(sd);
    return 0;
}

typedef struct kodex_win_restricted_sa {
    SECURITY_DESCRIPTOR sd;
    SECURITY_ATTRIBUTES sa;
    PACL acl;
    BYTE system_sid[SECURITY_MAX_SID_SIZE];
    BYTE admin_sid[SECURITY_MAX_SID_SIZE];
} kodex_win_restricted_sa;

static inline void kodex_win_free_restricted_sa(kodex_win_restricted_sa *rsa) {
    if (rsa != NULL && rsa->acl != NULL) {
        LocalFree(rsa->acl);
        rsa->acl = NULL;
    }
}

/*
 * Builds a protected SECURITY_ATTRIBUTES (SE_DACL_PROTECTED) granting FILE_ALL_ACCESS strictly
 * to current user + SYSTEM (+ Administrators when include_admins != 0).
 */
static inline int kodex_win_build_restricted_sa(
    const kodex_win_user_context *ctx,
    int inheritable,
    int include_admins,
    kodex_win_restricted_sa *rsa,
    char *detail_out,
    int detail_cap
) {
    ZeroMemory(rsa, sizeof(*rsa));
    DWORD sys_len = sizeof(rsa->system_sid);
    if (!CreateWellKnownSid(WinLocalSystemSid, NULL, (PSID)rsa->system_sid, &sys_len)) {
        kodex_win_set_detail_err(detail_out, detail_cap, "CreateWellKnownSid(SYSTEM) failed", GetLastError());
        return 0;
    }

    EXPLICIT_ACCESSW ea[3];
    ZeroMemory(ea, sizeof(ea));
    DWORD inherit_flags = inheritable ? SUB_CONTAINERS_AND_OBJECTS_INHERIT : NO_INHERITANCE;

    ea[0].grfAccessPermissions = FILE_ALL_ACCESS;
    ea[0].grfAccessMode = SET_ACCESS;
    ea[0].grfInheritance = inherit_flags;
    ea[0].Trustee.TrusteeForm = TRUSTEE_IS_SID;
    ea[0].Trustee.TrusteeType = TRUSTEE_IS_USER;
    ea[0].Trustee.ptstrName = (LPWSTR)ctx->user_sid;

    ea[1].grfAccessPermissions = FILE_ALL_ACCESS;
    ea[1].grfAccessMode = SET_ACCESS;
    ea[1].grfInheritance = inherit_flags;
    ea[1].Trustee.TrusteeForm = TRUSTEE_IS_SID;
    ea[1].Trustee.TrusteeType = TRUSTEE_IS_WELL_KNOWN_GROUP;
    ea[1].Trustee.ptstrName = (LPWSTR)(PSID)rsa->system_sid;

    ULONG count = 2;
    if (include_admins) {
        DWORD adm_len = sizeof(rsa->admin_sid);
        if (!CreateWellKnownSid(WinBuiltinAdministratorsSid, NULL, (PSID)rsa->admin_sid, &adm_len)) {
            kodex_win_set_detail_err(detail_out, detail_cap, "CreateWellKnownSid(Administrators) failed", GetLastError());
            return 0;
        }
        ea[2].grfAccessPermissions = FILE_ALL_ACCESS;
        ea[2].grfAccessMode = SET_ACCESS;
        ea[2].grfInheritance = inherit_flags;
        ea[2].Trustee.TrusteeForm = TRUSTEE_IS_SID;
        ea[2].Trustee.TrusteeType = TRUSTEE_IS_WELL_KNOWN_GROUP;
        ea[2].Trustee.ptstrName = (LPWSTR)(PSID)rsa->admin_sid;
        count = 3;
    }

    DWORD acl_err = SetEntriesInAclW(count, ea, NULL, &rsa->acl);
    if (acl_err != ERROR_SUCCESS || rsa->acl == NULL) {
        kodex_win_set_detail_err(detail_out, detail_cap, "SetEntriesInAclW failed", acl_err);
        return 0;
    }
    if (!InitializeSecurityDescriptor(&rsa->sd, SECURITY_DESCRIPTOR_REVISION) ||
        !SetSecurityDescriptorDacl(&rsa->sd, TRUE, rsa->acl, FALSE) ||
        !SetSecurityDescriptorControl(&rsa->sd, SE_DACL_PROTECTED, SE_DACL_PROTECTED)) {
        DWORD err = GetLastError();
        kodex_win_free_restricted_sa(rsa);
        kodex_win_set_detail_err(detail_out, detail_cap, "InitializeSecurityDescriptor failed", err);
        return 0;
    }
    rsa->sa.nLength = sizeof(SECURITY_ATTRIBUTES);
    rsa->sa.lpSecurityDescriptor = &rsa->sd;
    rsa->sa.bInheritHandle = FALSE;
    return 1;
}

/* ---- File/Directory identity & volume capability helpers ---- */

static inline int kodex_win_format_file_id_info(
    HANDLE h,
    char *volume_id_out, int volume_id_cap,
    char *file_id_out, int file_id_cap,
    ULONGLONG *raw_volume_serial_out
) {
    FILE_ID_INFO id_info;
    ZeroMemory(&id_info, sizeof(id_info));
    if (!GetFileInformationByHandleEx(h, FileIdInfo, &id_info, sizeof(id_info))) {
        return 0;
    }
    if (raw_volume_serial_out != NULL) {
        *raw_volume_serial_out = id_info.VolumeSerialNumber;
    }
    if (volume_id_out != NULL && volume_id_cap > 0) {
        int n = snprintf(
            volume_id_out,
            (size_t)volume_id_cap,
            "ntfs:%016llx",
            (unsigned long long)id_info.VolumeSerialNumber
        );
        if (n <= 0 || n >= volume_id_cap) return 0;
    }
    if (file_id_out != NULL && file_id_cap > 0) {
        if (file_id_cap < 33) return 0;
        static const char hex[] = "0123456789abcdef";
        for (int i = 0; i < 16; i++) {
            uint8_t b = id_info.FileId.Identifier[i];
            file_id_out[i * 2] = hex[(b >> 4) & 0x0F];
            file_id_out[i * 2 + 1] = hex[b & 0x0F];
        }
        file_id_out[32] = '\0';
    }
    return 1;
}

static inline int kodex_win_is_remote_handle(HANDLE h) {
    FILE_REMOTE_PROTOCOL_INFO rpi;
    ZeroMemory(&rpi, sizeof(rpi));
    rpi.StructureSize = sizeof(rpi);
    if (GetFileInformationByHandleEx(h, FileRemoteProtocolInfo, &rpi, sizeof(rpi))) {
        if (rpi.Protocol != 0) return 1;
    }
    return 0;
}

static inline int kodex_win_check_drive_local_fixed(WCHAR drive_letter, int *reject_reason_out, char *detail_out, int detail_cap) {
    WCHAR dos_dev[3] = { drive_letter, L':', L'\0' };
    WCHAR target[512];
    ZeroMemory(target, sizeof(target));
    DWORD qlen = QueryDosDeviceW(dos_dev, target, (DWORD)(sizeof(target) / sizeof(target[0])));
    if (qlen == 0) {
        if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
        kodex_win_set_detail_err(detail_out, detail_cap, "QueryDosDeviceW failed", GetLastError());
        return 0;
    }
    if (_wcsnicmp(target, L"\\??\\", 4) == 0) {
        if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_SYMLINK_OR_REPARSE;
        kodex_win_set_detail(detail_out, detail_cap, "Substituted virtual drive letters are not supported.");
        return 0;
    }
    if (_wcsnicmp(target, L"\\Device\\LanmanRedirector\\", 25) == 0 ||
        _wcsnicmp(target, L"\\Device\\Mup\\", 12) == 0 ||
        _wcsnicmp(target, L"\\Device\\WebDavRedirector\\", 25) == 0) {
        if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
        kodex_win_set_detail(detail_out, detail_cap, "Network-mapped drives are not supported.");
        return 0;
    }
    WCHAR root[4] = { drive_letter, L':', L'\\', L'\0' };
    UINT drive_type = GetDriveTypeW(root);
    if (drive_type != DRIVE_FIXED) {
        if (reject_reason_out) *reject_reason_out = KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
        snprintf(
            detail_out,
            detail_cap > 0 ? (size_t)detail_cap : 0U,
            "Installation requires a local fixed NTFS drive (GetDriveTypeW=%u).",
            drive_type
        );
        return 0;
    }
    return 1;
}

static inline int kodex_win_verify_ntfs_1809_volume(HANDLE h, char *detail_out, int detail_cap) {
    if (kodex_win_is_remote_handle(h)) {
        kodex_win_set_detail(detail_out, detail_cap, "Handle resides on a remote filesystem protocol.");
        return KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
    }
    DWORD fs_flags = 0;
    WCHAR fs_name[64];
    ZeroMemory(fs_name, sizeof(fs_name));
    if (!GetVolumeInformationByHandleW(h, NULL, 0, NULL, NULL, &fs_flags, fs_name, 64)) {
        kodex_win_set_detail_err(detail_out, detail_cap, "GetVolumeInformationByHandleW failed", GetLastError());
        return KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
    }
    if (_wcsicmp(fs_name, L"NTFS") != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Installation requires a local NTFS volume.");
        return KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
    }
    if ((fs_flags & FILE_READ_ONLY_VOLUME) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Target NTFS volume is read-only.");
        return KODEX_WIN_REJECT_READ_ONLY_UNWRITABLE;
    }
    if ((fs_flags & FILE_SUPPORTS_HARD_LINKS) == 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Target NTFS volume does not report hardlink support.");
        return KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
    }
    if ((fs_flags & KODEX_WIN_FILE_SUPPORTS_POSIX_UNLINK_RENAME) == 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Target NTFS volume does not report Windows 10 1809+ POSIX rename support.");
        return KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
    }
    return 0;
}

/* ---- Temporary & shared location exclusions ---- */

static inline int kodex_win_matches_path_or_canonical(const WCHAR *candidate, const WCHAR *raw_forbidden) {
    if (raw_forbidden == NULL || raw_forbidden[0] == L'\0') return 0;
    DWORD needed = GetFullPathNameW(raw_forbidden, 0, NULL, NULL);
    if (needed == 0 || needed > KODEX_WIN_MAX_PATH_CHARS) return 0;
    WCHAR *full = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, ((size_t)needed + 4U) * sizeof(WCHAR));
    if (full == NULL) return 0;
    DWORD written = GetFullPathNameW(raw_forbidden, needed + 2U, full, NULL);
    int matched = 0;
    if (written > 0 && written < needed + 2U) {
        while (written > 3 && full[written - 1] == L'\\') full[--written] = L'\0';
        if (kodex_win_path_is_same_or_under(candidate, full)) {
            matched = 1;
        } else {
            /* Also check resolved canonical path in case env var contains 8.3 short names (e.g. RUNNER~1). */
            WCHAR *api = kodex_win_to_api_path(full);
            if (api != NULL) {
                HANDLE h = CreateFileW(
                    api,
                    FILE_READ_ATTRIBUTES,
                    FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                    NULL,
                    OPEN_EXISTING,
                    FILE_FLAG_BACKUP_SEMANTICS,
                    NULL
                );
                HeapFree(GetProcessHeap(), 0, api);
                if (h != INVALID_HANDLE_VALUE) {
                    WCHAR *final_path = kodex_win_get_final_dos_path(h, NULL);
                    CloseHandle(h);
                    if (final_path != NULL) {
                        if (kodex_win_path_is_same_or_under(candidate, final_path)) matched = 1;
                        HeapFree(GetProcessHeap(), 0, final_path);
                    }
                }
            }
        }
    }
    HeapFree(GetProcessHeap(), 0, full);
    return matched;
}

static inline int kodex_win_matches_env_dir(const WCHAR *candidate, const WCHAR *env_name, const WCHAR *optional_suffix) {
    DWORD needed = GetEnvironmentVariableW(env_name, NULL, 0);
    if (needed == 0 || needed > KODEX_WIN_MAX_PATH_CHARS) return 0;
    size_t suffix_len = optional_suffix != NULL ? wcslen(optional_suffix) : 0U;
    WCHAR *val = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, ((size_t)needed + suffix_len + 4U) * sizeof(WCHAR));
    if (val == NULL) return 0;
    DWORD got = GetEnvironmentVariableW(env_name, val, needed);
    int matched = 0;
    if (got > 0 && got < needed) {
        if (optional_suffix != NULL && suffix_len > 0) {
            while (got > 3 && (val[got - 1] == L'\\' || val[got - 1] == L'/')) val[--got] = L'\0';
            if (val[got - 1] != L'\\') val[got++] = L'\\';
            memcpy(val + got, optional_suffix, (suffix_len + 1U) * sizeof(WCHAR));
        }
        matched = kodex_win_matches_path_or_canonical(candidate, val);
    }
    HeapFree(GetProcessHeap(), 0, val);
    return matched;
}

static inline int kodex_win_is_temp_or_shared(const WCHAR *canonical_path, char *detail_out, int detail_cap) {
    if (kodex_win_is_drive_root_path(canonical_path)) {
        kodex_win_set_detail(detail_out, detail_cap, "Drive root cannot be used directly as an installation directory.");
        return 1;
    }
    WCHAR temp_buf[MAX_PATH + 32];
    DWORD tlen = GetTempPathW((DWORD)(sizeof(temp_buf) / sizeof(temp_buf[0])), temp_buf);
    if (tlen > 0 && tlen < (DWORD)(sizeof(temp_buf) / sizeof(temp_buf[0])) &&
        kodex_win_matches_path_or_canonical(canonical_path, temp_buf)) {
        kodex_win_set_detail(detail_out, detail_cap, "Installation directory resides inside Windows temporary storage.");
        return 1;
    }
    static const WCHAR *const forbidden_envs[] = {
        L"TEMP",
        L"TMP",
        L"PUBLIC",
        L"ALLUSERSPROFILE",
        L"ProgramData",
        L"SystemRoot",
        L"WINDIR",
        L"ProgramFiles",
        L"ProgramFiles(x86)",
        L"ProgramW6432"
    };
    for (size_t i = 0; i < sizeof(forbidden_envs) / sizeof(forbidden_envs[0]); i++) {
        if (kodex_win_matches_env_dir(canonical_path, forbidden_envs[i], NULL)) {
            kodex_win_set_detail(detail_out, detail_cap, "Installation directory resides in a temporary, shared, or system location.");
            return 1;
        }
    }
    if (kodex_win_matches_env_dir(canonical_path, L"LOCALAPPDATA", L"Temp") ||
        kodex_win_matches_env_dir(canonical_path, L"SystemDrive", L"Users\\Public") ||
        kodex_win_matches_env_dir(canonical_path, L"SystemDrive", L"Users\\Default") ||
        kodex_win_matches_env_dir(canonical_path, L"SystemDrive", L"Users\\Default User")) {
        kodex_win_set_detail(detail_out, detail_cap, "Installation directory resides in a temporary or shared user profile directory.");
        return 1;
    }
    return 0;
}

/* ---- PE32+ explicit embedded unique release ID parser (never PE TimeDateStamp) ---- */

static inline uint32_t kodex_win_read_u32_le(const uint8_t *p) {
    return ((uint32_t)p[0]) |
           ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) |
           ((uint32_t)p[3] << 24);
}

static inline int kodex_win_is_valid_release_id_char(uint8_t c) {
    return (c >= '0' && c <= '9') ||
           (c >= 'A' && c <= 'Z') ||
           (c >= 'a' && c <= 'z') ||
           c == '.' || c == '_' || c == '-' || c == ':';
}

static inline int kodex_win_validate_release_id_buffer(
    const uint8_t *buf,
    size_t buf_len,
    char *release_id_out,
    int release_id_cap
) {
    if (buf == NULL || buf_len < sizeof(kodex_win_release_id_record) || buf_len > KODEX_WIN_RELEASE_MAX_SECTION) {
        return 0;
    }
    if (memcmp(buf, "KDXRELID", KODEX_WIN_RELEASE_MAGIC_LEN) != 0) return 0;
    uint32_t version = kodex_win_read_u32_le(buf + 8);
    if (version != KODEX_WIN_RELEASE_FORMAT_V1) return 0;
    uint32_t id_len = kodex_win_read_u32_le(buf + 12);
    if (id_len < KODEX_WIN_RELEASE_ID_MIN_LEN || id_len > KODEX_WIN_RELEASE_ID_MAX_LEN) return 0;
    for (uint32_t i = 0; i < id_len; i++) {
        if (!kodex_win_is_valid_release_id_char(buf[16U + i])) return 0;
    }
    /* Every byte after the release ID inside the section must be zero (rejects merged duplicates/garbage). */
    for (size_t i = 16U + (size_t)id_len; i < buf_len; i++) {
        if (buf[i] != 0) return 0;
    }
    if (release_id_out != NULL && release_id_cap > 0) {
        if ((int)(id_len + 1U) > release_id_cap) return 0;
        memcpy(release_id_out, buf + 16U, id_len);
        release_id_out[id_len] = '\0';
    }
    return 1;
}

static inline int kodex_win_read_exact_at(HANDLE h, uint64_t offset, void *dst, DWORD len) {
    LARGE_INTEGER pos;
    pos.QuadPart = (LONGLONG)offset;
    if (!SetFilePointerEx(h, pos, NULL, FILE_BEGIN)) return 0;
    uint8_t *out = (uint8_t *)dst;
    DWORD done = 0;
    while (done < len) {
        DWORD chunk = 0;
        if (!ReadFile(h, out + done, len - done, &chunk, NULL) || chunk == 0) return 0;
        done += chunk;
    }
    return 1;
}

/*
 * Reads the explicit unique release ID from the already-loaded in-memory PE32+ image of this
 * process (GetModuleHandleW(NULL)). Never opens disk paths and never reads PE TimeDateStamp.
 */
static inline int kodex_win_read_running_release_id_impl(
    char *release_id_out, int release_id_cap,
    char *detail_out, int detail_cap
) {
    /* Keep a live relocation to .kdxrel so LLD --gc-sections cannot discard the section. */
    const volatile uint8_t *anchor = (const volatile uint8_t *)&kodex_win_embedded_release_record;
    (void)anchor[0];
    HMODULE module = GetModuleHandleW(NULL);
    if (module == NULL) {
        kodex_win_set_detail_err(detail_out, detail_cap, "GetModuleHandleW(NULL) failed", GetLastError());
        return 0;
    }
    const uint8_t *base = (const uint8_t *)(const void *)module;
    const IMAGE_DOS_HEADER *dos = (const IMAGE_DOS_HEADER *)(const void *)base;
    if (dos->e_magic != IMAGE_DOS_SIGNATURE || dos->e_lfanew < (LONG)sizeof(IMAGE_DOS_HEADER) || dos->e_lfanew > 0x100000L) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image does not have a valid DOS header.");
        return 0;
    }
    uint32_t pe_off = (uint32_t)dos->e_lfanew;
    const IMAGE_NT_HEADERS64 *nt = (const IMAGE_NT_HEADERS64 *)(const void *)(base + pe_off);
    if (nt->Signature != IMAGE_NT_SIGNATURE ||
        nt->FileHeader.Machine != IMAGE_FILE_MACHINE_AMD64 ||
        nt->OptionalHeader.Magic != IMAGE_NT_OPTIONAL_HDR64_MAGIC ||
        (nt->FileHeader.Characteristics & IMAGE_FILE_EXECUTABLE_IMAGE) == 0 ||
        (nt->FileHeader.Characteristics & IMAGE_FILE_DLL) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image is not a PE32+ AMD64 executable.");
        return 0;
    }
    uint32_t size_of_image = nt->OptionalHeader.SizeOfImage;
    uint32_t size_of_headers = nt->OptionalHeader.SizeOfHeaders;
    uint16_t num_sections = nt->FileHeader.NumberOfSections;
    uint16_t opt_size = nt->FileHeader.SizeOfOptionalHeader;
    if (num_sections == 0 || num_sections > 256 || size_of_headers > size_of_image) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image PE header bounds are invalid.");
        return 0;
    }
    uint64_t sections_off = (uint64_t)pe_off + 4ULL + (uint64_t)sizeof(IMAGE_FILE_HEADER) + (uint64_t)opt_size;
    uint64_t sections_end = sections_off + (uint64_t)num_sections * (uint64_t)sizeof(IMAGE_SECTION_HEADER);
    if (sections_end > (uint64_t)size_of_headers) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image section table exceeds SizeOfHeaders.");
        return 0;
    }

    const IMAGE_SECTION_HEADER *sections = (const IMAGE_SECTION_HEADER *)(const void *)(base + sections_off);
    const IMAGE_SECTION_HEADER *found = NULL;
    for (uint16_t i = 0; i < num_sections; i++) {
        if (memcmp(sections[i].Name, KODEX_WIN_RELEASE_SECTION_NAME, 8) == 0) {
            if (found != NULL) {
                kodex_win_set_detail(detail_out, detail_cap, "Running image contains duplicate .kdxrel sections.");
                return 0;
            }
            found = &sections[i];
        }
    }
    if (found == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image lacks embedded .kdxrel unique release identity.");
        return 0;
    }
    if ((found->Characteristics & IMAGE_SCN_MEM_READ) == 0 || (found->Characteristics & IMAGE_SCN_MEM_WRITE) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image .kdxrel section is not read-only.");
        return 0;
    }
    uint32_t vsize = found->Misc.VirtualSize;
    uint64_t rva = (uint64_t)found->VirtualAddress;
    if (vsize < sizeof(kodex_win_release_id_record) || vsize > KODEX_WIN_RELEASE_MAX_SECTION ||
        rva == 0 || rva + (uint64_t)vsize > (uint64_t)size_of_image) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image .kdxrel section bounds are invalid.");
        return 0;
    }
    {
        uintptr_t anchor_addr = (uintptr_t)(const void *)&kodex_win_embedded_release_record;
        uintptr_t sec_start = (uintptr_t)(const void *)(base + rva);
        uintptr_t sec_end = sec_start + (uintptr_t)vsize;
        if (anchor_addr < sec_start || anchor_addr + sizeof(kodex_win_release_id_record) > sec_end) {
            kodex_win_set_detail(detail_out, detail_cap, "Running image .kdxrel section does not match loaded executable anchor.");
            return 0;
        }
    }
    if (!kodex_win_validate_release_id_buffer(base + rva, (size_t)vsize, release_id_out, release_id_cap)) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image .kdxrel release identity record is invalid.");
        return 0;
    }
    return 1;
}

/*
 * Reads the explicit unique release ID from an already-open on-disk file handle and rewinds
 * the file pointer back to 0. Returns 1 if a valid .kdxrel record was extracted, else 0.
 */
static inline int kodex_win_read_pe_release_id_from_handle(
    HANDLE h,
    uint64_t file_size,
    char *release_id_out,
    int release_id_cap,
    int *rewind_ok_out
) {
    int ok = 0;
    if (rewind_ok_out) *rewind_ok_out = 1;
    if (file_size < sizeof(IMAGE_DOS_HEADER) + sizeof(IMAGE_NT_HEADERS64)) {
        goto rewind;
    }
    IMAGE_DOS_HEADER dos;
    if (!kodex_win_read_exact_at(h, 0, &dos, (DWORD)sizeof(dos))) goto rewind;
    if (dos.e_magic != IMAGE_DOS_SIGNATURE || dos.e_lfanew < (LONG)sizeof(IMAGE_DOS_HEADER) ||
        dos.e_lfanew > 0x100000L) {
        goto rewind;
    }
    uint64_t pe_off = (uint64_t)(uint32_t)dos.e_lfanew;
    if (pe_off + 4ULL + (uint64_t)sizeof(IMAGE_FILE_HEADER) + 2ULL > file_size) goto rewind;

    DWORD signature = 0;
    IMAGE_FILE_HEADER file_hdr;
    WORD opt_magic = 0;
    if (!kodex_win_read_exact_at(h, pe_off, &signature, sizeof(signature))) goto rewind;
    if (signature != IMAGE_NT_SIGNATURE) goto rewind;
    if (!kodex_win_read_exact_at(h, pe_off + 4ULL, &file_hdr, (DWORD)sizeof(file_hdr))) goto rewind;
    if (file_hdr.Machine != IMAGE_FILE_MACHINE_AMD64 ||
        (file_hdr.Characteristics & IMAGE_FILE_EXECUTABLE_IMAGE) == 0 ||
        (file_hdr.Characteristics & IMAGE_FILE_DLL) != 0) {
        goto rewind;
    }
    if (file_hdr.SizeOfOptionalHeader < 112 || file_hdr.NumberOfSections == 0 || file_hdr.NumberOfSections > 256) {
        goto rewind;
    }
    if (!kodex_win_read_exact_at(h, pe_off + 4ULL + (uint64_t)sizeof(file_hdr), &opt_magic, sizeof(opt_magic))) {
        goto rewind;
    }
    if (opt_magic != IMAGE_NT_OPTIONAL_HDR64_MAGIC) goto rewind;

    uint64_t sections_off = pe_off + 4ULL + (uint64_t)sizeof(file_hdr) + (uint64_t)file_hdr.SizeOfOptionalHeader;
    uint64_t sections_bytes = (uint64_t)file_hdr.NumberOfSections * (uint64_t)sizeof(IMAGE_SECTION_HEADER);
    if (sections_off + sections_bytes > file_size) goto rewind;

    IMAGE_SECTION_HEADER *sections = (IMAGE_SECTION_HEADER *)HeapAlloc(GetProcessHeap(), 0, (size_t)sections_bytes);
    if (sections == NULL) goto rewind;
    if (kodex_win_read_exact_at(h, sections_off, sections, (DWORD)sections_bytes)) {
        const IMAGE_SECTION_HEADER *found = NULL;
        int duplicate = 0;
        for (uint16_t i = 0; i < file_hdr.NumberOfSections; i++) {
            if (memcmp(sections[i].Name, KODEX_WIN_RELEASE_SECTION_NAME, 8) == 0) {
                if (found != NULL) {
                    duplicate = 1;
                    break;
                }
                found = &sections[i];
            }
        }
        if (!duplicate && found != NULL &&
            (found->Characteristics & IMAGE_SCN_MEM_READ) != 0 &&
            (found->Characteristics & IMAGE_SCN_MEM_WRITE) == 0) {
            uint32_t vsize = found->Misc.VirtualSize;
            uint32_t rsize = found->SizeOfRawData;
            uint64_t roff = (uint64_t)found->PointerToRawData;
            uint32_t check_len = vsize < rsize ? vsize : rsize;
            if (roff != 0 &&
                vsize >= sizeof(kodex_win_release_id_record) &&
                vsize <= KODEX_WIN_RELEASE_MAX_SECTION &&
                check_len >= sizeof(kodex_win_release_id_record) &&
                roff + (uint64_t)rsize <= file_size) {
                uint8_t sec_buf[KODEX_WIN_RELEASE_MAX_SECTION];
                if (kodex_win_read_exact_at(h, roff, sec_buf, (DWORD)check_len)) {
                    ok = kodex_win_validate_release_id_buffer(sec_buf, (size_t)check_len, release_id_out, release_id_cap);
                }
            }
        }
    }
    HeapFree(GetProcessHeap(), 0, sections);

rewind:
    {
        LARGE_INTEGER zero;
        zero.QuadPart = 0;
        if (!SetFilePointerEx(h, zero, NULL, FILE_BEGIN) && rewind_ok_out) {
            *rewind_ok_out = 0;
        }
    }
    return ok;
}

/* ---- Core installation directory inspection & creation ---- */

/*
 * Resolves the deepest existing prefix of a normalized local path via GetFinalPathNameByHandleW
 * and reattaches any missing tail segments, handling 8.3 short names (e.g. RUNNER~1) even before
 * the target leaf directory has been created.
 */
static inline WCHAR *kodex_win_resolve_canonical_with_missing_tail(const WCHAR *norm) {
    if (norm == NULL) return NULL;
    size_t len = wcslen(norm);
    size_t cut = len;
    while (cut >= 3) {
        WCHAR *prefix = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, (cut + 1U) * sizeof(WCHAR));
        if (prefix == NULL) return NULL;
        memcpy(prefix, norm, cut * sizeof(WCHAR));
        prefix[cut] = L'\0';
        WCHAR *api = kodex_win_to_api_path(prefix);
        HeapFree(GetProcessHeap(), 0, prefix);
        if (api == NULL) return NULL;
        HANDLE h = CreateFileW(
            api,
            FILE_READ_ATTRIBUTES,
            FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
            NULL,
            OPEN_EXISTING,
            FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
            NULL
        );
        HeapFree(GetProcessHeap(), 0, api);
        if (h != INVALID_HANDLE_VALUE) {
            BY_HANDLE_FILE_INFORMATION bhfi;
            WCHAR *resolved = NULL;
            if (GetFileType(h) == FILE_TYPE_DISK &&
                GetFileInformationByHandle(h, &bhfi) &&
                (bhfi.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0 &&
                (bhfi.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) == 0) {
                WCHAR *base_final = kodex_win_get_final_dos_path(h, NULL);
                if (base_final != NULL) {
                    if (cut == len) {
                        resolved = base_final;
                    } else {
                        const WCHAR *tail = norm + cut;
                        while (*tail == L'\\') tail++;
                        size_t blen = wcslen(base_final);
                        size_t tlen = wcslen(tail);
                        int need_sep = (blen > 0 && base_final[blen - 1] != L'\\');
                        resolved = (WCHAR *)HeapAlloc(
                            GetProcessHeap(),
                            0,
                            (blen + (need_sep ? 1U : 0U) + tlen + 1U) * sizeof(WCHAR)
                        );
                        if (resolved != NULL) {
                            memcpy(resolved, base_final, blen * sizeof(WCHAR));
                            size_t pos = blen;
                            if (need_sep) resolved[pos++] = L'\\';
                            memcpy(resolved + pos, tail, (tlen + 1U) * sizeof(WCHAR));
                        }
                        HeapFree(GetProcessHeap(), 0, base_final);
                    }
                }
            }
            CloseHandle(h);
            return resolved;
        }
        if (cut == 3) break;
        size_t next = cut;
        while (next > 3 && norm[next - 1] != L'\\') next--;
        cut = (next <= 3) ? 3U : (next - 1U);
    }
    return NULL;
}

static inline int kodex_win_check_is_official_dir(
    const WCHAR *canonical_dir,
    int target_exists,
    ULONGLONG target_vol_serial,
    const char *target_dir_id,
    const char *official_dir_utf8
) {
    if (official_dir_utf8 == NULL || official_dir_utf8[0] == '\0') return 0;
    WCHAR *off_norm = kodex_win_normalize_local_path(official_dir_utf8, NULL, NULL, 0);
    if (off_norm == NULL) return 0;

    int is_official = (_wcsicmp(canonical_dir, off_norm) == 0);
    if (!is_official) {
        WCHAR *off_canonical = kodex_win_resolve_canonical_with_missing_tail(off_norm);
        if (off_canonical != NULL) {
            if (_wcsicmp(canonical_dir, off_canonical) == 0) is_official = 1;
            HeapFree(GetProcessHeap(), 0, off_canonical);
        }
    }
    if (!is_official && target_exists && target_dir_id != NULL && target_dir_id[0] != '\0') {
        WCHAR *api = kodex_win_to_api_path(off_norm);
        if (api != NULL) {
            HANDLE h = CreateFileW(
                api,
                FILE_READ_ATTRIBUTES,
                FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                NULL,
                OPEN_EXISTING,
                FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
                NULL
            );
            HeapFree(GetProcessHeap(), 0, api);
            if (h != INVALID_HANDLE_VALUE) {
                BY_HANDLE_FILE_INFORMATION bhfi;
                if (GetFileType(h) == FILE_TYPE_DISK &&
                    GetFileInformationByHandle(h, &bhfi) &&
                    (bhfi.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0 &&
                    (bhfi.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) == 0) {
                    ULONGLONG off_vol = 0;
                    char off_id[40];
                    if (kodex_win_format_file_id_info(h, NULL, 0, off_id, sizeof(off_id), &off_vol) &&
                        off_vol == target_vol_serial && strcmp(off_id, target_dir_id) == 0) {
                        is_official = 1;
                    }
                }
                CloseHandle(h);
            }
        }
    }
    HeapFree(GetProcessHeap(), 0, off_norm);
    return is_official;
}

static inline int kodex_win_inspect_installation_impl(
    const char *install_dir_utf8,
    const char *official_dir_utf8,
    char *canonical_dir_out, int canonical_dir_cap,
    char *volume_id_out, int volume_id_cap,
    char *dir_id_out, int dir_id_cap,
    int *is_official_out,
    char *detail_out, int detail_cap
) {
    if (canonical_dir_out && canonical_dir_cap > 0) canonical_dir_out[0] = '\0';
    if (volume_id_out && volume_id_cap > 0) volume_id_out[0] = '\0';
    if (dir_id_out && dir_id_cap > 0) dir_id_out[0] = '\0';
    if (is_official_out) *is_official_out = 0;
    kodex_win_set_detail(detail_out, detail_cap, "");

    if (!kodex_win_check_os_1809_plus(detail_out, detail_cap)) {
        return KODEX_WIN_REJECT_UNSUPPORTED_PLATFORM;
    }

    kodex_win_user_context ctx;
    if (!kodex_win_init_user_context(&ctx, detail_out, detail_cap)) {
        return KODEX_WIN_REJECT_OWNER_OR_ACL;
    }
    if (!kodex_win_check_not_elevated(&ctx, detail_out, detail_cap)) {
        kodex_win_free_user_context(&ctx);
        return KODEX_WIN_REJECT_ELEVATED_PROCESS;
    }

    int norm_reject = KODEX_WIN_REJECT_PATH_RESOLUTION;
    WCHAR *normalized = kodex_win_normalize_local_path(install_dir_utf8, &norm_reject, detail_out, detail_cap);
    if (normalized == NULL) {
        kodex_win_free_user_context(&ctx);
        return norm_reject;
    }

    int drive_reject = KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
    if (!kodex_win_check_drive_local_fixed(normalized[0], &drive_reject, detail_out, detail_cap)) {
        HeapFree(GetProcessHeap(), 0, normalized);
        kodex_win_free_user_context(&ctx);
        return drive_reject;
    }

    if (kodex_win_is_temp_or_shared(normalized, detail_out, detail_cap)) {
        HeapFree(GetProcessHeap(), 0, normalized);
        kodex_win_free_user_context(&ctx);
        return KODEX_WIN_REJECT_TEMP_OR_SHARED;
    }

    /* Split normalized path X:\seg1\seg2... into prefix offsets. */
    size_t norm_len = wcslen(normalized);
    int max_segs = kodex_win_count_path_segments(normalized);
    if (max_segs <= 1) {
        HeapFree(GetProcessHeap(), 0, normalized);
        kodex_win_free_user_context(&ctx);
        kodex_win_set_detail(detail_out, detail_cap, "Drive root cannot be used directly as an installation directory.");
        return KODEX_WIN_REJECT_TEMP_OR_SHARED;
    }
    size_t *prefix_ends = (size_t *)HeapAlloc(GetProcessHeap(), 0, (size_t)max_segs * sizeof(size_t));
    if (prefix_ends == NULL) {
        HeapFree(GetProcessHeap(), 0, normalized);
        kodex_win_free_user_context(&ctx);
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory parsing path segments.");
        return KODEX_WIN_REJECT_PATH_RESOLUTION;
    }
    int seg_count = 0;
    prefix_ends[seg_count++] = 3; /* X:\ */
    size_t cursor = 3;
    while (cursor < norm_len && seg_count < max_segs) {
        size_t start = cursor;
        while (cursor < norm_len && normalized[cursor] != L'\\') cursor++;
        if (kodex_win_is_reserved_component(normalized + start, cursor - start)) {
            HeapFree(GetProcessHeap(), 0, prefix_ends);
            HeapFree(GetProcessHeap(), 0, normalized);
            kodex_win_free_user_context(&ctx);
            kodex_win_set_detail(detail_out, detail_cap, "Path contains reserved or invalid Windows path segment.");
            return KODEX_WIN_REJECT_PATH_RESOLUTION;
        }
        prefix_ends[seg_count++] = cursor;
        if (cursor < norm_len && normalized[cursor] == L'\\') cursor++;
    }

    /* First pass: determine existing prefix depth without creating anything. */
    HANDLE *handles = (HANDLE *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, (size_t)seg_count * sizeof(HANDLE));
    if (handles == NULL) {
        HeapFree(GetProcessHeap(), 0, prefix_ends);
        HeapFree(GetProcessHeap(), 0, normalized);
        kodex_win_free_user_context(&ctx);
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory allocating parent chain handles.");
        return KODEX_WIN_REJECT_PATH_RESOLUTION;
    }
    for (int i = 0; i < seg_count; i++) handles[i] = INVALID_HANDLE_VALUE;

    int existing_count = 0;
    int result_code = KODEX_WIN_ELIG_READY;
    ULONGLONG root_vol_serial = 0;
    int has_root_vol = 0;
    WCHAR *deepest_final = NULL;
    WCHAR *canonical_full = NULL;

    for (int i = 0; i < seg_count; i++) {
        size_t plen = prefix_ends[i];
        WCHAR *prefix = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, (plen + 1U) * sizeof(WCHAR));
        if (prefix == NULL) {
            result_code = KODEX_WIN_REJECT_PATH_RESOLUTION;
            kodex_win_set_detail(detail_out, detail_cap, "Out of memory building ancestor prefix.");
            goto cleanup;
        }
        memcpy(prefix, normalized, plen * sizeof(WCHAR));
        prefix[plen] = L'\0';
        WCHAR *api = kodex_win_to_api_path(prefix);
        HeapFree(GetProcessHeap(), 0, prefix);
        if (api == NULL) {
            result_code = KODEX_WIN_REJECT_PATH_RESOLUTION;
            kodex_win_set_detail(detail_out, detail_cap, "Out of memory building extended prefix path.");
            goto cleanup;
        }
        HANDLE h = CreateFileW(
            api,
            FILE_READ_ATTRIBUTES | READ_CONTROL,
            FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
            NULL,
            OPEN_EXISTING,
            FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
            NULL
        );
        DWORD open_err = GetLastError();
        HeapFree(GetProcessHeap(), 0, api);
        if (h == INVALID_HANDLE_VALUE) {
            if (open_err == ERROR_FILE_NOT_FOUND || open_err == ERROR_PATH_NOT_FOUND) {
                if (i == 0) {
                    result_code = KODEX_WIN_REJECT_PATH_RESOLUTION;
                    kodex_win_set_detail_err(detail_out, detail_cap, "Drive root does not exist", open_err);
                    goto cleanup;
                }
                break;
            }
            if (open_err == ERROR_ACCESS_DENIED) {
                result_code = KODEX_WIN_REJECT_OWNER_OR_ACL;
                kodex_win_set_detail_err(detail_out, detail_cap, "Access denied inspecting installation path ancestor", open_err);
            } else {
                result_code = KODEX_WIN_REJECT_PATH_RESOLUTION;
                kodex_win_set_detail_err(detail_out, detail_cap, "Failed opening installation path component", open_err);
            }
            goto cleanup;
        }
        handles[i] = h;
        existing_count = i + 1;
    }

    /* Validate every opened component along the chain (type, reparse point, remote, volume, final path, ACL). */
    for (int i = 0; i < existing_count; i++) {
        HANDLE h = handles[i];
        if (GetFileType(h) != FILE_TYPE_DISK) {
            result_code = KODEX_WIN_REJECT_NON_REGULAR;
            kodex_win_set_detail(detail_out, detail_cap, "Path component is not a disk directory.");
            goto cleanup;
        }
        BY_HANDLE_FILE_INFORMATION bhfi;
        if (!GetFileInformationByHandle(h, &bhfi)) {
            result_code = KODEX_WIN_REJECT_PATH_RESOLUTION;
            kodex_win_set_detail_err(detail_out, detail_cap, "GetFileInformationByHandle failed on directory component", GetLastError());
            goto cleanup;
        }
        if ((bhfi.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
            result_code = KODEX_WIN_REJECT_SYMLINK_OR_REPARSE;
            kodex_win_set_detail(detail_out, detail_cap, "Installation path or ancestor contains a symlink, junction, or reparse point.");
            goto cleanup;
        }
        FILE_ATTRIBUTE_TAG_INFO tag_info;
        ZeroMemory(&tag_info, sizeof(tag_info));
        if (GetFileInformationByHandleEx(h, FileAttributeTagInfo, &tag_info, sizeof(tag_info))) {
            if ((tag_info.FileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0 || tag_info.ReparseTag != 0) {
                result_code = KODEX_WIN_REJECT_SYMLINK_OR_REPARSE;
                kodex_win_set_detail(detail_out, detail_cap, "Installation path or ancestor carries a reparse tag.");
                goto cleanup;
            }
        }
        if ((bhfi.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) == 0) {
            result_code = KODEX_WIN_REJECT_NON_REGULAR;
            kodex_win_set_detail(detail_out, detail_cap, "Installation path or ancestor is not a directory.");
            goto cleanup;
        }
        if ((bhfi.dwFileAttributes & (FILE_ATTRIBUTE_OFFLINE | FILE_ATTRIBUTE_DEVICE |
                                      KODEX_WIN_FILE_ATTRIBUTE_RECALL_ON_OPEN |
                                      KODEX_WIN_FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS)) != 0) {
            result_code = KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
            kodex_win_set_detail(detail_out, detail_cap, "Installation path or ancestor is offline or cloud-backed.");
            goto cleanup;
        }
        if (kodex_win_is_remote_handle(h)) {
            result_code = KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
            kodex_win_set_detail(detail_out, detail_cap, "Installation path or ancestor is backed by a remote protocol.");
            goto cleanup;
        }

        int is_remote_final = 0;
        WCHAR *final_path = kodex_win_get_final_dos_path(h, &is_remote_final);
        if (final_path == NULL) {
            result_code = is_remote_final ? KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED : KODEX_WIN_REJECT_PATH_RESOLUTION;
            kodex_win_set_detail(detail_out, detail_cap, "Failed to resolve canonical local DOS path for directory component.");
            goto cleanup;
        }
        if (final_path[0] != normalized[0] || kodex_win_count_path_segments(final_path) != i + 1) {
            HeapFree(GetProcessHeap(), 0, final_path);
            result_code = KODEX_WIN_REJECT_SYMLINK_OR_REPARSE;
            kodex_win_set_detail(detail_out, detail_cap, "Directory resolves across a redirected or unexpected path hierarchy.");
            goto cleanup;
        }

        ULONGLONG seg_vol = 0;
        if (!kodex_win_format_file_id_info(h, NULL, 0, NULL, 0, &seg_vol)) {
            HeapFree(GetProcessHeap(), 0, final_path);
            result_code = KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
            kodex_win_set_detail(detail_out, detail_cap, "Volume does not support FileIdInfo.");
            goto cleanup;
        }
        if (!has_root_vol) {
            root_vol_serial = seg_vol;
            has_root_vol = 1;
        } else if (seg_vol != root_vol_serial) {
            HeapFree(GetProcessHeap(), 0, final_path);
            result_code = KODEX_WIN_REJECT_SYMLINK_OR_REPARSE;
            kodex_win_set_detail(detail_out, detail_cap, "Installation path crosses a mounted volume boundary.");
            goto cleanup;
        }

        kodex_win_acl_role role;
        DWORD required_access = 0;
        if (i == seg_count - 1) {
            role = KODEX_WIN_ACL_TARGET_INSTALL_DIR;
            required_access = KODEX_WIN_DIR_REQUIRED_USER_ACCESS;
        } else if (i == existing_count - 1) {
            role = KODEX_WIN_ACL_CREATABLE_PARENT;
            required_access = KODEX_WIN_CREATABLE_PARENT_USER_ACCESS;
        } else if (i == 0) {
            role = KODEX_WIN_ACL_ROOT_ANCESTOR;
        } else {
            role = KODEX_WIN_ACL_EXISTING_ANCESTOR;
        }

        int acl_reject = kodex_win_verify_handle_security(h, &ctx, role, required_access, NULL, detail_out, detail_cap);
        if (acl_reject != 0) {
            HeapFree(GetProcessHeap(), 0, final_path);
            result_code = acl_reject;
            goto cleanup;
        }

        if (i == existing_count - 1) {
            deepest_final = final_path;
        } else {
            HeapFree(GetProcessHeap(), 0, final_path);
        }
    }

    /* Verify local NTFS + hardlink + Win10 1809+ POSIX rename on deepest existing handle. */
    {
        HANDLE h_deep = handles[existing_count - 1];
        int vol_reject = kodex_win_verify_ntfs_1809_volume(h_deep, detail_out, detail_cap);
        if (vol_reject != 0) {
            result_code = vol_reject;
            goto cleanup;
        }
    }

    /* Construct canonicalInstallDir from deepest_final + any missing normalized tail segments. */
    if (existing_count == seg_count) {
        canonical_full = deepest_final;
        deepest_final = NULL;
    } else {
        size_t tail_off = prefix_ends[existing_count - 1];
        /* For drive root X:\, tail starts right at index 3 without an extra separator in normalized. */
        const WCHAR *tail = normalized + tail_off;
        while (*tail == L'\\') tail++;
        size_t base_len = wcslen(deepest_final);
        size_t tail_len = wcslen(tail);
        int need_sep = (base_len > 0 && deepest_final[base_len - 1] != L'\\');
        canonical_full = (WCHAR *)HeapAlloc(
            GetProcessHeap(),
            0,
            (base_len + (need_sep ? 1U : 0U) + tail_len + 1U) * sizeof(WCHAR)
        );
        if (canonical_full == NULL) {
            result_code = KODEX_WIN_REJECT_PATH_RESOLUTION;
            kodex_win_set_detail(detail_out, detail_cap, "Out of memory composing canonical path.");
            goto cleanup;
        }
        memcpy(canonical_full, deepest_final, base_len * sizeof(WCHAR));
        size_t pos = base_len;
        if (need_sep) canonical_full[pos++] = L'\\';
        memcpy(canonical_full + pos, tail, (tail_len + 1U) * sizeof(WCHAR));
    }

    if (kodex_win_is_temp_or_shared(canonical_full, detail_out, detail_cap)) {
        result_code = KODEX_WIN_REJECT_TEMP_OR_SHARED;
        goto cleanup;
    }

    if (!kodex_win_wide_to_utf8_buf(canonical_full, canonical_dir_out, canonical_dir_cap)) {
        result_code = KODEX_WIN_REJECT_PATH_RESOLUTION;
        kodex_win_set_detail(detail_out, detail_cap, "Canonical installation path exceeds UTF-8 output buffer.");
        goto cleanup;
    }

    if (existing_count == seg_count) {
        ULONGLONG target_vol = 0;
        if (!kodex_win_format_file_id_info(
                handles[seg_count - 1],
                volume_id_out, volume_id_cap,
                dir_id_out, dir_id_cap,
                &target_vol)) {
            result_code = KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
            kodex_win_set_detail(detail_out, detail_cap, "Failed to query FileIdInfo for installation directory.");
            goto cleanup;
        }
        if (is_official_out) {
            *is_official_out = kodex_win_check_is_official_dir(
                canonical_full, 1, target_vol, dir_id_out, official_dir_utf8
            );
        }
        result_code = KODEX_WIN_ELIG_READY;
    } else {
        if (is_official_out) {
            *is_official_out = kodex_win_check_is_official_dir(
                canonical_full, 0, 0, NULL, official_dir_utf8
            );
        }
        result_code = KODEX_WIN_ELIG_CREATABLE;
    }

cleanup:
    if (deepest_final != NULL) HeapFree(GetProcessHeap(), 0, deepest_final);
    if (canonical_full != NULL) HeapFree(GetProcessHeap(), 0, canonical_full);
    for (int i = 0; i < seg_count; i++) {
        if (handles[i] != INVALID_HANDLE_VALUE) CloseHandle(handles[i]);
    }
    HeapFree(GetProcessHeap(), 0, handles);
    HeapFree(GetProcessHeap(), 0, prefix_ends);
    HeapFree(GetProcessHeap(), 0, normalized);
    kodex_win_free_user_context(&ctx);
    return result_code;
}

static inline int kodex_win_ensure_install_directory_impl(
    const char *install_dir_utf8,
    const char *official_dir_utf8,
    char *canonical_dir_out, int canonical_dir_cap,
    char *volume_id_out, int volume_id_cap,
    char *dir_id_out, int dir_id_cap,
    int *is_official_out,
    char *detail_out, int detail_cap
) {
    int status = kodex_win_inspect_installation_impl(
        install_dir_utf8, official_dir_utf8,
        canonical_dir_out, canonical_dir_cap,
        volume_id_out, volume_id_cap,
        dir_id_out, dir_id_cap,
        is_official_out,
        detail_out, detail_cap
    );
    if (status != KODEX_WIN_ELIG_CREATABLE) {
        return status;
    }

    kodex_win_user_context ctx;
    if (!kodex_win_init_user_context(&ctx, detail_out, detail_cap)) {
        return KODEX_WIN_REJECT_OWNER_OR_ACL;
    }
    kodex_win_restricted_sa rsa;
    if (!kodex_win_build_restricted_sa(&ctx, 1, 1, &rsa, detail_out, detail_cap)) {
        kodex_win_free_user_context(&ctx);
        return KODEX_WIN_REJECT_OWNER_OR_ACL;
    }

    int norm_reject = KODEX_WIN_REJECT_PATH_RESOLUTION;
    WCHAR *canonical = kodex_win_normalize_local_path(canonical_dir_out, &norm_reject, detail_out, detail_cap);
    if (canonical == NULL) {
        kodex_win_free_restricted_sa(&rsa);
        kodex_win_free_user_context(&ctx);
        return norm_reject;
    }

    /* Create each missing segment top-down with the restricted inheritable DACL. */
    size_t len = wcslen(canonical);
    size_t cursor = 3;
    while (cursor < len) {
        while (cursor < len && canonical[cursor] != L'\\') cursor++;
        WCHAR saved = canonical[cursor];
        canonical[cursor] = L'\0';
        WCHAR *api = kodex_win_to_api_path(canonical);
        canonical[cursor] = saved;
        if (api == NULL) {
            HeapFree(GetProcessHeap(), 0, canonical);
            kodex_win_free_restricted_sa(&rsa);
            kodex_win_free_user_context(&ctx);
            kodex_win_set_detail(detail_out, detail_cap, "Out of memory creating installation directory.");
            return KODEX_WIN_REJECT_PATH_RESOLUTION;
        }
        DWORD attrs = GetFileAttributesW(api);
        if (attrs == INVALID_FILE_ATTRIBUTES) {
            DWORD err = GetLastError();
            if (err == ERROR_FILE_NOT_FOUND || err == ERROR_PATH_NOT_FOUND) {
                if (!CreateDirectoryW(api, &rsa.sa)) {
                    DWORD create_err = GetLastError();
                    if (create_err != ERROR_ALREADY_EXISTS) {
                        HeapFree(GetProcessHeap(), 0, api);
                        HeapFree(GetProcessHeap(), 0, canonical);
                        kodex_win_free_restricted_sa(&rsa);
                        kodex_win_free_user_context(&ctx);
                        kodex_win_set_detail_err(detail_out, detail_cap, "CreateDirectoryW failed", create_err);
                        return KODEX_WIN_REJECT_READ_ONLY_UNWRITABLE;
                    }
                }
            } else {
                HeapFree(GetProcessHeap(), 0, api);
                HeapFree(GetProcessHeap(), 0, canonical);
                kodex_win_free_restricted_sa(&rsa);
                kodex_win_free_user_context(&ctx);
                kodex_win_set_detail_err(detail_out, detail_cap, "GetFileAttributesW failed during directory creation", err);
                return KODEX_WIN_REJECT_READ_ONLY_UNWRITABLE;
            }
        }
        HeapFree(GetProcessHeap(), 0, api);
        if (cursor < len && canonical[cursor] == L'\\') cursor++;
    }

    HeapFree(GetProcessHeap(), 0, canonical);
    kodex_win_free_restricted_sa(&rsa);
    kodex_win_free_user_context(&ctx);

    /* Re-verify the entire directory chain after creation. */
    return kodex_win_inspect_installation_impl(
        install_dir_utf8, official_dir_utf8,
        canonical_dir_out, canonical_dir_cap,
        volume_id_out, volume_id_cap,
        dir_id_out, dir_id_cap,
        is_official_out,
        detail_out, detail_cap
    );
}

/* ---- Regular file inspection (single open handle, no reparse follow, optional content stream) ---- */

static inline int kodex_win_filetime_to_epoch_ms(const FILETIME *ft, long long *out_ms) {
    ULARGE_INTEGER uli;
    uli.LowPart = ft->dwLowDateTime;
    uli.HighPart = ft->dwHighDateTime;
    const ULONGLONG epoch_diff = 116444736000000000ULL;
    if (uli.QuadPart < epoch_diff) return 0;
    *out_ms = (long long)((uli.QuadPart - epoch_diff) / 10000ULL);
    return 1;
}

static inline int kodex_win_open_regular_inspect_impl(
    const char *path_utf8,
    int need_content_stream,
    long long *handle_out,
    long long *size_out,
    long long *hard_link_count_out,
    long long *mtime_epoch_ms_out,
    int *has_mtime_out,
    int *is_executable_out,
    int *owner_verified_out,
    char *volume_id_out, int volume_id_cap,
    char *file_id_out, int file_id_cap,
    char *release_id_out, int release_id_cap,
    int *has_release_id_out,
    int *reject_reason_out,
    char *detail_out, int detail_cap
) {
    *handle_out = 0;
    *size_out = 0;
    *hard_link_count_out = 0;
    *mtime_epoch_ms_out = 0;
    *has_mtime_out = 0;
    *is_executable_out = 0;
    *owner_verified_out = 0;
    *has_release_id_out = 0;
    *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
    if (volume_id_out && volume_id_cap > 0) volume_id_out[0] = '\0';
    if (file_id_out && file_id_cap > 0) file_id_out[0] = '\0';
    if (release_id_out && release_id_cap > 0) release_id_out[0] = '\0';
    kodex_win_set_detail(detail_out, detail_cap, "");

    WCHAR *normalized = kodex_win_normalize_local_path(path_utf8, reject_reason_out, detail_out, detail_cap);
    if (normalized == NULL) return -1;
    WCHAR *api = kodex_win_to_api_path(normalized);
    HeapFree(GetProcessHeap(), 0, normalized);
    if (api == NULL) {
        *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory preparing file path.");
        return -1;
    }

    int can_read_data = 1;
    HANDLE h;
    DWORD open_err = ERROR_SUCCESS;
    if (need_content_stream) {
        /* Share READ and DELETE so POSIX_SEMANTICS replace is never blocked by our read handles, while excluding concurrent writers. */
        h = CreateFileW(
            api,
            FILE_READ_DATA | FILE_READ_ATTRIBUTES | READ_CONTROL,
            FILE_SHARE_READ | FILE_SHARE_DELETE,
            NULL,
            OPEN_EXISTING,
            FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
            NULL
        );
        if (h == INVALID_HANDLE_VALUE) open_err = GetLastError();
    } else {
        h = CreateFileW(
            api,
            FILE_READ_DATA | FILE_READ_ATTRIBUTES | READ_CONTROL,
            FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
            NULL,
            OPEN_EXISTING,
            FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
            NULL
        );
        if (h == INVALID_HANDLE_VALUE) {
            open_err = GetLastError();
            if (open_err == ERROR_SHARING_VIOLATION || open_err == ERROR_ACCESS_DENIED) {
                /* Allow metadata-only inspection (e.g. clean checking mtime of an actively downloading staging file). */
                can_read_data = 0;
                h = CreateFileW(
                    api,
                    FILE_READ_ATTRIBUTES | READ_CONTROL,
                    FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                    NULL,
                    OPEN_EXISTING,
                    FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
                    NULL
                );
                if (h == INVALID_HANDLE_VALUE) open_err = GetLastError();
            }
        }
    }
    HeapFree(GetProcessHeap(), 0, api);

    if (h == INVALID_HANDLE_VALUE) {
        if (open_err == ERROR_FILE_NOT_FOUND || open_err == ERROR_PATH_NOT_FOUND) {
            return 0; /* Absent */
        }
        if (open_err == ERROR_ACCESS_DENIED) {
            *reject_reason_out = KODEX_WIN_REJECT_OWNER_OR_ACL;
            kodex_win_set_detail_err(detail_out, detail_cap, "Access denied opening file", open_err);
            return -1;
        }
        *reject_reason_out = KODEX_WIN_REJECT_NON_REGULAR;
        kodex_win_set_detail_err(detail_out, detail_cap, "Failed to open regular file for inspection", open_err);
        return -1;
    }

    if (GetFileType(h) != FILE_TYPE_DISK) {
        CloseHandle(h);
        *reject_reason_out = KODEX_WIN_REJECT_NON_REGULAR;
        kodex_win_set_detail(detail_out, detail_cap, "Target is not a disk file.");
        return -1;
    }

    BY_HANDLE_FILE_INFORMATION bhfi;
    if (!GetFileInformationByHandle(h, &bhfi)) {
        DWORD err = GetLastError();
        CloseHandle(h);
        *reject_reason_out = KODEX_WIN_REJECT_NON_REGULAR;
        kodex_win_set_detail_err(detail_out, detail_cap, "GetFileInformationByHandle failed", err);
        return -1;
    }
    if ((bhfi.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
        CloseHandle(h);
        *reject_reason_out = KODEX_WIN_REJECT_SYMLINK_OR_REPARSE;
        kodex_win_set_detail(detail_out, detail_cap, "Target file is a symlink or reparse point.");
        return -1;
    }
    FILE_ATTRIBUTE_TAG_INFO tag_info;
    ZeroMemory(&tag_info, sizeof(tag_info));
    if (GetFileInformationByHandleEx(h, FileAttributeTagInfo, &tag_info, sizeof(tag_info))) {
        if ((tag_info.FileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0 || tag_info.ReparseTag != 0) {
            CloseHandle(h);
            *reject_reason_out = KODEX_WIN_REJECT_SYMLINK_OR_REPARSE;
            kodex_win_set_detail(detail_out, detail_cap, "Target file carries a reparse tag.");
            return -1;
        }
    }
    if ((bhfi.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0) {
        CloseHandle(h);
        *reject_reason_out = KODEX_WIN_REJECT_NON_REGULAR;
        kodex_win_set_detail(detail_out, detail_cap, "Target path is a directory, not a regular file.");
        return -1;
    }
    if ((bhfi.dwFileAttributes & (FILE_ATTRIBUTE_OFFLINE | FILE_ATTRIBUTE_DEVICE |
                                  KODEX_WIN_FILE_ATTRIBUTE_RECALL_ON_OPEN |
                                  KODEX_WIN_FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS)) != 0 ||
        kodex_win_is_remote_handle(h)) {
        CloseHandle(h);
        *reject_reason_out = KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
        kodex_win_set_detail(detail_out, detail_cap, "Target file is offline, remote, or cloud-backed.");
        return -1;
    }

    if (!kodex_win_format_file_id_info(h, volume_id_out, volume_id_cap, file_id_out, file_id_cap, NULL)) {
        CloseHandle(h);
        *reject_reason_out = KODEX_WIN_REJECT_REMOTE_OR_UNSUPPORTED;
        kodex_win_set_detail(detail_out, detail_cap, "FileIdInfo unavailable for target file.");
        return -1;
    }

    kodex_win_user_context ctx;
    if (!kodex_win_init_user_context(&ctx, detail_out, detail_cap)) {
        CloseHandle(h);
        *reject_reason_out = KODEX_WIN_REJECT_OWNER_OR_ACL;
        return -1;
    }
    int exec_flag = 0;
    char acl_detail[256];
    acl_detail[0] = '\0';
    int acl_reject = kodex_win_verify_handle_security(
        h, &ctx, KODEX_WIN_ACL_REGULAR_FILE, 0, &exec_flag, acl_detail, sizeof(acl_detail)
    );
    kodex_win_free_user_context(&ctx);
    if (acl_reject != 0) {
        CloseHandle(h);
        *reject_reason_out = acl_reject;
        kodex_win_set_detail(detail_out, detail_cap, acl_detail);
        return -1;
    }
    *owner_verified_out = 1;
    *is_executable_out = exec_flag;

    uint64_t fsize = ((uint64_t)bhfi.nFileSizeHigh << 32) | (uint64_t)bhfi.nFileSizeLow;
    *size_out = (long long)fsize;
    *hard_link_count_out = (long long)bhfi.nNumberOfLinks;
    *has_mtime_out = kodex_win_filetime_to_epoch_ms(&bhfi.ftLastWriteTime, mtime_epoch_ms_out);

    if (can_read_data) {
        int rewind_ok = 1;
        *has_release_id_out = kodex_win_read_pe_release_id_from_handle(
            h, fsize, release_id_out, release_id_cap, &rewind_ok
        );
        if (need_content_stream && !rewind_ok) {
            CloseHandle(h);
            *reject_reason_out = KODEX_WIN_REJECT_NON_REGULAR;
            kodex_win_set_detail(detail_out, detail_cap, "Failed rewinding file handle before SHA-256 read.");
            return -1;
        }
    }

    if (need_content_stream) {
        *handle_out = (long long)(intptr_t)h;
    } else {
        CloseHandle(h);
    }
    return 1;
}

static inline int kodex_win_read_handle_impl(long long handle, void *buffer, int max_bytes, int *os_error_out) {
    if (os_error_out) *os_error_out = 0;
    if (handle == 0 || max_bytes < 0 || (max_bytes > 0 && buffer == NULL)) {
        if (os_error_out) *os_error_out = ERROR_INVALID_PARAMETER;
        return -1;
    }
    if (max_bytes == 0) return 0;
    DWORD got = 0;
    if (!ReadFile((HANDLE)(intptr_t)handle, buffer, (DWORD)max_bytes, &got, NULL)) {
        if (os_error_out) *os_error_out = (int)GetLastError();
        return -1;
    }
    return (int)got;
}

static inline void kodex_win_close_handle_impl(long long handle) {
    if (handle != 0) {
        CloseHandle((HANDLE)(intptr_t)handle);
    }
}

/* ---- Sidecar lock file (LockFileEx, never unlinked) ---- */

static inline int kodex_win_lock_open_impl(const char *lock_path_utf8, long long *handle_out, char *detail_out, int detail_cap) {
    *handle_out = 0;
    kodex_win_set_detail(detail_out, detail_cap, "");
    int reject = KODEX_WIN_REJECT_PATH_RESOLUTION;
    WCHAR *normalized = kodex_win_normalize_local_path(lock_path_utf8, &reject, detail_out, detail_cap);
    if (normalized == NULL) return -1;

    kodex_win_user_context ctx;
    if (!kodex_win_init_user_context(&ctx, detail_out, detail_cap)) {
        HeapFree(GetProcessHeap(), 0, normalized);
        return -1;
    }
    kodex_win_restricted_sa rsa;
    if (!kodex_win_build_restricted_sa(&ctx, 0, 1, &rsa, detail_out, detail_cap)) {
        kodex_win_free_user_context(&ctx);
        HeapFree(GetProcessHeap(), 0, normalized);
        return -1;
    }

    WCHAR *api = kodex_win_to_api_path(normalized);
    HeapFree(GetProcessHeap(), 0, normalized);
    if (api == NULL) {
        kodex_win_free_restricted_sa(&rsa);
        kodex_win_free_user_context(&ctx);
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory preparing lock path.");
        return -1;
    }

    HANDLE h = CreateFileW(
        api,
        GENERIC_READ | GENERIC_WRITE | READ_CONTROL,
        FILE_SHARE_READ | FILE_SHARE_WRITE,
        &rsa.sa,
        OPEN_ALWAYS,
        FILE_FLAG_OPEN_REPARSE_POINT | FILE_ATTRIBUTE_NORMAL,
        NULL
    );
    DWORD open_err = GetLastError();
    HeapFree(GetProcessHeap(), 0, api);
    kodex_win_free_restricted_sa(&rsa);
    if (h == INVALID_HANDLE_VALUE) {
        kodex_win_free_user_context(&ctx);
        kodex_win_set_detail_err(detail_out, detail_cap, "Failed to open installation lock file", open_err);
        return -1;
    }

    BY_HANDLE_FILE_INFORMATION bhfi;
    if (GetFileType(h) != FILE_TYPE_DISK ||
        !GetFileInformationByHandle(h, &bhfi) ||
        (bhfi.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) != 0 ||
        kodex_win_verify_handle_security(h, &ctx, KODEX_WIN_ACL_REGULAR_FILE, 0, NULL, detail_out, detail_cap) != 0) {
        CloseHandle(h);
        kodex_win_free_user_context(&ctx);
        if (detail_out && detail_out[0] == '\0') {
            kodex_win_set_detail(detail_out, detail_cap, "Installation lock file is not a valid user-owned regular file.");
        }
        return -1;
    }
    kodex_win_free_user_context(&ctx);
    *handle_out = (long long)(intptr_t)h;
    return 0;
}

static inline int kodex_win_lock_try_acquire_impl(long long handle, int *os_error_out) {
    if (os_error_out) *os_error_out = 0;
    if (handle == 0) {
        if (os_error_out) *os_error_out = ERROR_INVALID_HANDLE;
        return -1;
    }
    OVERLAPPED ov;
    ZeroMemory(&ov, sizeof(ov));
    if (LockFileEx((HANDLE)(intptr_t)handle, LOCKFILE_EXCLUSIVE_LOCK | LOCKFILE_FAIL_IMMEDIATELY, 0, 1, 0, &ov)) {
        return 0;
    }
    DWORD err = GetLastError();
    if (err == ERROR_LOCK_VIOLATION) return 1;
    if (os_error_out) *os_error_out = (int)err;
    return -1;
}

static inline int kodex_win_lock_release_and_close_impl(long long handle, int *os_error_out) {
    if (os_error_out) *os_error_out = 0;
    if (handle == 0) return 0;
    HANDLE h = (HANDLE)(intptr_t)handle;
    OVERLAPPED ov;
    ZeroMemory(&ov, sizeof(ov));
    DWORD first_err = 0;
    if (!UnlockFileEx(h, 0, 1, 0, &ov)) {
        first_err = GetLastError();
    }
    if (!CloseHandle(h) && first_err == 0) {
        first_err = GetLastError();
    }
    if (first_err != 0) {
        if (os_error_out) *os_error_out = (int)first_err;
        return -1;
    }
    return 0;
}

/* ---- Exclusive staging creation & executable/sync ---- */

static inline int kodex_win_verify_parent_dir_ready(const WCHAR *dir_norm, const kodex_win_user_context *ctx, ULONGLONG *vol_serial_out, char *detail_out, int detail_cap) {
    WCHAR *api = kodex_win_to_api_path(dir_norm);
    if (api == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory opening parent directory.");
        return 0;
    }
    HANDLE h = CreateFileW(
        api,
        FILE_READ_ATTRIBUTES | READ_CONTROL,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
        NULL
    );
    DWORD err = GetLastError();
    HeapFree(GetProcessHeap(), 0, api);
    if (h == INVALID_HANDLE_VALUE) {
        kodex_win_set_detail_err(detail_out, detail_cap, "Failed opening installation directory", err);
        return 0;
    }
    BY_HANDLE_FILE_INFORMATION bhfi;
    int ok = 0;
    if (GetFileType(h) != FILE_TYPE_DISK ||
        !GetFileInformationByHandle(h, &bhfi) ||
        (bhfi.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) == 0 ||
        (bhfi.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Parent directory is missing, non-directory, or a reparse point.");
    } else if (kodex_win_verify_ntfs_1809_volume(h, detail_out, detail_cap) != 0) {
        /* detail already populated */
    } else if (kodex_win_verify_handle_security(h, ctx, KODEX_WIN_ACL_TARGET_INSTALL_DIR, KODEX_WIN_DIR_REQUIRED_USER_ACCESS, NULL, detail_out, detail_cap) != 0) {
        /* detail already populated */
    } else if (!kodex_win_format_file_id_info(h, NULL, 0, NULL, 0, vol_serial_out)) {
        kodex_win_set_detail(detail_out, detail_cap, "Failed to query FileIdInfo on parent directory.");
    } else {
        ok = 1;
    }
    CloseHandle(h);
    return ok;
}

static inline int kodex_win_create_exclusive_staging_impl(
    const char *install_dir_utf8,
    const char *file_name_utf8,
    char *created_path_out, int created_path_cap,
    char *detail_out, int detail_cap
) {
    if (created_path_out && created_path_cap > 0) created_path_out[0] = '\0';
    kodex_win_set_detail(detail_out, detail_cap, "");

    WCHAR *dir_norm = kodex_win_normalize_local_path(install_dir_utf8, NULL, detail_out, detail_cap);
    if (dir_norm == NULL) return -1;
    WCHAR *name_wide = kodex_win_utf8_to_wide(file_name_utf8);
    if (name_wide == NULL || kodex_win_is_reserved_component(name_wide, wcslen(name_wide))) {
        if (name_wide) HeapFree(GetProcessHeap(), 0, name_wide);
        HeapFree(GetProcessHeap(), 0, dir_norm);
        kodex_win_set_detail(detail_out, detail_cap, "Invalid staging filename.");
        return -1;
    }
    WCHAR *target_norm = kodex_win_join_child(dir_norm, name_wide);
    HeapFree(GetProcessHeap(), 0, name_wide);
    if (target_norm == NULL) {
        HeapFree(GetProcessHeap(), 0, dir_norm);
        kodex_win_set_detail(detail_out, detail_cap, "Failed to construct staging file path.");
        return -1;
    }

    kodex_win_user_context ctx;
    if (!kodex_win_init_user_context(&ctx, detail_out, detail_cap)) {
        HeapFree(GetProcessHeap(), 0, target_norm);
        HeapFree(GetProcessHeap(), 0, dir_norm);
        return -1;
    }
    ULONGLONG dir_vol = 0;
    if (!kodex_win_verify_parent_dir_ready(dir_norm, &ctx, &dir_vol, detail_out, detail_cap)) {
        kodex_win_free_user_context(&ctx);
        HeapFree(GetProcessHeap(), 0, target_norm);
        HeapFree(GetProcessHeap(), 0, dir_norm);
        return -1;
    }
    HeapFree(GetProcessHeap(), 0, dir_norm);

    kodex_win_restricted_sa rsa;
    if (!kodex_win_build_restricted_sa(&ctx, 0, 1, &rsa, detail_out, detail_cap)) {
        kodex_win_free_user_context(&ctx);
        HeapFree(GetProcessHeap(), 0, target_norm);
        return -1;
    }

    WCHAR *api = kodex_win_to_api_path(target_norm);
    if (api == NULL) {
        kodex_win_free_restricted_sa(&rsa);
        kodex_win_free_user_context(&ctx);
        HeapFree(GetProcessHeap(), 0, target_norm);
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory preparing staging path.");
        return -1;
    }

    HANDLE h = CreateFileW(
        api,
        GENERIC_READ | GENERIC_WRITE,
        FILE_SHARE_READ | FILE_SHARE_DELETE,
        &rsa.sa,
        CREATE_NEW,
        FILE_FLAG_OPEN_REPARSE_POINT | FILE_ATTRIBUTE_NORMAL,
        NULL
    );
    DWORD err = GetLastError();
    HeapFree(GetProcessHeap(), 0, api);
    kodex_win_free_restricted_sa(&rsa);
    kodex_win_free_user_context(&ctx);
    if (h == INVALID_HANDLE_VALUE) {
        HeapFree(GetProcessHeap(), 0, target_norm);
        kodex_win_set_detail_err(detail_out, detail_cap, "CreateFileW(CREATE_NEW) failed for staging slot", err);
        return -1;
    }

    BY_HANDLE_FILE_INFORMATION bhfi;
    ULONGLONG file_vol = 0;
    int valid = GetFileType(h) == FILE_TYPE_DISK &&
                GetFileInformationByHandle(h, &bhfi) &&
                (bhfi.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) == 0 &&
                kodex_win_format_file_id_info(h, NULL, 0, NULL, 0, &file_vol) &&
                file_vol == dir_vol;
    CloseHandle(h);
    if (!valid) {
        HeapFree(GetProcessHeap(), 0, target_norm);
        kodex_win_set_detail(detail_out, detail_cap, "Created staging file failed regular/same-volume check.");
        return -1;
    }
    int converted = kodex_win_wide_to_utf8_buf(target_norm, created_path_out, created_path_cap);
    HeapFree(GetProcessHeap(), 0, target_norm);
    if (!converted) {
        kodex_win_set_detail(detail_out, detail_cap, "Staging path exceeds UTF-8 buffer.");
        return -1;
    }
    return 0;
}

static inline int kodex_win_mark_executable_and_sync_impl(const char *path_utf8, char *detail_out, int detail_cap) {
    kodex_win_set_detail(detail_out, detail_cap, "");
    WCHAR *norm = kodex_win_normalize_local_path(path_utf8, NULL, detail_out, detail_cap);
    if (norm == NULL) return -1;
    WCHAR *api = kodex_win_to_api_path(norm);
    HeapFree(GetProcessHeap(), 0, norm);
    if (api == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory preparing executable path.");
        return -1;
    }

    kodex_win_user_context ctx;
    if (!kodex_win_init_user_context(&ctx, detail_out, detail_cap)) {
        HeapFree(GetProcessHeap(), 0, api);
        return -1;
    }

    HANDLE h = CreateFileW(
        api,
        GENERIC_READ | GENERIC_WRITE | WRITE_DAC | READ_CONTROL,
        FILE_SHARE_READ | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_FLAG_OPEN_REPARSE_POINT | FILE_ATTRIBUTE_NORMAL,
        NULL
    );
    DWORD open_err = GetLastError();
    HeapFree(GetProcessHeap(), 0, api);
    if (h == INVALID_HANDLE_VALUE) {
        kodex_win_free_user_context(&ctx);
        kodex_win_set_detail_err(detail_out, detail_cap, "Failed opening file for markExecutableAndSync", open_err);
        return -1;
    }

    int ok = 0;
    BY_HANDLE_FILE_INFORMATION bhfi;
    if (GetFileType(h) != FILE_TYPE_DISK ||
        !GetFileInformationByHandle(h, &bhfi) ||
        (bhfi.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "markExecutableAndSync refused non-regular or reparse target.");
    } else if (kodex_win_verify_handle_security(h, &ctx, KODEX_WIN_ACL_REGULAR_FILE, 0, NULL, detail_out, detail_cap) != 0) {
        /* detail already set */
    } else {
        /* Clear FILE_ATTRIBUTE_READONLY if set, preserving timestamps. */
        int attr_ok = 1;
        if ((bhfi.dwFileAttributes & FILE_ATTRIBUTE_READONLY) != 0) {
            FILE_BASIC_INFO basic;
            ZeroMemory(&basic, sizeof(basic));
            DWORD new_attrs = bhfi.dwFileAttributes & ~((DWORD)FILE_ATTRIBUTE_READONLY);
            basic.FileAttributes = (new_attrs == 0) ? FILE_ATTRIBUTE_NORMAL : new_attrs;
            if (!SetFileInformationByHandle(h, FileBasicInfo, &basic, sizeof(basic))) {
                kodex_win_set_detail_err(detail_out, detail_cap, "Failed clearing read-only attribute", GetLastError());
                attr_ok = 0;
            }
        }
        if (attr_ok) {
            kodex_win_restricted_sa rsa;
            if (kodex_win_build_restricted_sa(&ctx, 0, 1, &rsa, detail_out, detail_cap)) {
                DWORD sec_err = SetSecurityInfo(
                    h,
                    SE_FILE_OBJECT,
                    DACL_SECURITY_INFORMATION | PROTECTED_DACL_SECURITY_INFORMATION,
                    NULL,
                    NULL,
                    rsa.acl,
                    NULL
                );
                kodex_win_free_restricted_sa(&rsa);
                if (sec_err != ERROR_SUCCESS) {
                    kodex_win_set_detail_err(detail_out, detail_cap, "SetSecurityInfo failed setting executable ACL", sec_err);
                } else if (!FlushFileBuffers(h)) {
                    kodex_win_set_detail_err(detail_out, detail_cap, "FlushFileBuffers failed", GetLastError());
                } else {
                    ok = 1;
                }
            }
        }
    }

    CloseHandle(h);
    kodex_win_free_user_context(&ctx);
    return ok ? 0 : -1;
}

/* ---- Private text read & private temp write ---- */

/*
 * Returns: 0 = Absent, 1 = Ready to read (*handle_out set), 2 = TooLarge, -1 = Invalid (*reject_reason_out), -2 = Failed.
 */
static inline int kodex_win_open_private_read_impl(
    const char *path_utf8,
    long long max_bytes,
    long long *handle_out,
    long long *size_out,
    int *reject_reason_out,
    char *detail_out, int detail_cap
) {
    *handle_out = 0;
    *size_out = 0;
    *reject_reason_out = KODEX_WIN_REJECT_PATH_RESOLUTION;
    kodex_win_set_detail(detail_out, detail_cap, "");

    if (max_bytes < 0) {
        kodex_win_set_detail(detail_out, detail_cap, "maxBytes must be non-negative.");
        return -2;
    }

    WCHAR *norm = kodex_win_normalize_local_path(path_utf8, reject_reason_out, detail_out, detail_cap);
    if (norm == NULL) return -1;
    WCHAR *api = kodex_win_to_api_path(norm);
    HeapFree(GetProcessHeap(), 0, norm);
    if (api == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory preparing private file path.");
        return -2;
    }

    /* Share DELETE so atomic POSIX_SEMANTICS receipt replacement never blocks readers. */
    HANDLE h = CreateFileW(
        api,
        FILE_READ_DATA | FILE_READ_ATTRIBUTES | READ_CONTROL,
        FILE_SHARE_READ | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
        NULL
    );
    DWORD open_err = GetLastError();
    HeapFree(GetProcessHeap(), 0, api);
    if (h == INVALID_HANDLE_VALUE) {
        if (open_err == ERROR_FILE_NOT_FOUND || open_err == ERROR_PATH_NOT_FOUND) return 0;
        if (open_err == ERROR_ACCESS_DENIED) {
            *reject_reason_out = KODEX_WIN_REJECT_OWNER_OR_ACL;
            kodex_win_set_detail_err(detail_out, detail_cap, "Access denied opening private file", open_err);
            return -1;
        }
        kodex_win_set_detail_err(detail_out, detail_cap, "Failed opening private file", open_err);
        return -2;
    }

    if (GetFileType(h) != FILE_TYPE_DISK) {
        CloseHandle(h);
        *reject_reason_out = KODEX_WIN_REJECT_NON_REGULAR;
        kodex_win_set_detail(detail_out, detail_cap, "Private file is not a disk file.");
        return -1;
    }
    BY_HANDLE_FILE_INFORMATION bhfi;
    if (!GetFileInformationByHandle(h, &bhfi)) {
        DWORD err = GetLastError();
        CloseHandle(h);
        kodex_win_set_detail_err(detail_out, detail_cap, "GetFileInformationByHandle failed on private file", err);
        return -2;
    }
    if ((bhfi.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
        CloseHandle(h);
        *reject_reason_out = KODEX_WIN_REJECT_SYMLINK_OR_REPARSE;
        kodex_win_set_detail(detail_out, detail_cap, "Private file is a symlink or reparse point.");
        return -1;
    }
    if ((bhfi.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0) {
        CloseHandle(h);
        *reject_reason_out = KODEX_WIN_REJECT_NON_REGULAR;
        kodex_win_set_detail(detail_out, detail_cap, "Private file path is a directory.");
        return -1;
    }

    kodex_win_user_context ctx;
    if (!kodex_win_init_user_context(&ctx, detail_out, detail_cap)) {
        CloseHandle(h);
        *reject_reason_out = KODEX_WIN_REJECT_OWNER_OR_ACL;
        return -1;
    }
    int acl_reject = kodex_win_verify_handle_security(h, &ctx, KODEX_WIN_ACL_PRIVATE_FILE, 0, NULL, detail_out, detail_cap);
    kodex_win_free_user_context(&ctx);
    if (acl_reject != 0) {
        CloseHandle(h);
        *reject_reason_out = acl_reject;
        return -1;
    }

    uint64_t fsize = ((uint64_t)bhfi.nFileSizeHigh << 32) | (uint64_t)bhfi.nFileSizeLow;
    if (fsize > (uint64_t)max_bytes) {
        CloseHandle(h);
        return 2; /* TooLarge */
    }
    *size_out = (long long)fsize;
    *handle_out = (long long)(intptr_t)h;
    return 1;
}

static inline int kodex_win_write_private_temp_impl(
    const char *dir_utf8,
    const char *temp_name_utf8,
    const void *data,
    int data_len,
    char *temp_path_out, int temp_path_cap,
    char *detail_out, int detail_cap
) {
    if (temp_path_out && temp_path_cap > 0) temp_path_out[0] = '\0';
    kodex_win_set_detail(detail_out, detail_cap, "");
    if (data_len < 0 || (data_len > 0 && data == NULL)) {
        kodex_win_set_detail(detail_out, detail_cap, "Invalid data buffer for private temp write.");
        return -1;
    }

    WCHAR *dir_norm = kodex_win_normalize_local_path(dir_utf8, NULL, detail_out, detail_cap);
    if (dir_norm == NULL) return -1;
    WCHAR *name_wide = kodex_win_utf8_to_wide(temp_name_utf8);
    if (name_wide == NULL || kodex_win_is_reserved_component(name_wide, wcslen(name_wide))) {
        if (name_wide) HeapFree(GetProcessHeap(), 0, name_wide);
        HeapFree(GetProcessHeap(), 0, dir_norm);
        kodex_win_set_detail(detail_out, detail_cap, "Invalid private temp filename.");
        return -1;
    }
    WCHAR *temp_norm = kodex_win_join_child(dir_norm, name_wide);
    HeapFree(GetProcessHeap(), 0, name_wide);
    if (temp_norm == NULL) {
        HeapFree(GetProcessHeap(), 0, dir_norm);
        kodex_win_set_detail(detail_out, detail_cap, "Failed building private temp file path.");
        return -1;
    }

    kodex_win_user_context ctx;
    if (!kodex_win_init_user_context(&ctx, detail_out, detail_cap)) {
        HeapFree(GetProcessHeap(), 0, temp_norm);
        HeapFree(GetProcessHeap(), 0, dir_norm);
        return -1;
    }
    ULONGLONG dir_vol = 0;
    if (!kodex_win_verify_parent_dir_ready(dir_norm, &ctx, &dir_vol, detail_out, detail_cap)) {
        kodex_win_free_user_context(&ctx);
        HeapFree(GetProcessHeap(), 0, temp_norm);
        HeapFree(GetProcessHeap(), 0, dir_norm);
        return -1;
    }
    HeapFree(GetProcessHeap(), 0, dir_norm);

    /* Private receipt temp file: strictly current user + SYSTEM (protected DACL). */
    kodex_win_restricted_sa rsa;
    if (!kodex_win_build_restricted_sa(&ctx, 0, 0, &rsa, detail_out, detail_cap)) {
        kodex_win_free_user_context(&ctx);
        HeapFree(GetProcessHeap(), 0, temp_norm);
        return -1;
    }
    WCHAR *api = kodex_win_to_api_path(temp_norm);
    if (api == NULL) {
        kodex_win_free_restricted_sa(&rsa);
        kodex_win_free_user_context(&ctx);
        HeapFree(GetProcessHeap(), 0, temp_norm);
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory preparing private temp path.");
        return -1;
    }

    HANDLE h = CreateFileW(
        api,
        GENERIC_READ | GENERIC_WRITE | DELETE,
        FILE_SHARE_DELETE,
        &rsa.sa,
        CREATE_NEW,
        FILE_FLAG_OPEN_REPARSE_POINT | FILE_ATTRIBUTE_NORMAL,
        NULL
    );
    DWORD err = GetLastError();
    kodex_win_free_restricted_sa(&rsa);
    kodex_win_free_user_context(&ctx);
    if (h == INVALID_HANDLE_VALUE) {
        HeapFree(GetProcessHeap(), 0, api);
        HeapFree(GetProcessHeap(), 0, temp_norm);
        kodex_win_set_detail_err(detail_out, detail_cap, "CreateFileW(CREATE_NEW) failed for private temp file", err);
        return -1;
    }

    int ok = 1;
    const uint8_t *src = (const uint8_t *)data;
    DWORD remaining = (DWORD)data_len;
    DWORD offset = 0;
    while (remaining > 0) {
        DWORD written = 0;
        if (!WriteFile(h, src + offset, remaining, &written, NULL) || written == 0) {
            kodex_win_set_detail_err(detail_out, detail_cap, "WriteFile failed for private temp file", GetLastError());
            ok = 0;
            break;
        }
        offset += written;
        remaining -= written;
    }
    if (ok && !FlushFileBuffers(h)) {
        kodex_win_set_detail_err(detail_out, detail_cap, "FlushFileBuffers failed for private temp file", GetLastError());
        ok = 0;
    }
    if (!ok) {
        kodex_win_file_disposition_info_ex disp;
        disp.Flags = KODEX_WIN_FILE_DISPOSITION_FLAG_DELETE | KODEX_WIN_FILE_DISPOSITION_FLAG_POSIX_SEMANTICS;
        SetFileInformationByHandle(h, KODEX_WIN_FILE_INFO_DISPOSITION_EX, &disp, sizeof(disp));
        CloseHandle(h);
        HeapFree(GetProcessHeap(), 0, api);
        HeapFree(GetProcessHeap(), 0, temp_norm);
        return -1;
    }
    CloseHandle(h);
    HeapFree(GetProcessHeap(), 0, api);

    int converted = kodex_win_wide_to_utf8_buf(temp_norm, temp_path_out, temp_path_cap);
    HeapFree(GetProcessHeap(), 0, temp_norm);
    if (!converted) {
        kodex_win_set_detail(detail_out, detail_cap, "Private temp path exceeds UTF-8 buffer.");
        return -1;
    }
    return 0;
}

/* ---- Transaction backup hardlink (CreateHardLinkW, never moving entry away) ---- */

static inline int kodex_win_create_backup_hardlink_impl(
    const char *entry_path_utf8,
    const char *backup_path_utf8,
    char *detail_out, int detail_cap
) {
    kodex_win_set_detail(detail_out, detail_cap, "");
    WCHAR *entry_norm = kodex_win_normalize_local_path(entry_path_utf8, NULL, detail_out, detail_cap);
    if (entry_norm == NULL) return -1;
    WCHAR *backup_norm = kodex_win_normalize_local_path(backup_path_utf8, NULL, detail_out, detail_cap);
    if (backup_norm == NULL) {
        HeapFree(GetProcessHeap(), 0, entry_norm);
        return -1;
    }

    WCHAR *entry_parent = NULL;
    WCHAR *backup_parent = NULL;
    const WCHAR *entry_name = NULL;
    const WCHAR *backup_name = NULL;
    if (!kodex_win_extract_parent_and_name(entry_norm, &entry_parent, &entry_name) ||
        !kodex_win_extract_parent_and_name(backup_norm, &backup_parent, &backup_name) ||
        _wcsicmp(entry_parent, backup_parent) != 0) {
        if (entry_parent) HeapFree(GetProcessHeap(), 0, entry_parent);
        if (backup_parent) HeapFree(GetProcessHeap(), 0, backup_parent);
        HeapFree(GetProcessHeap(), 0, entry_norm);
        HeapFree(GetProcessHeap(), 0, backup_norm);
        kodex_win_set_detail(detail_out, detail_cap, "Backup hardlink must reside in the same directory as the live entry.");
        return -1;
    }

    kodex_win_user_context ctx;
    if (!kodex_win_init_user_context(&ctx, detail_out, detail_cap)) {
        HeapFree(GetProcessHeap(), 0, entry_parent);
        HeapFree(GetProcessHeap(), 0, backup_parent);
        HeapFree(GetProcessHeap(), 0, entry_norm);
        HeapFree(GetProcessHeap(), 0, backup_norm);
        return -1;
    }
    ULONGLONG dir_vol = 0;
    int parent_ok = kodex_win_verify_parent_dir_ready(entry_parent, &ctx, &dir_vol, detail_out, detail_cap);
    HeapFree(GetProcessHeap(), 0, entry_parent);
    HeapFree(GetProcessHeap(), 0, backup_parent);
    if (!parent_ok) {
        kodex_win_free_user_context(&ctx);
        HeapFree(GetProcessHeap(), 0, entry_norm);
        HeapFree(GetProcessHeap(), 0, backup_norm);
        return -1;
    }

    WCHAR *entry_api = kodex_win_to_api_path(entry_norm);
    WCHAR *backup_api = kodex_win_to_api_path(backup_norm);
    HeapFree(GetProcessHeap(), 0, entry_norm);
    HeapFree(GetProcessHeap(), 0, backup_norm);
    if (entry_api == NULL || backup_api == NULL) {
        if (entry_api) HeapFree(GetProcessHeap(), 0, entry_api);
        if (backup_api) HeapFree(GetProcessHeap(), 0, backup_api);
        kodex_win_free_user_context(&ctx);
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory preparing hardlink paths.");
        return -1;
    }

    /* Verify entry is a non-reparse regular disk file owned by current user on the same volume. */
    HANDLE h_entry = CreateFileW(
        entry_api,
        FILE_READ_ATTRIBUTES | READ_CONTROL,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
        NULL
    );
    if (h_entry == INVALID_HANDLE_VALUE) {
        DWORD err = GetLastError();
        HeapFree(GetProcessHeap(), 0, entry_api);
        HeapFree(GetProcessHeap(), 0, backup_api);
        kodex_win_free_user_context(&ctx);
        kodex_win_set_detail_err(detail_out, detail_cap, "Failed opening entry before CreateHardLinkW", err);
        return -1;
    }
    BY_HANDLE_FILE_INFORMATION bhfi;
    ULONGLONG entry_vol = 0;
    int entry_ok = GetFileType(h_entry) == FILE_TYPE_DISK &&
                   GetFileInformationByHandle(h_entry, &bhfi) &&
                   (bhfi.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) == 0 &&
                   kodex_win_format_file_id_info(h_entry, NULL, 0, NULL, 0, &entry_vol) &&
                   entry_vol == dir_vol &&
                   kodex_win_verify_handle_security(h_entry, &ctx, KODEX_WIN_ACL_REGULAR_FILE, 0, NULL, detail_out, detail_cap) == 0;
    CloseHandle(h_entry);
    kodex_win_free_user_context(&ctx);
    if (!entry_ok) {
        HeapFree(GetProcessHeap(), 0, entry_api);
        HeapFree(GetProcessHeap(), 0, backup_api);
        if (detail_out && detail_out[0] == '\0') {
            kodex_win_set_detail(detail_out, detail_cap, "Entry failed regular-file or same-volume verification before hardlink.");
        }
        return -1;
    }

    /* CreateHardLinkW(lpFileName=newLink, lpExistingFileName=existingFile, lpSecurityAttributes=NULL). */
    BOOL linked = CreateHardLinkW(backup_api, entry_api, NULL);
    DWORD link_err = GetLastError();
    HeapFree(GetProcessHeap(), 0, entry_api);
    HeapFree(GetProcessHeap(), 0, backup_api);
    if (!linked) {
        kodex_win_set_detail_err(detail_out, detail_cap, "CreateHardLinkW failed", link_err);
        return -1;
    }
    return 0;
}

/*
 * Single-step same-directory atomic replacement via Windows 10 1809+ FileRenameInfoEx with
 * FILE_RENAME_FLAG_REPLACE_IF_EXISTS | FILE_RENAME_FLAG_POSIX_SEMANTICS.
 * Never moves target away first, never writes in place, and never terminates occupying processes.
 */
static inline int kodex_win_atomic_replace_once_impl(
    const char *source_path_utf8,
    const char *target_path_utf8,
    char *detail_out, int detail_cap
) {
    kodex_win_set_detail(detail_out, detail_cap, "");
    WCHAR *src_norm = kodex_win_normalize_local_path(source_path_utf8, NULL, detail_out, detail_cap);
    if (src_norm == NULL) return KODEX_WIN_REPLACE_FAILED;
    WCHAR *dst_norm = kodex_win_normalize_local_path(target_path_utf8, NULL, detail_out, detail_cap);
    if (dst_norm == NULL) {
        HeapFree(GetProcessHeap(), 0, src_norm);
        return KODEX_WIN_REPLACE_FAILED;
    }

    WCHAR *src_parent = NULL;
    WCHAR *dst_parent = NULL;
    const WCHAR *src_name = NULL;
    const WCHAR *dst_name = NULL;
    if (!kodex_win_extract_parent_and_name(src_norm, &src_parent, &src_name) ||
        !kodex_win_extract_parent_and_name(dst_norm, &dst_parent, &dst_name) ||
        _wcsicmp(src_parent, dst_parent) != 0) {
        if (src_parent) HeapFree(GetProcessHeap(), 0, src_parent);
        if (dst_parent) HeapFree(GetProcessHeap(), 0, dst_parent);
        HeapFree(GetProcessHeap(), 0, src_norm);
        HeapFree(GetProcessHeap(), 0, dst_norm);
        kodex_win_set_detail(detail_out, detail_cap, "Atomic replace requires source and target to be in the same directory.");
        return KODEX_WIN_REPLACE_FAILED;
    }

    kodex_win_user_context ctx;
    if (!kodex_win_init_user_context(&ctx, detail_out, detail_cap)) {
        HeapFree(GetProcessHeap(), 0, src_parent);
        HeapFree(GetProcessHeap(), 0, dst_parent);
        HeapFree(GetProcessHeap(), 0, src_norm);
        HeapFree(GetProcessHeap(), 0, dst_norm);
        return KODEX_WIN_REPLACE_FAILED;
    }
    ULONGLONG dir_vol = 0;
    int parent_ok = kodex_win_verify_parent_dir_ready(src_parent, &ctx, &dir_vol, detail_out, detail_cap);
    HeapFree(GetProcessHeap(), 0, src_parent);
    HeapFree(GetProcessHeap(), 0, dst_parent);
    if (!parent_ok) {
        kodex_win_free_user_context(&ctx);
        HeapFree(GetProcessHeap(), 0, src_norm);
        HeapFree(GetProcessHeap(), 0, dst_norm);
        return KODEX_WIN_REPLACE_FAILED;
    }

    WCHAR *src_api = kodex_win_to_api_path(src_norm);
    WCHAR *dst_api = kodex_win_to_api_path(dst_norm);
    HeapFree(GetProcessHeap(), 0, src_norm);
    HeapFree(GetProcessHeap(), 0, dst_norm);
    if (src_api == NULL || dst_api == NULL) {
        if (src_api) HeapFree(GetProcessHeap(), 0, src_api);
        if (dst_api) HeapFree(GetProcessHeap(), 0, dst_api);
        kodex_win_free_user_context(&ctx);
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory preparing replace paths.");
        return KODEX_WIN_REPLACE_FAILED;
    }

    /* Probe target (if present): reject directory/reparse/cross-volume; record ownership before closing probe handle. */
    int target_exists = 0;
    int target_owned = 0;
    HANDLE h_probe = CreateFileW(
        dst_api,
        FILE_READ_ATTRIBUTES | READ_CONTROL,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
        NULL
    );
    if (h_probe != INVALID_HANDLE_VALUE) {
        target_exists = 1;
        BY_HANDLE_FILE_INFORMATION dst_bhfi;
        ULONGLONG dst_vol = 0;
        if (GetFileType(h_probe) != FILE_TYPE_DISK ||
            !GetFileInformationByHandle(h_probe, &dst_bhfi) ||
            (dst_bhfi.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) != 0 ||
            !kodex_win_format_file_id_info(h_probe, NULL, 0, NULL, 0, &dst_vol) ||
            dst_vol != dir_vol) {
            CloseHandle(h_probe);
            HeapFree(GetProcessHeap(), 0, src_api);
            HeapFree(GetProcessHeap(), 0, dst_api);
            kodex_win_free_user_context(&ctx);
            kodex_win_set_detail(detail_out, detail_cap, "Target path is a directory, reparse point, or on a different volume.");
            return KODEX_WIN_REPLACE_FAILED;
        }
        char probe_acl_detail[128];
        probe_acl_detail[0] = '\0';
        target_owned = (kodex_win_verify_handle_security(
            h_probe, &ctx, KODEX_WIN_ACL_REGULAR_FILE, 0, NULL, probe_acl_detail, sizeof(probe_acl_detail)
        ) == 0);
        CloseHandle(h_probe);
        if (!target_owned) {
            HeapFree(GetProcessHeap(), 0, src_api);
            HeapFree(GetProcessHeap(), 0, dst_api);
            kodex_win_free_user_context(&ctx);
            kodex_win_set_detail(detail_out, detail_cap, probe_acl_detail[0] ? probe_acl_detail : "Target file failed ownership/ACL check.");
            return KODEX_WIN_REPLACE_FAILED;
        }
    } else {
        DWORD probe_err = GetLastError();
        if (probe_err != ERROR_FILE_NOT_FOUND && probe_err != ERROR_PATH_NOT_FOUND) {
            HeapFree(GetProcessHeap(), 0, src_api);
            HeapFree(GetProcessHeap(), 0, dst_api);
            kodex_win_free_user_context(&ctx);
            if (probe_err == ERROR_SHARING_VIOLATION || probe_err == ERROR_LOCK_VIOLATION || probe_err == ERROR_DELETE_PENDING) {
                kodex_win_set_detail_err(detail_out, detail_cap, "Target file is transiently occupied", probe_err);
                return KODEX_WIN_REPLACE_BUSY;
            }
            kodex_win_set_detail_err(detail_out, detail_cap, "Failed probing target before replace", probe_err);
            return KODEX_WIN_REPLACE_FAILED;
        }
    }

    HANDLE h_src = CreateFileW(
        src_api,
        DELETE | FILE_READ_ATTRIBUTES | READ_CONTROL | SYNCHRONIZE,
        FILE_SHARE_READ | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_FLAG_OPEN_REPARSE_POINT | FILE_ATTRIBUTE_NORMAL,
        NULL
    );
    DWORD src_err = GetLastError();
    HeapFree(GetProcessHeap(), 0, src_api);
    if (h_src == INVALID_HANDLE_VALUE) {
        HeapFree(GetProcessHeap(), 0, dst_api);
        kodex_win_free_user_context(&ctx);
        if (src_err == ERROR_SHARING_VIOLATION || src_err == ERROR_LOCK_VIOLATION || src_err == ERROR_DELETE_PENDING) {
            kodex_win_set_detail_err(detail_out, detail_cap, "Source staging file is transiently occupied", src_err);
            return KODEX_WIN_REPLACE_BUSY;
        }
        kodex_win_set_detail_err(detail_out, detail_cap, "Failed opening source staging file for FileRenameInfoEx", src_err);
        return KODEX_WIN_REPLACE_FAILED;
    }

    BY_HANDLE_FILE_INFORMATION src_bhfi;
    ULONGLONG src_vol = 0;
    int src_ok = GetFileType(h_src) == FILE_TYPE_DISK &&
                 GetFileInformationByHandle(h_src, &src_bhfi) &&
                 (src_bhfi.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) == 0 &&
                 kodex_win_format_file_id_info(h_src, NULL, 0, NULL, 0, &src_vol) &&
                 src_vol == dir_vol &&
                 kodex_win_verify_handle_security(h_src, &ctx, KODEX_WIN_ACL_REGULAR_FILE, 0, NULL, detail_out, detail_cap) == 0;
    kodex_win_free_user_context(&ctx);
    if (!src_ok) {
        CloseHandle(h_src);
        HeapFree(GetProcessHeap(), 0, dst_api);
        if (detail_out && detail_out[0] == '\0') {
            kodex_win_set_detail(detail_out, detail_cap, "Source staging file failed regular/same-volume/ACL check.");
        }
        return KODEX_WIN_REPLACE_FAILED;
    }

    size_t dst_chars = wcslen(dst_api);
    DWORD name_bytes = (DWORD)(dst_chars * sizeof(WCHAR));
    size_t alloc_size = sizeof(kodex_win_file_rename_info_ex) + (size_t)name_bytes;
    kodex_win_file_rename_info_ex *rename_info =
        (kodex_win_file_rename_info_ex *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, alloc_size);
    if (rename_info == NULL) {
        CloseHandle(h_src);
        HeapFree(GetProcessHeap(), 0, dst_api);
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory allocating FileRenameInfoEx buffer.");
        return KODEX_WIN_REPLACE_FAILED;
    }

    rename_info->Flags = KODEX_WIN_FILE_RENAME_FLAG_REPLACE_IF_EXISTS | KODEX_WIN_FILE_RENAME_FLAG_POSIX_SEMANTICS;
    rename_info->RootDirectory = NULL;
    rename_info->FileNameLength = name_bytes;
    memcpy(rename_info->FileName, dst_api, (size_t)name_bytes + sizeof(WCHAR));
    HeapFree(GetProcessHeap(), 0, dst_api);

    BOOL renamed = SetFileInformationByHandle(
        h_src,
        KODEX_WIN_FILE_INFO_RENAME_EX,
        rename_info,
        (DWORD)alloc_size
    );
    DWORD rename_err = GetLastError();
    HeapFree(GetProcessHeap(), 0, rename_info);
    CloseHandle(h_src);

    if (renamed) {
        return KODEX_WIN_REPLACE_OK;
    }
    if (rename_err == ERROR_SHARING_VIOLATION ||
        rename_err == ERROR_LOCK_VIOLATION ||
        rename_err == ERROR_DELETE_PENDING ||
        (rename_err == ERROR_ACCESS_DENIED && target_exists && target_owned)) {
        kodex_win_set_detail_err(detail_out, detail_cap, "Atomic replace encountered transient sharing/occupation conflict", rename_err);
        return KODEX_WIN_REPLACE_BUSY;
    }
    kodex_win_set_detail_err(detail_out, detail_cap, "SetFileInformationByHandle(FileRenameInfoEx) failed", rename_err);
    return KODEX_WIN_REPLACE_FAILED;
}

/* ---- Delete owned regular file without following reparse points (Busy on mapped hardlinks) ---- */

static inline int kodex_win_delete_owned_file_impl(const char *path_utf8, char *detail_out, int detail_cap) {
    kodex_win_set_detail(detail_out, detail_cap, "");
    WCHAR *norm = kodex_win_normalize_local_path(path_utf8, NULL, detail_out, detail_cap);
    if (norm == NULL) return KODEX_WIN_DELETE_FAILED;
    WCHAR *api = kodex_win_to_api_path(norm);
    HeapFree(GetProcessHeap(), 0, norm);
    if (api == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory preparing delete path.");
        return KODEX_WIN_DELETE_FAILED;
    }

    kodex_win_user_context ctx;
    if (!kodex_win_init_user_context(&ctx, detail_out, detail_cap)) {
        HeapFree(GetProcessHeap(), 0, api);
        return KODEX_WIN_DELETE_FAILED;
    }

    HANDLE h = CreateFileW(
        api,
        DELETE | FILE_READ_ATTRIBUTES | READ_CONTROL,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
        NULL
    );
    DWORD open_err = GetLastError();
    if (h == INVALID_HANDLE_VALUE) {
        if (open_err == ERROR_FILE_NOT_FOUND || open_err == ERROR_PATH_NOT_FOUND) {
            HeapFree(GetProcessHeap(), 0, api);
            kodex_win_free_user_context(&ctx);
            return KODEX_WIN_DELETE_ALREADY_ABSENT;
        }
        if (open_err == ERROR_SHARING_VIOLATION || open_err == ERROR_LOCK_VIOLATION || open_err == ERROR_DELETE_PENDING) {
            HeapFree(GetProcessHeap(), 0, api);
            kodex_win_free_user_context(&ctx);
            kodex_win_set_detail_err(detail_out, detail_cap, "Owned file is currently occupied", open_err);
            return KODEX_WIN_DELETE_BUSY;
        }
        if (open_err == ERROR_ACCESS_DENIED) {
            /* Distinguish actively mapped user-owned backup hardlink (Busy) from foreign/unowned file (Failed). */
            HANDLE h_probe = CreateFileW(
                api,
                FILE_READ_ATTRIBUTES | READ_CONTROL,
                FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                NULL,
                OPEN_EXISTING,
                FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
                NULL
            );
            HeapFree(GetProcessHeap(), 0, api);
            if (h_probe != INVALID_HANDLE_VALUE) {
                BY_HANDLE_FILE_INFORMATION pbhfi;
                int owned_reg = GetFileType(h_probe) == FILE_TYPE_DISK &&
                                GetFileInformationByHandle(h_probe, &pbhfi) &&
                                (pbhfi.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) == 0 &&
                                kodex_win_verify_handle_security(h_probe, &ctx, KODEX_WIN_ACL_REGULAR_FILE, 0, NULL, NULL, 0) == 0;
                CloseHandle(h_probe);
                kodex_win_free_user_context(&ctx);
                if (owned_reg) {
                    kodex_win_set_detail_err(detail_out, detail_cap, "Owned file is mapped or occupied (deferring deletion)", open_err);
                    return KODEX_WIN_DELETE_BUSY;
                }
                kodex_win_set_detail_err(detail_out, detail_cap, "Access denied deleting non-owned or unsafe file", open_err);
                return KODEX_WIN_DELETE_FAILED;
            }
            kodex_win_free_user_context(&ctx);
            kodex_win_set_detail_err(detail_out, detail_cap, "Access denied opening file for deletion", open_err);
            return KODEX_WIN_DELETE_FAILED;
        }
        HeapFree(GetProcessHeap(), 0, api);
        kodex_win_free_user_context(&ctx);
        kodex_win_set_detail_err(detail_out, detail_cap, "Failed opening file for deletion", open_err);
        return KODEX_WIN_DELETE_FAILED;
    }
    HeapFree(GetProcessHeap(), 0, api);

    BY_HANDLE_FILE_INFORMATION bhfi;
    if (GetFileType(h) != FILE_TYPE_DISK ||
        !GetFileInformationByHandle(h, &bhfi) ||
        (bhfi.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) != 0) {
        CloseHandle(h);
        kodex_win_free_user_context(&ctx);
        kodex_win_set_detail(detail_out, detail_cap, "Refusing to delete directory, non-disk object, or reparse point.");
        return KODEX_WIN_DELETE_FAILED;
    }

    PSID owner_sid = NULL;
    PSECURITY_DESCRIPTOR sd = NULL;
    DWORD sec_err = GetSecurityInfo(h, SE_FILE_OBJECT, OWNER_SECURITY_INFORMATION, &owner_sid, NULL, NULL, NULL, &sd);
    int is_owner = (sec_err == ERROR_SUCCESS && owner_sid != NULL && IsValidSid(owner_sid) && EqualSid(owner_sid, ctx.user_sid));
    if (sd != NULL) LocalFree(sd);
    kodex_win_free_user_context(&ctx);
    if (!is_owner) {
        CloseHandle(h);
        kodex_win_set_detail(detail_out, detail_cap, "Refusing to delete file not owned by the current user.");
        return KODEX_WIN_DELETE_FAILED;
    }

    kodex_win_file_disposition_info_ex disp;
    disp.Flags = KODEX_WIN_FILE_DISPOSITION_FLAG_DELETE | KODEX_WIN_FILE_DISPOSITION_FLAG_POSIX_SEMANTICS;
    BOOL deleted = SetFileInformationByHandle(h, KODEX_WIN_FILE_INFO_DISPOSITION_EX, &disp, sizeof(disp));
    DWORD del_err = GetLastError();
    CloseHandle(h);

    if (deleted) {
        return KODEX_WIN_DELETE_DELETED;
    }
    if (del_err == ERROR_ACCESS_DENIED ||
        del_err == ERROR_SHARING_VIOLATION ||
        del_err == ERROR_LOCK_VIOLATION ||
        del_err == ERROR_DELETE_PENDING) {
        kodex_win_set_detail_err(detail_out, detail_cap, "Owned file is in use (deferred cleanup)", del_err);
        return KODEX_WIN_DELETE_BUSY;
    }
    kodex_win_set_detail_err(detail_out, detail_cap, "SetFileInformationByHandle(FileDispositionInfoEx) failed", del_err);
    return KODEX_WIN_DELETE_FAILED;
}

/* ---- Direct child directory enumeration ---- */

static inline long long kodex_win_dir_open_impl(const char *dir_utf8, char *detail_out, int detail_cap) {
    kodex_win_set_detail(detail_out, detail_cap, "");
    WCHAR *norm = kodex_win_normalize_local_path(dir_utf8, NULL, detail_out, detail_cap);
    if (norm == NULL) return 0;
    WCHAR *api = kodex_win_to_api_path(norm);
    if (api == NULL) {
        HeapFree(GetProcessHeap(), 0, norm);
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory preparing directory path.");
        return 0;
    }

    HANDLE h_dir = CreateFileW(
        api,
        FILE_READ_ATTRIBUTES | FILE_LIST_DIRECTORY,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
        NULL
    );
    DWORD open_err = GetLastError();
    if (h_dir == INVALID_HANDLE_VALUE) {
        HeapFree(GetProcessHeap(), 0, api);
        HeapFree(GetProcessHeap(), 0, norm);
        kodex_win_set_detail_err(detail_out, detail_cap, "Failed opening directory for listing", open_err);
        return 0;
    }
    BY_HANDLE_FILE_INFORMATION bhfi;
    int dir_ok = GetFileType(h_dir) == FILE_TYPE_DISK &&
                 GetFileInformationByHandle(h_dir, &bhfi) &&
                 (bhfi.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0 &&
                 (bhfi.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) == 0;
    CloseHandle(h_dir);
    HeapFree(GetProcessHeap(), 0, api);
    if (!dir_ok) {
        HeapFree(GetProcessHeap(), 0, norm);
        kodex_win_set_detail(detail_out, detail_cap, "Target for directory listing is not a non-reparse disk directory.");
        return 0;
    }

    size_t nlen = wcslen(norm);
    int need_sep = (nlen > 0 && norm[nlen - 1] != L'\\');
    WCHAR *pattern_raw = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, (nlen + (need_sep ? 1U : 0U) + 2U) * sizeof(WCHAR));
    if (pattern_raw == NULL) {
        HeapFree(GetProcessHeap(), 0, norm);
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory building directory search pattern.");
        return 0;
    }
    memcpy(pattern_raw, norm, nlen * sizeof(WCHAR));
    size_t pos = nlen;
    if (need_sep) pattern_raw[pos++] = L'\\';
    pattern_raw[pos++] = L'*';
    pattern_raw[pos] = L'\0';
    HeapFree(GetProcessHeap(), 0, norm);

    WCHAR *pattern_api = kodex_win_to_api_path(pattern_raw);
    HeapFree(GetProcessHeap(), 0, pattern_raw);
    if (pattern_api == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory preparing extended directory search pattern.");
        return 0;
    }

    kodex_win_dir_iter *iter = (kodex_win_dir_iter *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(kodex_win_dir_iter));
    if (iter == NULL) {
        HeapFree(GetProcessHeap(), 0, pattern_api);
        kodex_win_set_detail(detail_out, detail_cap, "Out of memory allocating directory iterator.");
        return 0;
    }
    iter->find_handle = FindFirstFileW(pattern_api, &iter->data);
    DWORD find_err = GetLastError();
    HeapFree(GetProcessHeap(), 0, pattern_api);
    if (iter->find_handle == INVALID_HANDLE_VALUE) {
        HeapFree(GetProcessHeap(), 0, iter);
        kodex_win_set_detail_err(detail_out, detail_cap, "FindFirstFileW failed", find_err);
        return 0;
    }
    iter->has_current = 1;
    return (long long)(intptr_t)iter;
}

static inline int kodex_win_dir_next_impl(long long iter_handle, char *name_out, int name_cap, char *detail_out, int detail_cap) {
    if (name_out && name_cap > 0) name_out[0] = '\0';
    kodex_win_set_detail(detail_out, detail_cap, "");
    if (iter_handle == 0) return -1;
    kodex_win_dir_iter *iter = (kodex_win_dir_iter *)(intptr_t)iter_handle;
    for (;;) {
        if (!iter->has_current) {
            if (!FindNextFileW(iter->find_handle, &iter->data)) {
                DWORD err = GetLastError();
                if (err == ERROR_NO_MORE_FILES) return 0;
                kodex_win_set_detail_err(detail_out, detail_cap, "FindNextFileW failed", err);
                return -1;
            }
            iter->has_current = 1;
        }
        iter->has_current = 0;
        const WCHAR *fname = iter->data.cFileName;
        if ((fname[0] == L'.' && fname[1] == L'\0') ||
            (fname[0] == L'.' && fname[1] == L'.' && fname[2] == L'\0')) {
            continue;
        }
        if (!kodex_win_wide_to_utf8_buf(fname, name_out, name_cap)) {
            kodex_win_set_detail(detail_out, detail_cap, "Directory entry filename could not be encoded as UTF-8.");
            return -1;
        }
        return 1;
    }
}

static inline void kodex_win_dir_close_impl(long long iter_handle) {
    if (iter_handle == 0) return;
    kodex_win_dir_iter *iter = (kodex_win_dir_iter *)(intptr_t)iter_handle;
    if (iter->find_handle != NULL && iter->find_handle != INVALID_HANDLE_VALUE) {
        FindClose(iter->find_handle);
    }
    HeapFree(GetProcessHeap(), 0, iter);
}

static inline int kodex_win_normalize_lock_key_impl(const char *path_utf8, char *out_buf, int out_cap) {
    if (out_buf == NULL || out_cap <= 0) return 0;
    out_buf[0] = '\0';
    WCHAR *norm = kodex_win_normalize_local_path(path_utf8, NULL, NULL, 0);
    if (norm == NULL) return 0;
    for (size_t i = 0; norm[i] != L'\0'; i++) {
        norm[i] = kodex_win_ascii_lower(norm[i]);
    }
    int ok = kodex_win_wide_to_utf8_buf(norm, out_buf, out_cap);
    HeapFree(GetProcessHeap(), 0, norm);
    return ok;
}

/* ---- Verified same-running-image self-copy primitives (#11315:513) ---- */

#define KODEX_WIN_SELF_MAX_BINARY_BYTES (256ULL * 1024ULL * 1024ULL)
#define KODEX_WIN_SELF_MAX_HEADER_BYTES (256U * 1024U)

static inline int kodex_win_format_self_file_id(
    HANDLE h,
    const BY_HANDLE_FILE_INFORMATION *bhfi,
    char *volume_id_out,
    int volume_id_cap,
    char *file_id_out,
    int file_id_cap
) {
    if (kodex_win_format_file_id_info(h, volume_id_out, volume_id_cap, file_id_out, file_id_cap, NULL)) {
        return 1;
    }
    DWORD err = GetLastError();
    if (err != ERROR_INVALID_FUNCTION && err != ERROR_NOT_SUPPORTED) {
        return 0;
    }
    if (bhfi == NULL) return 0;
    if (volume_id_out != NULL && volume_id_cap > 0) {
        int n = snprintf(
            volume_id_out,
            (size_t)volume_id_cap,
            "bhfi:%08lx",
            (unsigned long)bhfi->dwVolumeSerialNumber
        );
        if (n <= 0 || n >= volume_id_cap) return 0;
    }
    if (file_id_out != NULL && file_id_cap > 0) {
        int n = snprintf(
            file_id_out,
            (size_t)file_id_cap,
            "%08lx%08lx",
            (unsigned long)bhfi->nFileIndexHigh,
            (unsigned long)bhfi->nFileIndexLow
        );
        if (n <= 0 || n >= file_id_cap) return 0;
    }
    return 1;
}

static inline uint64_t kodex_win_bhfi_size(const BY_HANDLE_FILE_INFORMATION *bhfi) {
    return ((uint64_t)bhfi->nFileSizeHigh << 32) | (uint64_t)bhfi->nFileSizeLow;
}

static inline uint64_t kodex_win_bhfi_mtime_raw(const BY_HANDLE_FILE_INFORMATION *bhfi) {
    return ((uint64_t)bhfi->ftLastWriteTime.dwHighDateTime << 32) |
           (uint64_t)bhfi->ftLastWriteTime.dwLowDateTime;
}

/* Reads validated in-memory PE32+ SizeOfHeaders directly from GetModuleHandleW(NULL). */
static inline int kodex_win_read_in_memory_pe_header_size(
    uint32_t *size_of_headers_out,
    char *detail_out,
    int detail_cap
) {
    HMODULE module = GetModuleHandleW(NULL);
    if (module == NULL) {
        kodex_win_set_detail_err(detail_out, detail_cap, "GetModuleHandleW(NULL) failed", GetLastError());
        return 0;
    }
    const uint8_t *base = (const uint8_t *)(const void *)module;
    const IMAGE_DOS_HEADER *dos = (const IMAGE_DOS_HEADER *)(const void *)base;
    if (dos->e_magic != IMAGE_DOS_SIGNATURE || dos->e_lfanew < (LONG)sizeof(IMAGE_DOS_HEADER) || dos->e_lfanew > 0x100000L) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image DOS header is invalid.");
        return 0;
    }
    uint32_t pe_off = (uint32_t)dos->e_lfanew;
    const IMAGE_NT_HEADERS64 *nt = (const IMAGE_NT_HEADERS64 *)(const void *)(base + pe_off);
    if (nt->Signature != IMAGE_NT_SIGNATURE ||
        nt->FileHeader.Machine != IMAGE_FILE_MACHINE_AMD64 ||
        nt->OptionalHeader.Magic != IMAGE_NT_OPTIONAL_HDR64_MAGIC ||
        (nt->FileHeader.Characteristics & IMAGE_FILE_EXECUTABLE_IMAGE) == 0 ||
        (nt->FileHeader.Characteristics & IMAGE_FILE_DLL) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image is not a PE32+ AMD64 executable.");
        return 0;
    }
    uint32_t size_of_image = nt->OptionalHeader.SizeOfImage;
    uint32_t size_of_headers = nt->OptionalHeader.SizeOfHeaders;
    uint16_t num_sections = nt->FileHeader.NumberOfSections;
    uint16_t opt_size = nt->FileHeader.SizeOfOptionalHeader;
    if (num_sections == 0 || num_sections > 256 || opt_size < 112 ||
        size_of_headers == 0 || size_of_headers > size_of_image ||
        size_of_headers > KODEX_WIN_SELF_MAX_HEADER_BYTES) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image PE header bounds are invalid.");
        return 0;
    }
    uint64_t sections_off = (uint64_t)pe_off + 4ULL + (uint64_t)sizeof(IMAGE_FILE_HEADER) + (uint64_t)opt_size;
    uint64_t sections_end = sections_off + (uint64_t)num_sections * (uint64_t)sizeof(IMAGE_SECTION_HEADER);
    if (sections_end > (uint64_t)size_of_headers) {
        kodex_win_set_detail(detail_out, detail_cap, "Running image section table exceeds SizeOfHeaders.");
        return 0;
    }
    *size_of_headers_out = size_of_headers;
    return 1;
}

/* Compares ASLR-invariant PE32+ header fields and the complete section table between disk_hdr and GetModuleHandleW(NULL). */
static inline int kodex_win_verify_disk_pe_matches_running_image(
    const uint8_t *disk_hdr,
    uint32_t disk_hdr_len,
    char *detail_out,
    int detail_cap
) {
    HMODULE module = GetModuleHandleW(NULL);
    if (module == NULL || disk_hdr == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Running module handle or disk header buffer is null.");
        return 0;
    }
    const uint8_t *mem_base = (const uint8_t *)(const void *)module;
    const IMAGE_DOS_HEADER *mem_dos = (const IMAGE_DOS_HEADER *)(const void *)mem_base;
    if (disk_hdr_len < sizeof(IMAGE_DOS_HEADER)) {
        kodex_win_set_detail(detail_out, detail_cap, "Disk executable header is truncated.");
        return 0;
    }
    const IMAGE_DOS_HEADER *disk_dos = (const IMAGE_DOS_HEADER *)(const void *)disk_hdr;
    if (disk_dos->e_magic != IMAGE_DOS_SIGNATURE || disk_dos->e_lfanew != mem_dos->e_lfanew) {
        kodex_win_set_detail(detail_out, detail_cap, "Disk executable DOS header does not match running image.");
        return 0;
    }
    uint32_t pe_off = (uint32_t)mem_dos->e_lfanew;
    const IMAGE_NT_HEADERS64 *mem_nt = (const IMAGE_NT_HEADERS64 *)(const void *)(mem_base + pe_off);
    if (disk_hdr_len != mem_nt->OptionalHeader.SizeOfHeaders) {
        kodex_win_set_detail(detail_out, detail_cap, "Disk executable SizeOfHeaders length mismatch.");
        return 0;
    }
    if ((uint64_t)pe_off + (uint64_t)sizeof(IMAGE_NT_HEADERS64) > (uint64_t)disk_hdr_len) {
        kodex_win_set_detail(detail_out, detail_cap, "Disk executable NT header exceeds SizeOfHeaders.");
        return 0;
    }
    const IMAGE_NT_HEADERS64 *disk_nt = (const IMAGE_NT_HEADERS64 *)(const void *)(disk_hdr + pe_off);
    if (disk_nt->Signature != mem_nt->Signature ||
        disk_nt->FileHeader.Machine != mem_nt->FileHeader.Machine ||
        disk_nt->FileHeader.NumberOfSections != mem_nt->FileHeader.NumberOfSections ||
        disk_nt->FileHeader.SizeOfOptionalHeader != mem_nt->FileHeader.SizeOfOptionalHeader ||
        disk_nt->FileHeader.Characteristics != mem_nt->FileHeader.Characteristics ||
        disk_nt->OptionalHeader.Magic != mem_nt->OptionalHeader.Magic ||
        disk_nt->OptionalHeader.AddressOfEntryPoint != mem_nt->OptionalHeader.AddressOfEntryPoint ||
        disk_nt->OptionalHeader.SizeOfCode != mem_nt->OptionalHeader.SizeOfCode ||
        disk_nt->OptionalHeader.SizeOfInitializedData != mem_nt->OptionalHeader.SizeOfInitializedData ||
        disk_nt->OptionalHeader.SizeOfImage != mem_nt->OptionalHeader.SizeOfImage ||
        disk_nt->OptionalHeader.SizeOfHeaders != mem_nt->OptionalHeader.SizeOfHeaders ||
        disk_nt->OptionalHeader.Subsystem != mem_nt->OptionalHeader.Subsystem ||
        disk_nt->OptionalHeader.CheckSum != mem_nt->OptionalHeader.CheckSum ||
        disk_nt->OptionalHeader.NumberOfRvaAndSizes != mem_nt->OptionalHeader.NumberOfRvaAndSizes) {
        kodex_win_set_detail(detail_out, detail_cap, "Disk executable PE32+ headers do not match running image.");
        return 0;
    }

    uint64_t sections_off = (uint64_t)pe_off + 4ULL + (uint64_t)sizeof(IMAGE_FILE_HEADER) +
                            (uint64_t)mem_nt->FileHeader.SizeOfOptionalHeader;
    uint64_t sections_bytes = (uint64_t)mem_nt->FileHeader.NumberOfSections * (uint64_t)sizeof(IMAGE_SECTION_HEADER);
    if (sections_off + sections_bytes > (uint64_t)disk_hdr_len) {
        kodex_win_set_detail(detail_out, detail_cap, "Disk executable section table exceeds SizeOfHeaders.");
        return 0;
    }
    if (memcmp(disk_hdr + sections_off, mem_base + sections_off, (size_t)sections_bytes) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Disk executable section table does not match running image.");
        return 0;
    }
    return 1;
}

static inline WCHAR *kodex_win_query_kernel_self_dos_path(char *detail_out, int detail_cap) {
    DWORD cap = 512;
    while (cap <= KODEX_WIN_MAX_PATH_CHARS) {
        WCHAR *buf = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, ((size_t)cap + 2U) * sizeof(WCHAR));
        if (buf == NULL) {
            kodex_win_set_detail(detail_out, detail_cap, "Out of memory querying process image name.");
            return NULL;
        }
        DWORD len = cap;
        if (!QueryFullProcessImageNameW(GetCurrentProcess(), 0, buf, &len)) {
            DWORD err = GetLastError();
            HeapFree(GetProcessHeap(), 0, buf);
            if (err == ERROR_INSUFFICIENT_BUFFER && cap < KODEX_WIN_MAX_PATH_CHARS) {
                cap = cap <= (KODEX_WIN_MAX_PATH_CHARS / 2U) ? (cap * 2U) : KODEX_WIN_MAX_PATH_CHARS;
                continue;
            }
            kodex_win_set_detail_err(detail_out, detail_cap, "QueryFullProcessImageNameW failed", err);
            return NULL;
        }
        if (len == 0 || len >= cap) {
            HeapFree(GetProcessHeap(), 0, buf);
            kodex_win_set_detail(detail_out, detail_cap, "QueryFullProcessImageNameW returned empty path.");
            return NULL;
        }
        buf[len] = L'\0';
        for (DWORD i = 0; i < len; i++) {
            if (buf[i] == L'/') buf[i] = L'\\';
        }
        if (len >= 8 && _wcsnicmp(buf, L"\\\\?\\UNC\\", 8) == 0) {
            HeapFree(GetProcessHeap(), 0, buf);
            kodex_win_set_detail(detail_out, detail_cap, "Running executable resides on a UNC path.");
            return NULL;
        }
        if (len >= 7 && wcsncmp(buf, L"\\\\?\\", 4) == 0 &&
            kodex_win_is_ascii_alpha(buf[4]) && buf[5] == L':' && buf[6] == L'\\') {
            size_t out_len = (size_t)len - 4U;
            memmove(buf, buf + 4, (out_len + 1U) * sizeof(WCHAR));
            len = (DWORD)out_len;
        }
        if (len <= 3 || !kodex_win_is_ascii_alpha(buf[0]) || buf[1] != L':' || buf[2] != L'\\') {
            HeapFree(GetProcessHeap(), 0, buf);
            kodex_win_set_detail(detail_out, detail_cap, "Running executable path is not a local drive path.");
            return NULL;
        }
        buf[0] = kodex_win_ascii_upper(buf[0]);
        /* Reject any '..' or empty interior segments. */
        size_t pos = 3;
        while (pos < (size_t)len) {
            size_t start = pos;
            while (pos < (size_t)len && buf[pos] != L'\\') pos++;
            size_t seg_len = pos - start;
            if (seg_len == 0 || (seg_len == 1 && buf[start] == L'.') ||
                (seg_len == 2 && buf[start] == L'.' && buf[start + 1] == L'.')) {
                HeapFree(GetProcessHeap(), 0, buf);
                kodex_win_set_detail(detail_out, detail_cap, "Running executable path contains invalid segment.");
                return NULL;
            }
            if (pos < (size_t)len) pos++;
        }
        return buf;
    }
    kodex_win_set_detail(detail_out, detail_cap, "Running executable path exceeded maximum length.");
    return NULL;
}

/* Walks every existing ancestor from drive root to parent_dir without following reparse points,
 * returning an open handle to parent_dir alongside its canonical DOS path and file info. */
static inline HANDLE kodex_win_open_self_parent_no_reparse(
    const WCHAR *parent_dir,
    WCHAR **canonical_parent_out,
    BY_HANDLE_FILE_INFORMATION *parent_bhfi_out,
    char *detail_out,
    int detail_cap
) {
    *canonical_parent_out = NULL;
    ZeroMemory(parent_bhfi_out, sizeof(*parent_bhfi_out));
    if (parent_dir == NULL || !kodex_win_is_ascii_alpha(parent_dir[0]) || parent_dir[1] != L':' || parent_dir[2] != L'\\') {
        kodex_win_set_detail(detail_out, detail_cap, "Running executable parent directory is invalid.");
        return INVALID_HANDLE_VALUE;
    }
    size_t plen = wcslen(parent_dir);
    HANDLE current_h = INVALID_HANDLE_VALUE;
    BY_HANDLE_FILE_INFORMATION current_bhfi;
    ZeroMemory(&current_bhfi, sizeof(current_bhfi));

    size_t cut = 3;
    while (1) {
        WCHAR *prefix = (WCHAR *)HeapAlloc(GetProcessHeap(), 0, (cut + 1U) * sizeof(WCHAR));
        if (prefix == NULL) {
            if (current_h != INVALID_HANDLE_VALUE) CloseHandle(current_h);
            kodex_win_set_detail(detail_out, detail_cap, "Out of memory walking running executable parent chain.");
            return INVALID_HANDLE_VALUE;
        }
        memcpy(prefix, parent_dir, cut * sizeof(WCHAR));
        prefix[cut] = L'\0';
        WCHAR *api = kodex_win_to_api_path(prefix);
        HeapFree(GetProcessHeap(), 0, prefix);
        if (api == NULL) {
            if (current_h != INVALID_HANDLE_VALUE) CloseHandle(current_h);
            kodex_win_set_detail(detail_out, detail_cap, "Failed building extended API path for parent directory.");
            return INVALID_HANDLE_VALUE;
        }
        HANDLE dh = CreateFileW(
            api,
            FILE_READ_ATTRIBUTES,
            FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
            NULL,
            OPEN_EXISTING,
            FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
            NULL
        );
        HeapFree(GetProcessHeap(), 0, api);
        if (dh == INVALID_HANDLE_VALUE) {
            DWORD err = GetLastError();
            if (current_h != INVALID_HANDLE_VALUE) CloseHandle(current_h);
            kodex_win_set_detail_err(detail_out, detail_cap, "Failed opening running executable parent directory", err);
            return INVALID_HANDLE_VALUE;
        }
        BY_HANDLE_FILE_INFORMATION bhfi;
        ZeroMemory(&bhfi, sizeof(bhfi));
        if (GetFileType(dh) != FILE_TYPE_DISK ||
            kodex_win_is_remote_handle(dh) ||
            !GetFileInformationByHandle(dh, &bhfi) ||
            (bhfi.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) == 0 ||
            (bhfi.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
            CloseHandle(dh);
            if (current_h != INVALID_HANDLE_VALUE) CloseHandle(current_h);
            kodex_win_set_detail(detail_out, detail_cap, "Running executable ancestor directory is remote, non-directory, or a reparse point.");
            return INVALID_HANDLE_VALUE;
        }
        if (current_h != INVALID_HANDLE_VALUE) CloseHandle(current_h);
        current_h = dh;
        current_bhfi = bhfi;

        if (cut >= plen) break;
        if (cut == 3 && parent_dir[3] == L'\0') break;
        size_t next = (cut == 3) ? 3U : (cut + 1U);
        while (next < plen && parent_dir[next] != L'\\') next++;
        cut = next;
    }

    int is_remote = 0;
    WCHAR *canonical = kodex_win_get_final_dos_path(current_h, &is_remote);
    if (canonical == NULL || is_remote) {
        if (canonical != NULL) HeapFree(GetProcessHeap(), 0, canonical);
        CloseHandle(current_h);
        kodex_win_set_detail(detail_out, detail_cap, "Failed resolving canonical local DOS path of running executable parent.");
        return INVALID_HANDLE_VALUE;
    }
    *canonical_parent_out = canonical;
    *parent_bhfi_out = current_bhfi;
    return current_h;
}

/*
 * Opens a read-only handle to the currently executing Windows PE32+ image without trusting
 * argv[0], PATH, symlinks, or mutable path aliases, and verifies that the opened handle matches
 * the live in-memory GetModuleHandleW(NULL) PE headers, section table, and embedded .kdxrel ID.
 * Returns 1 on success (caller owns *handle_out), or 0 on any mismatch/rejection/error.
 */
static inline int kodex_win_open_running_self_image_impl(
    long long *handle_out,
    long long *size_out,
    char *vol_id_out,
    int vol_id_cap,
    char *file_id_out,
    int file_id_cap,
    long long *mtime_raw_out,
    char *release_id_out,
    int release_id_cap,
    void *header_buf_out,
    int header_buf_cap,
    int *header_len_out,
    char *detail_out,
    int detail_cap
) {
    if (handle_out == NULL || size_out == NULL || mtime_raw_out == NULL ||
        vol_id_out == NULL || vol_id_cap < 32 ||
        file_id_out == NULL || file_id_cap < 33 ||
        release_id_out == NULL || release_id_cap < 128 ||
        header_buf_out == NULL || header_buf_cap <= 0 || header_len_out == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Invalid output buffers for Windows self-image open.");
        return 0;
    }
    *handle_out = 0;
    *size_out = 0;
    *mtime_raw_out = 0;
    *header_len_out = 0;
    vol_id_out[0] = '\0';
    file_id_out[0] = '\0';
    release_id_out[0] = '\0';

    /* Step 1: Establish authoritative in-memory .kdxrel release identity and PE header bounds. */
    char running_relid[KODEX_WIN_RELEASE_ID_SLOT_LEN + 1U];
    ZeroMemory(running_relid, sizeof(running_relid));
    if (!kodex_win_read_running_release_id_impl(running_relid, (int)sizeof(running_relid), detail_out, detail_cap)) {
        return 0;
    }
    uint32_t mem_header_len = 0;
    if (!kodex_win_read_in_memory_pe_header_size(&mem_header_len, detail_out, detail_cap)) {
        return 0;
    }
    if ((int)mem_header_len > header_buf_cap) {
        kodex_win_set_detail(detail_out, detail_cap, "Running executable PE headers exceed caller buffer.");
        return 0;
    }

    /* Step 2: Query kernel process image path (never argv[0] or PATH) and walk parent chain no-reparse. */
    WCHAR *kernel_path = kodex_win_query_kernel_self_dos_path(detail_out, detail_cap);
    if (kernel_path == NULL) return 0;

    WCHAR *parent_raw = NULL;
    const WCHAR *leaf_name = NULL;
    if (!kodex_win_extract_parent_and_name(kernel_path, &parent_raw, &leaf_name)) {
        HeapFree(GetProcessHeap(), 0, kernel_path);
        kodex_win_set_detail(detail_out, detail_cap, "Failed splitting running executable parent and filename.");
        return 0;
    }

    WCHAR *parent_canonical = NULL;
    BY_HANDLE_FILE_INFORMATION parent_bhfi;
    HANDLE parent_h = kodex_win_open_self_parent_no_reparse(
        parent_raw,
        &parent_canonical,
        &parent_bhfi,
        detail_out,
        detail_cap
    );
    HeapFree(GetProcessHeap(), 0, parent_raw);
    if (parent_h == INVALID_HANDLE_VALUE) {
        HeapFree(GetProcessHeap(), 0, kernel_path);
        return 0;
    }

    WCHAR *expected_file_path = kodex_win_join_child(parent_canonical, leaf_name);
    HeapFree(GetProcessHeap(), 0, kernel_path);
    if (expected_file_path == NULL) {
        HeapFree(GetProcessHeap(), 0, parent_canonical);
        CloseHandle(parent_h);
        kodex_win_set_detail(detail_out, detail_cap, "Failed joining canonical parent and running executable name.");
        return 0;
    }

    WCHAR *file_api = kodex_win_to_api_path(expected_file_path);
    HeapFree(GetProcessHeap(), 0, expected_file_path);
    if (file_api == NULL) {
        HeapFree(GetProcessHeap(), 0, parent_canonical);
        CloseHandle(parent_h);
        kodex_win_set_detail(detail_out, detail_cap, "Failed building extended API path for running executable.");
        return 0;
    }

    /* Step 3: Open leaf read-only without FILE_SHARE_WRITE and without following reparse points. */
    HANDLE file_h = CreateFileW(
        file_api,
        GENERIC_READ,
        FILE_SHARE_READ | FILE_SHARE_DELETE,
        NULL,
        OPEN_EXISTING,
        FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT,
        NULL
    );
    HeapFree(GetProcessHeap(), 0, file_api);
    if (file_h == INVALID_HANDLE_VALUE) {
        DWORD err = GetLastError();
        HeapFree(GetProcessHeap(), 0, parent_canonical);
        CloseHandle(parent_h);
        kodex_win_set_detail_err(detail_out, detail_cap, "Failed opening running executable read-only", err);
        return 0;
    }

    int ok = 0;
    WCHAR *file_canonical = NULL;
    WCHAR *file_parent = NULL;
    WCHAR *parent_now_canonical = NULL;

    /* Step 4: Verify handle is local regular file inside the verified canonical parent directory. */
    BY_HANDLE_FILE_INFORMATION before_bhfi;
    ZeroMemory(&before_bhfi, sizeof(before_bhfi));
    if (GetFileType(file_h) != FILE_TYPE_DISK ||
        kodex_win_is_remote_handle(file_h) ||
        !GetFileInformationByHandle(file_h, &before_bhfi) ||
        (before_bhfi.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) != 0 ||
        before_bhfi.dwVolumeSerialNumber != parent_bhfi.dwVolumeSerialNumber) {
        kodex_win_set_detail(detail_out, detail_cap, "Opened running executable is not a local regular file on the verified parent volume.");
        goto cleanup;
    }

    {
        int file_remote = 0;
        const WCHAR *file_leaf = NULL;
        file_canonical = kodex_win_get_final_dos_path(file_h, &file_remote);
        if (file_canonical == NULL || file_remote ||
            !kodex_win_extract_parent_and_name(file_canonical, &file_parent, &file_leaf) ||
            file_leaf == NULL || file_leaf[0] == L'\0' ||
            CompareStringOrdinal(file_parent, -1, parent_canonical, -1, TRUE) != CSTR_EQUAL) {
            kodex_win_set_detail(detail_out, detail_cap, "Opened running executable canonical path does not match verified parent directory.");
            goto cleanup;
        }
    }

    {
        BY_HANDLE_FILE_INFORMATION parent_now;
        int parent_now_remote = 0;
        ZeroMemory(&parent_now, sizeof(parent_now));
        parent_now_canonical = kodex_win_get_final_dos_path(parent_h, &parent_now_remote);
        if (parent_now_canonical == NULL || parent_now_remote ||
            !GetFileInformationByHandle(parent_h, &parent_now) ||
            (parent_now.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) == 0 ||
            (parent_now.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0 ||
            parent_now.dwVolumeSerialNumber != parent_bhfi.dwVolumeSerialNumber ||
            parent_now.nFileIndexHigh != parent_bhfi.nFileIndexHigh ||
            parent_now.nFileIndexLow != parent_bhfi.nFileIndexLow ||
            CompareStringOrdinal(parent_now_canonical, -1, parent_canonical, -1, TRUE) != CSTR_EQUAL) {
            kodex_win_set_detail(detail_out, detail_cap, "Running executable parent directory changed during verification.");
            goto cleanup;
        }
    }

    uint64_t file_size = kodex_win_bhfi_size(&before_bhfi);
    uint64_t before_mtime_raw = kodex_win_bhfi_mtime_raw(&before_bhfi);
    if (file_size < (uint64_t)mem_header_len || file_size > KODEX_WIN_SELF_MAX_BINARY_BYTES) {
        kodex_win_set_detail(detail_out, detail_cap, "Opened running executable size is outside valid bounds.");
        goto cleanup;
    }

    char before_vol[64];
    char before_fid[64];
    ZeroMemory(before_vol, sizeof(before_vol));
    ZeroMemory(before_fid, sizeof(before_fid));
    if (!kodex_win_format_self_file_id(file_h, &before_bhfi, before_vol, (int)sizeof(before_vol), before_fid, (int)sizeof(before_fid))) {
        kodex_win_set_detail(detail_out, detail_cap, "Failed reading file identity of running executable.");
        goto cleanup;
    }

    /* Step 5: Verify full PE32+ header & section table and embedded .kdxrel release ID on the open handle. */
    if (!kodex_win_read_exact_at(file_h, 0, header_buf_out, (DWORD)mem_header_len)) {
        kodex_win_set_detail(detail_out, detail_cap, "Failed reading PE32+ headers from running executable handle.");
        goto cleanup;
    }
    if (!kodex_win_verify_disk_pe_matches_running_image((const uint8_t *)header_buf_out, mem_header_len, detail_out, detail_cap)) {
        goto cleanup;
    }

    char disk_relid[KODEX_WIN_RELEASE_ID_SLOT_LEN + 1U];
    ZeroMemory(disk_relid, sizeof(disk_relid));
    int rewind_ok = 0;
    if (!kodex_win_read_pe_release_id_from_handle(file_h, file_size, disk_relid, (int)sizeof(disk_relid), &rewind_ok) || !rewind_ok) {
        kodex_win_set_detail(detail_out, detail_cap, "Opened handle lacks a valid .kdxrel release identity.");
        goto cleanup;
    }
    if (strcmp(disk_relid, running_relid) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Opened handle .kdxrel release identity does not match currently loaded running image.");
        goto cleanup;
    }

    /* Step 6: Re-stat open handle to confirm zero mutation across inspection. */
    BY_HANDLE_FILE_INFORMATION after_bhfi;
    char after_vol[64];
    char after_fid[64];
    ZeroMemory(&after_bhfi, sizeof(after_bhfi));
    ZeroMemory(after_vol, sizeof(after_vol));
    ZeroMemory(after_fid, sizeof(after_fid));
    if (!GetFileInformationByHandle(file_h, &after_bhfi) ||
        (after_bhfi.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) != 0 ||
        kodex_win_bhfi_size(&after_bhfi) != file_size ||
        kodex_win_bhfi_mtime_raw(&after_bhfi) != before_mtime_raw ||
        !kodex_win_format_self_file_id(file_h, &after_bhfi, after_vol, (int)sizeof(after_vol), after_fid, (int)sizeof(after_fid)) ||
        strcmp(after_vol, before_vol) != 0 ||
        strcmp(after_fid, before_fid) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Running executable handle metadata changed during verification.");
        goto cleanup;
    }

    if ((int)(strlen(before_vol) + 1U) > vol_id_cap ||
        (int)(strlen(before_fid) + 1U) > file_id_cap ||
        (int)(strlen(running_relid) + 1U) > release_id_cap) {
        kodex_win_set_detail(detail_out, detail_cap, "Output buffer too small for running executable metadata.");
        goto cleanup;
    }
    memcpy(vol_id_out, before_vol, strlen(before_vol) + 1U);
    memcpy(file_id_out, before_fid, strlen(before_fid) + 1U);
    memcpy(release_id_out, running_relid, strlen(running_relid) + 1U);
    *handle_out = (long long)(intptr_t)file_h;
    *size_out = (long long)file_size;
    *mtime_raw_out = (long long)before_mtime_raw;
    *header_len_out = (int)mem_header_len;
    ok = 1;

cleanup:
    if (parent_now_canonical != NULL) HeapFree(GetProcessHeap(), 0, parent_now_canonical);
    if (file_parent != NULL) HeapFree(GetProcessHeap(), 0, file_parent);
    if (file_canonical != NULL) HeapFree(GetProcessHeap(), 0, file_canonical);
    HeapFree(GetProcessHeap(), 0, parent_canonical);
    CloseHandle(parent_h);
    if (!ok) {
        CloseHandle(file_h);
    }
    return ok;
}

static inline int kodex_win_pread_handle_impl(
    long long handle,
    long long offset,
    void *buffer,
    int max_bytes,
    int *os_error_out
) {
    if (os_error_out) *os_error_out = 0;
    if (handle == 0 || handle == -1 || offset < 0 || buffer == NULL || max_bytes <= 0) {
        if (os_error_out) *os_error_out = ERROR_INVALID_PARAMETER;
        return -1;
    }
    HANDLE h = (HANDLE)(intptr_t)handle;
    LARGE_INTEGER pos;
    pos.QuadPart = (LONGLONG)offset;
    if (!SetFilePointerEx(h, pos, NULL, FILE_BEGIN)) {
        if (os_error_out) *os_error_out = (int)GetLastError();
        return -1;
    }
    DWORD got = 0;
    if (!ReadFile(h, buffer, (DWORD)max_bytes, &got, NULL)) {
        if (os_error_out) *os_error_out = (int)GetLastError();
        return -1;
    }
    return (int)got;
}

static inline int kodex_win_verify_running_self_eof_impl(
    long long handle,
    long long expected_size,
    const char *expected_vol_id,
    const char *expected_file_id,
    long long expected_mtime_raw,
    const char *expected_release_id,
    char *detail_out,
    int detail_cap
) {
    if (handle == 0 || handle == -1 || expected_size <= 0 ||
        expected_vol_id == NULL || expected_file_id == NULL || expected_release_id == NULL) {
        kodex_win_set_detail(detail_out, detail_cap, "Invalid parameters for running executable EOF verification.");
        return 0;
    }
    HANDLE h = (HANDLE)(intptr_t)handle;
    BY_HANDLE_FILE_INFORMATION bhfi;
    char cur_vol[64];
    char cur_fid[64];
    ZeroMemory(&bhfi, sizeof(bhfi));
    ZeroMemory(cur_vol, sizeof(cur_vol));
    ZeroMemory(cur_fid, sizeof(cur_fid));

    if (GetFileType(h) != FILE_TYPE_DISK ||
        kodex_win_is_remote_handle(h) ||
        !GetFileInformationByHandle(h, &bhfi) ||
        (bhfi.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) != 0 ||
        kodex_win_bhfi_size(&bhfi) != (uint64_t)expected_size ||
        kodex_win_bhfi_mtime_raw(&bhfi) != (uint64_t)expected_mtime_raw ||
        !kodex_win_format_self_file_id(h, &bhfi, cur_vol, (int)sizeof(cur_vol), cur_fid, (int)sizeof(cur_fid)) ||
        strcmp(cur_vol, expected_vol_id) != 0 ||
        strcmp(cur_fid, expected_file_id) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Running executable handle metadata changed before EOF.");
        return 0;
    }

    char live_relid[KODEX_WIN_RELEASE_ID_SLOT_LEN + 1U];
    char disk_relid[KODEX_WIN_RELEASE_ID_SLOT_LEN + 1U];
    ZeroMemory(live_relid, sizeof(live_relid));
    ZeroMemory(disk_relid, sizeof(disk_relid));
    if (!kodex_win_read_running_release_id_impl(live_relid, (int)sizeof(live_relid), detail_out, detail_cap) ||
        strcmp(live_relid, expected_release_id) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Live running image .kdxrel identity mismatch at EOF.");
        return 0;
    }
    int rewind_ok = 0;
    if (!kodex_win_read_pe_release_id_from_handle(h, (uint64_t)expected_size, disk_relid, (int)sizeof(disk_relid), &rewind_ok) ||
        !rewind_ok || strcmp(disk_relid, expected_release_id) != 0) {
        kodex_win_set_detail(detail_out, detail_cap, "Streamed handle .kdxrel identity mismatch at EOF.");
        return 0;
    }
    return 1;
}

#endif /* KODEX_INSTALL_WINDOWS_H */
