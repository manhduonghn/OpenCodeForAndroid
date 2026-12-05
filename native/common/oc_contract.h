/*
 * oc_contract.h - the one description of the native runtime contract.
 *
 * The bionic helpers of this app (liboc-exec.so, oc-launcher, liboc_ocrun.so,
 * liboc_rg.so and opencode-pty) all have to answer the same questions:
 *
 *   - where is the private prefix and the user home,
 *   - which file is a glibc loader and where does the APK keep it,
 *   - is a target a bionic ELF, a glibc ELF or a shebang script,
 *   - which paths live in the writable app-data tree that targetSdk 36 refuses
 *     to execve(),
 *   - which descriptor keeps the 40-byte semaphore alias alive.
 *
 * Before this header every helper carried its own copy of the answers, so a fix
 * in one place silently diverged from the others. The answers now live here.
 * The header is deliberately header-only: the helpers are separate binaries and
 * shared objects, and some of them are compiled together with a host compiler
 * in the tests. `static inline` keeps every translation unit self-contained and
 * does not warn when a helper uses only a subset of these functions.
 *
 * The including C file must define _GNU_SOURCE (or _DEFAULT_SOURCE) before its
 * first system include; every one of the helpers does.
 *
 * liboc-pathmap.so is intentionally not a user of this header. It runs inside
 * glibc and must reach the kernel through raw syscalls before its own hooks are
 * installed; its private raw-syscall variants are documented in pathmap.c.
 * native/gosys/gosys.c is also excluded: it is a freestanding blob linked into
 * static programs, so it has no libc and keeps its Termux table as constants.
 */
#ifndef OC_CONTRACT_H
#define OC_CONTRACT_H

#include <dirent.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#ifndef PATH_MAX
#define PATH_MAX 4096
#endif

#if UINTPTR_MAX != 0xffffffffffffffffULL
#error "the oc native helpers support only 64-bit Android"
#endif

/* ---------------------------------------------------------------- constants */

/* The sandbox roots. Every OC_PREFIX/OC_USER_HOME the app exports must match. */
#define OC_DEFAULT_PREFIX "/data/data/com.opencode.android/files/usr"
#define OC_DEFAULT_HOME "/data/data/com.opencode.android/files/home"

/* The roots a program built for Termux still contains in its strings. */
#define OC_TERMUX_PREFIX "/data/data/com.termux/files/usr"
#define OC_TERMUX_HOME "/data/data/com.termux/files/home"

/* Android's own linker is apk_data_file-adjacent and always executable. */
#define OC_SYSTEM_LINKER "/system/bin/linker64"

/* Names inside nativeLibraryDir and the private prefix. */
#define OC_LIB_LOADER "liboc_ld.so"
#define OC_LIB_EXEC "liboc_exec.so"
#define OC_LIB_GOPATCH "liboc_gopatch.so"
#define OC_LIB_OCRUN "liboc_ocrun.so"
#define OC_LIB_RG "liboc_rg.so"
#define OC_LIB_PTY "liboc_pty.so"
#define OC_LIB_PATHMAP "liboc-pathmap.so"

/* Environment keys. The values are written once by RuntimeContract.kt. */
#define OC_ENV_PREFIX "OC_PREFIX"
#define OC_ENV_HOME "OC_USER_HOME"
#define OC_ENV_SHIM "OC_EXEC_SHIM"
#define OC_ENV_LOADER "OC_GLIBC_LOADER"
#define OC_ENV_LIB_DIR "OC_GLIBC_LIB_DIR"
#define OC_ENV_REAL_EXE "OC_REAL_EXE"
#define OC_ENV_SEMAPHORE "OC_SEMAPHORE_DIR"

/* The descriptor inherited across execve() for the relocated semaphore alias. */
#define OC_SEMAPHORE_FD 9

#if defined(__aarch64__)
#define OC_ELF_MACHINE EM_AARCH64
#elif defined(__x86_64__)
#define OC_ELF_MACHINE EM_X86_64
#else
#error "the oc native helpers support only arm64 and x86_64"
#endif

/* ------------------------------------------------------------------- basics */

static inline const char *oc_getenv(const char *name, const char *fallback) {
    const char *value = getenv(name);
    return (value != NULL && value[0] != '\0') ? value : fallback;
}

/* OC_PREFIX wins over PREFIX: it is the explicit contract key, not a hint. */
static inline const char *oc_prefix(void) {
    return oc_getenv(OC_ENV_PREFIX, oc_getenv("PREFIX", OC_DEFAULT_PREFIX));
}

static inline const char *oc_home(void) {
    return oc_getenv(OC_ENV_HOME, oc_getenv("HOME", OC_DEFAULT_HOME));
}

static inline bool oc_starts_with(const char *text, const char *prefix) {
    return text != NULL && prefix != NULL && strncmp(text, prefix, strlen(prefix)) == 0;
}

static inline bool oc_is_regular(const char *path) {
    struct stat st;
    return path != NULL && stat(path, &st) == 0 && S_ISREG(st.st_mode);
}

static inline bool oc_is_executable(const char *path) {
    struct stat st;
    return path != NULL && stat(path, &st) == 0 && S_ISREG(st.st_mode) &&
           access(path, X_OK) == 0;
}

/*
 * Join a directory and a suffix with exactly one separator. The manual copy
 * avoids the -Wformat-truncation noise of snprintf and makes the bound a single
 * check. The suffix may itself contain slashes ("glibc/lib").
 */
static inline int oc_join(char *out, size_t size, const char *dir, const char *suffix) {
    size_t dir_len = strlen(dir);
    size_t suffix_len = strlen(suffix);
    if (dir_len + 1 + suffix_len + 1 > size) return -1;
    memcpy(out, dir, dir_len);
    out[dir_len] = '/';
    memcpy(out + dir_len + 1, suffix, suffix_len + 1);
    return 0;
}

/*
 * PATH for a helper that was started without a login profile. Android's own
 * tools are in /system/bin; the prefix tools follow. Kept in one place because
 * oc-exec, oc-run and opencode-pty all fall back to it.
 */
static inline int oc_default_path(char *out, size_t size) {
    static const char system[] = "/system/bin:";
    char bin[PATH_MAX];
    if (oc_join(bin, sizeof(bin), oc_prefix(), "bin") != 0) return -1;
    size_t system_len = sizeof(system) - 1;
    size_t bin_len = strlen(bin);
    if (system_len + bin_len + 1 > size) return -1;
    memcpy(out, system, system_len);
    memcpy(out + system_len, bin, bin_len + 1);
    return 0;
}

/* The executable behind /proc/self/exe: nativeLibraryDir for an APK tool. */
static inline int oc_self_path(char *out, size_t size) {
    if (size == 0) return -1;
    ssize_t length = readlink("/proc/self/exe", out, size - 1);
    if (length <= 0 || (size_t)length >= size) return -1;
    out[length] = '\0';
    return 0;
}

/* The directory of /proc/self/exe, which is nativeLibraryDir for the APK tools. */
static inline int oc_self_dir(char *out, size_t size) {
    char self[PATH_MAX];
    if (oc_self_path(self, sizeof(self)) != 0) return -1;
    char *slash = strrchr(self, '/');
    if (slash == NULL) return -1;
    *slash = '\0';
    size_t dir_len = (size_t)(slash - self);
    if (dir_len + 1 > size) return -1;
    memcpy(out, self, dir_len + 1);
    return 0;
}

/*
 * Keep the real semaphore directory open on fd 9. The relocated
 * libandroid-posix-semaphore.so builds names below /proc/self/fd/9/ padded to
 * the original 40-byte Termux prefix, so the descriptor must survive execve():
 * no FD_CLOEXEC is set on it.
 */
static inline void oc_keep_semaphore_fd(void) {
    const char *dir = getenv(OC_ENV_SEMAPHORE);
    if (dir == NULL || dir[0] == '\0') return;
    int fd = open(dir, O_RDONLY | O_DIRECTORY);
    if (fd < 0) {
        (void)mkdir(dir, 0700);
        fd = open(dir, O_RDONLY | O_DIRECTORY);
    }
    if (fd < 0) return;
    if (fd != OC_SEMAPHORE_FD) {
        if (dup2(fd, OC_SEMAPHORE_FD) < 0) {
            close(fd);
            return;
        }
        close(fd);
    }
}

/* -------------------------------------------------------------- ELF / loader */

/*
 * is_glibc_loader() is the routing predicate, not a file-name parser: a target
 * that ld.so itself will load (or a library under glibc/lib) belongs to the
 * glibc world even when its basename is unusual.
 */
static inline bool oc_is_glibc_loader(const char *path) {
    if (path == NULL) return false;
    const char *known = getenv(OC_ENV_LOADER);
    if (known != NULL && known[0] != '\0' && strcmp(path, known) == 0) return true;
    const char *name = strrchr(path, '/');
    name = (name == NULL) ? path : name + 1;
    if (strcmp(name, OC_LIB_LOADER) == 0) return true;
    if (strncmp(name, "ld-linux", 8) == 0) return true;
    if (strncmp(name, "ld.so", 5) == 0) return true;
    return strstr(path, "/glibc/lib/") != NULL;
}

enum oc_target_kind {
    OC_TARGET_PLAIN = 0, /* static ELF, unknown file, or not for this ABI */
    OC_TARGET_BIONIC,    /* route through /system/bin/linker64 */
    OC_TARGET_GLIBC,     /* route through the APK's ld-linux copy */
    OC_TARGET_SCRIPT,    /* route through the interpreter named by the shebang */
};

struct oc_target {
    enum oc_target_kind kind;
    char interpreter[512];
    char interp_arg[512];
};

static inline void oc_inspect_elf(int fd, struct oc_target *target) {
    Elf64_Ehdr header;
    if (pread(fd, &header, sizeof(header), 0) != (ssize_t)sizeof(header)) return;
    if (memcmp(header.e_ident, ELFMAG, SELFMAG) != 0) return;
    if (header.e_ident[EI_CLASS] != ELFCLASS64) return;
    if (header.e_machine != OC_ELF_MACHINE) return;
    if (header.e_phentsize != sizeof(Elf64_Phdr) || header.e_phnum == 0) return;

    Elf64_Phdr *phdrs = calloc(header.e_phnum, sizeof(Elf64_Phdr));
    if (phdrs == NULL) return;
    size_t bytes = (size_t)header.e_phnum * sizeof(Elf64_Phdr);
    if (pread(fd, phdrs, bytes, (off_t)header.e_phoff) == (ssize_t)bytes) {
        for (size_t i = 0; i < header.e_phnum; i++) {
            if (phdrs[i].p_type != PT_INTERP) continue;
            size_t length = (size_t)phdrs[i].p_filesz;
            if (length == 0 || length >= sizeof(target->interpreter)) break;
            if (pread(fd, target->interpreter, length, (off_t)phdrs[i].p_offset) !=
                (ssize_t)length) {
                break;
            }
            target->interpreter[length] = '\0';
            target->kind = oc_is_glibc_loader(target->interpreter) ? OC_TARGET_GLIBC
                                                                  : OC_TARGET_BIONIC;
            break;
        }
    }
    free(phdrs);

    /* ET_DYN without PT_INTERP is still loadable by the system linker. */
    if (target->kind == OC_TARGET_PLAIN && header.e_type == ET_DYN) {
        target->kind = OC_TARGET_BIONIC;
    }
}

/*
 * Inspect a target once. A shebang of /bin or /usr/bin is resolved to the
 * prefix's bin, because Android has no /bin; the rest of the interpreter path
 * is left for the caller's loader routing.
 */
static inline void oc_inspect_target(const char *path, struct oc_target *target) {
    memset(target, 0, sizeof(*target));
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;

    unsigned char head[1024];
    ssize_t got = read(fd, head, sizeof(head));
    if (got >= (ssize_t)sizeof(Elf64_Ehdr) && memcmp(head, ELFMAG, SELFMAG) == 0) {
        oc_inspect_elf(fd, target);
    } else if (got > 2 && head[0] == '#' && head[1] == '!') {
        ssize_t end = 0;
        while (end < got && head[end] != '\n') end++;
        if (end > 2 && end < (ssize_t)sizeof(target->interpreter)) {
            char line[sizeof(target->interpreter)];
            memcpy(line, head + 2, (size_t)(end - 2));
            line[end - 2] = '\0';

            /* The kernel allows whitespace between "#!" and the interpreter. */
            char *interp_start = line;
            while (*interp_start == ' ' || *interp_start == '\t') interp_start++;
            char *arg = strpbrk(interp_start, " \t");
            if (arg != NULL) {
                *arg++ = '\0';
                while (*arg == ' ' || *arg == '\t') arg++;
                snprintf(target->interp_arg, sizeof(target->interp_arg), "%s", arg);
            }

            const char *interp = interp_start;
            if (oc_starts_with(interp, "/bin/") || oc_starts_with(interp, "/usr/bin/")) {
                const char *relative =
                    oc_starts_with(interp, "/usr/bin/") ? interp + 9 : interp + 5;
                char bin[PATH_MAX];
                if (oc_join(bin, sizeof(bin), oc_prefix(), "bin") == 0) {
                    /* A too-long interpreter leaves the field empty; routing then fails. */
                    (void)oc_join(target->interpreter, sizeof(target->interpreter), bin, relative);
                }
            } else {
                snprintf(target->interpreter, sizeof(target->interpreter), "%s", interp);
            }
            target->kind = oc_is_glibc_loader(target->interpreter) ? OC_TARGET_GLIBC
                                                                   : OC_TARGET_SCRIPT;
        }
    }
    close(fd);
}

/*
 * The W^X restriction only applies to the writable app-data tree. Files the
 * system extracted under /data/app/.../lib are apk_data_file and still
 * executable, and /system, /apex, /vendor and /proc are never app data.
 */
static inline bool oc_needs_linker_trampoline(const char *path) {
    if (path == NULL || path[0] != '/') return false;
    if (oc_starts_with(path, "/system/") || oc_starts_with(path, "/apex/") ||
        oc_starts_with(path, "/vendor/") || oc_starts_with(path, "/proc/")) {
        return false;
    }
    if (oc_starts_with(path, oc_prefix()) || oc_starts_with(path, oc_home())) return true;
    if (oc_starts_with(path, "/data/data/") || oc_starts_with(path, "/data/user/")) {
        return strstr(path, "/data/app/") == NULL;
    }
    return false;
}

/* --------------------------------------------------------- loader discovery */

/*
 * Prefer the APK loader: a prefix loader is app_data_file and cannot be exec'd
 * with targetSdk 36. OC_EXEC_SHIM lives in nativeLibraryDir next to liboc_ld.so,
 * which lets a stale OC_GLIBC_LOADER recover after an APK update. The prefix
 * scan is the last resort for a host test or an older layout.
 */
static inline int oc_find_loader(char *out, size_t size) {
    const char *loader = getenv(OC_ENV_LOADER);
    if (loader != NULL && loader[0] != '\0' && oc_is_executable(loader)) {
        size_t length = strlen(loader);
        if (length + 1 > size) return -1;
        memcpy(out, loader, length + 1);
        return 0;
    }

    const char *shim = getenv(OC_ENV_SHIM);
    if (shim != NULL && shim[0] == '/') {
        const char *slash = strrchr(shim, '/');
        if (slash != NULL) {
            size_t dir_len = (size_t)(slash - shim);
            size_t name_len = strlen(OC_LIB_LOADER);
            if (dir_len + 1 + name_len + 1 <= size) {
                memcpy(out, shim, dir_len);
                out[dir_len] = '/';
                memcpy(out + dir_len + 1, OC_LIB_LOADER, name_len + 1);
                if (oc_is_executable(out)) return 0;
            }
        }
    }

    /*
     * Some launch paths (e.g. a subprocess spawned with a stripped env) drop
     * OC_GLIBC_LOADER/OC_EXEC_SHIM but keep LD_PRELOAD=.../liboc_exec.so. Derive
     * the APK loader from that sibling before falling back to a prefix loader:
     * the prefix loader is app_data_file and cannot be execve()'d on Android.
     */
    const char *preload = getenv("LD_PRELOAD");
    if (preload != NULL && preload[0] == '/') {
        const char *exec_name = "liboc_exec.so";
        size_t preload_len = strlen(preload);
        size_t exec_len = strlen(exec_name);
        if (preload_len > exec_len) {
            const char *tail = preload + preload_len - exec_len;
            if (strcmp(tail, exec_name) == 0 && tail > preload && tail[-1] == '/') {
                size_t dir_len = (size_t)(tail - preload);
                size_t name_len = strlen(OC_LIB_LOADER);
                if (dir_len + name_len + 1 <= size) {
                    memcpy(out, preload, dir_len);
                    memcpy(out + dir_len, OC_LIB_LOADER, name_len + 1);
                    if (oc_is_executable(out)) return 0;
                }
            }
        }
    }

    char dir[PATH_MAX];
    if (oc_join(dir, sizeof(dir), oc_prefix(), "glibc/lib") != 0) return -1;
    DIR *handle = opendir(dir);
    if (handle == NULL) return -1;

    int found = -1;
    struct dirent *entry;
    while ((entry = readdir(handle)) != NULL) {
        const char *name = entry->d_name;
        if (strncmp(name, "ld-linux", 8) != 0 || strstr(name, ".so.") == NULL) continue;
        char candidate[PATH_MAX];
        if (oc_join(candidate, sizeof(candidate), dir, name) != 0) continue;
        if (!oc_is_executable(candidate)) continue;
        size_t length = strlen(candidate);
        if (length + 1 > size) continue;
        memcpy(out, candidate, length + 1);
        found = 0;
        break;
    }
    closedir(handle);
    return found;
}

/* glibc 2.33 added --argv0. The option name is in the loader's option table. */
static inline bool oc_loader_supports_argv0(const char *loader) {
    int fd = open(loader, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char buffer[4096];
    char tail[7] = {0};
    bool found = false;
    ssize_t got;
    while ((got = read(fd, buffer, sizeof(buffer))) > 0) {
        char window[sizeof(buffer) + 7];
        memcpy(window, tail, 7);
        memcpy(window + 7, buffer, (size_t)got);
        size_t length = 7 + (size_t)got;
        for (size_t i = 0; i + 7 <= length; i++) {
            if (memcmp(window + i, "--argv0", 7) == 0) {
                found = true;
                break;
            }
        }
        if (found) break;
        memcpy(tail, window + length - 7, 7);
    }
    close(fd);
    return found;
}

static inline int oc_glibc_lib_dir(char *out, size_t size) {
    const char *dir = getenv(OC_ENV_LIB_DIR);
    if (dir != NULL && dir[0] != '\0') {
        size_t length = strlen(dir);
        if (length + 1 > size) return -1;
        memcpy(out, dir, length + 1);
        return 0;
    }
    return oc_join(out, size, oc_prefix(), "glibc/lib");
}

static inline int oc_pathmap_path(char *out, size_t size) {
    return oc_join(out, size, oc_prefix(), "lib/" OC_LIB_PATHMAP);
}

/* The library search path the loader receives: $PREFIX/lib:$PREFIX/glibc/lib. */
static inline int oc_library_path(char *out, size_t size) {
    char lib[PATH_MAX];
    char glibc[PATH_MAX];
    if (oc_join(lib, sizeof(lib), oc_prefix(), "lib") != 0) return -1;
    if (oc_glibc_lib_dir(glibc, sizeof(glibc)) != 0) return -1;
    size_t lib_len = strlen(lib);
    size_t glibc_len = strlen(glibc);
    if (lib_len + 1 + glibc_len + 1 > size) return -1;
    memcpy(out, lib, lib_len);
    out[lib_len] = ':';
    memcpy(out + lib_len + 1, glibc, glibc_len + 1);
    return 0;
}

/*
 * Prepend a directory to LD_LIBRARY_PATH. The server route strips the variable
 * before ld-linux starts, and its bionic children have no login profile, so a
 * bionic program from the prefix must rebuild it before the system linker runs.
 * The match is colon-delimited: /prefix/lib64 must not satisfy /prefix/lib.
 */
static inline bool oc_library_path_has(const char *list, const char *entry) {
    size_t entry_len = strlen(entry);
    size_t i = 0;
    while (list[i] != '\0') {
        size_t start = i;
        while (list[i] != '\0' && list[i] != ':') i++;
        size_t len = i - start;
        if (len == entry_len && memcmp(list + start, entry, entry_len) == 0) return true;
        if (list[i] == ':') i++;
    }
    return false;
}

static inline void oc_prepend_library_path(const char *dir) {
    if (dir == NULL || dir[0] == '\0') return;
    const char *current = getenv("LD_LIBRARY_PATH");
    if (current == NULL || current[0] == '\0') {
        setenv("LD_LIBRARY_PATH", dir, 1);
        return;
    }
    if (oc_library_path_has(current, dir)) return;

    size_t dir_len = strlen(dir);
    size_t current_len = strlen(current);
    char *combined = malloc(dir_len + 1 + current_len + 1);
    if (combined == NULL) return;
    memcpy(combined, dir, dir_len);
    combined[dir_len] = ':';
    memcpy(combined + dir_len + 1, current, current_len + 1);
    setenv("LD_LIBRARY_PATH", combined, 1);
    free(combined);
}

/* ----------------------------------------------------------- environment */

/* A small builder for the envp arrays the exec helpers hand to the kernel. */
struct oc_env_builder {
    char **items;
    size_t count;
    size_t capacity;
};

static inline int oc_env_reserve(struct oc_env_builder *builder, size_t extra) {
    if (builder->count + extra + 1 <= builder->capacity) return 0;
    size_t capacity = builder->capacity == 0 ? 16 : builder->capacity;
    while (capacity < builder->count + extra + 1) {
        if (capacity > SIZE_MAX / 2) return -1;
        capacity *= 2;
    }
    char **grown = realloc(builder->items, capacity * sizeof(char *));
    if (grown == NULL) return -1;
    builder->items = grown;
    builder->capacity = capacity;
    return 0;
}

static inline bool oc_env_entry_is(const char *entry, const char *name) {
    size_t length = strlen(name);
    return strncmp(entry, name, length) == 0 && entry[length] == '=';
}

static inline bool oc_env_contains(char *const *source, const char *name) {
    for (size_t i = 0; source != NULL && source[i] != NULL; i++) {
        if (oc_env_entry_is(source[i], name)) return true;
    }
    return false;
}

static inline int oc_env_push_owned(struct oc_env_builder *builder, char *entry) {
    if (entry == NULL) return -1;
    if (oc_env_reserve(builder, 1) != 0) {
        free(entry);
        return -1;
    }
    builder->items[builder->count++] = entry;
    builder->items[builder->count] = NULL;
    return 0;
}

static inline int oc_env_push(struct oc_env_builder *builder, const char *entry) {
    return oc_env_push_owned(builder, strdup(entry));
}

static inline int oc_env_set(struct oc_env_builder *builder, const char *name,
                             const char *value) {
    size_t name_len = strlen(name);
    size_t value_len = strlen(value);
    char *entry = malloc(name_len + 1 + value_len + 1);
    if (entry == NULL) return -1;
    memcpy(entry, name, name_len);
    entry[name_len] = '=';
    memcpy(entry + name_len + 1, value, value_len + 1);
    return oc_env_push_owned(builder, entry);
}

/*
 * Copy [source] while dropping the named keys. The drop list is compared as
 * exact keys, so "LD_PRELOADX" is not "LD_PRELOAD".
 */
static inline int oc_env_copy(struct oc_env_builder *builder, char *const *source,
                              const char *const *drop, size_t drop_count) {
    for (size_t i = 0; source != NULL && source[i] != NULL; i++) {
        bool skip = false;
        for (size_t d = 0; d < drop_count; d++) {
            if (oc_env_entry_is(source[i], drop[d])) {
                skip = true;
                break;
            }
        }
        if (skip) continue;
        if (oc_env_push(builder, source[i]) != 0) return -1;
    }
    return 0;
}

static inline void oc_env_free(struct oc_env_builder *builder) {
    if (builder == NULL) return;
    for (size_t i = 0; i < builder->count; i++) free(builder->items[i]);
    free(builder->items);
    builder->items = NULL;
    builder->count = 0;
    builder->capacity = 0;
}

#endif /* OC_CONTRACT_H */
