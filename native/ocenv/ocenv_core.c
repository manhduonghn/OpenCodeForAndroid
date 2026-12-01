/*
 * ocenv core: environment builder, ELF/shebang classifier and exec router.
 *
 * No glibc, no path-map, no per-binary patching. The router only knows four
 * facts that Android makes unavoidable:
 *   - files under app data cannot be execve()d on targetSdk >= 29,
 *   - Android's linker can mmap() such a file when it is the argv[1] program,
 *   - a static ELF has to go through a memfd,
 *   - a shebang has to be expanded here because /bin and /usr/bin do not exist.
 */
#define _GNU_SOURCE
#include "ocenv.h"

#include <ctype.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <unistd.h>

extern char **environ;

#ifndef OCENV_DEFAULT_PREFIX
#define OCENV_DEFAULT_PREFIX "/data/data/com.opencode.android/files/usr"
#endif
#ifndef OCENV_DEFAULT_HOME
#define OCENV_DEFAULT_HOME "/data/data/com.opencode.android/files/home"
#endif

#define SYSTEM_LINKER "/system/bin/linker64"

#if defined(__aarch64__)
#define OC_EM_NATIVE EM_AARCH64
#elif defined(__x86_64__)
#define OC_EM_NATIVE EM_X86_64
#else
#define OC_EM_NATIVE EM_AARCH64
#endif

/* ------------------------------------------------------------------ utils */

static bool starts_with(const char *s, const char *prefix) {
    return s != NULL && strncmp(s, prefix, strlen(prefix)) == 0;
}

static bool is_dir(const char *path) {
    struct stat st;
    return path != NULL && stat(path, &st) == 0 && S_ISDIR(st.st_mode);
}

static bool is_file(const char *path) {
    struct stat st;
    return path != NULL && stat(path, &st) == 0 && S_ISREG(st.st_mode);
}

static int count_ptrs(char *const *a) {
    int n = 0;
    while (a != NULL && a[n] != NULL) n++;
    return n;
}

static const char *base_name(const char *path) {
    const char *slash = strrchr(path, '/');
    return slash != NULL ? slash + 1 : path;
}

const char *oc_prefix(void) {
    const char *v = getenv("OC_PREFIX");
    if (v == NULL || v[0] == '\0') v = getenv("PREFIX");
    return (v != NULL && v[0] != '\0') ? v : OCENV_DEFAULT_PREFIX;
}

const char *oc_home(void) {
    const char *v = getenv("OC_USER_HOME");
    if (v == NULL || v[0] == '\0') v = getenv("HOME");
    return (v != NULL && v[0] != '\0') ? v : OCENV_DEFAULT_HOME;
}

static void marker(void) {}

const char *oc_shim_path(void) {
    static char path[PATH_MAX];
    if (path[0] != '\0') return path;

    const char *explicit_path = getenv("OCENV_PRELOAD");
    if (is_file(explicit_path)) {
        snprintf(path, sizeof(path), "%s", explicit_path);
        return path;
    }
    const char *lib_dir = getenv("OCENV_NATIVE_LIB_DIR");
    if (lib_dir != NULL && lib_dir[0] != '\0') {
        snprintf(path, sizeof(path), "%s/libocenv_preload.so", lib_dir);
        if (is_file(path)) return path;
        path[0] = '\0';
    }
    Dl_info info;
    if (dladdr((void *)marker, &info) != 0 && info.dli_fname != NULL) {
        const char *name = base_name(info.dli_fname);
        if (strstr(name, "preload") != NULL && info.dli_fname[0] == '/') {
            snprintf(path, sizeof(path), "%s", info.dli_fname);
            return path;
        }
        /* The multicall executable can locate its sibling preload without
         * help from the app: both live in nativeLibraryDir. */
        const char *slash = strrchr(info.dli_fname, '/');
        if (slash != NULL && info.dli_fname[0] == '/') {
            size_t dir_len = (size_t)(slash - info.dli_fname);
            if (dir_len + strlen("/libocenv_preload.so") + 1 <= sizeof(path)) {
                memcpy(path, info.dli_fname, dir_len);
                snprintf(path + dir_len, sizeof(path) - dir_len, "/libocenv_preload.so");
                if (is_file(path)) return path;
            }
        }
        path[0] = '\0';
    }
    return NULL;
}

/* -------------------------------------------------------------------- env */

void oc_env_init(oc_env *env) {
    if (env == NULL) return;
    env->items = NULL;
    env->count = 0;
    env->cap = 0;
}

static int env_reserve(oc_env *env, size_t need) {
    if (env->cap >= need) return 0;
    size_t cap = env->cap != 0 ? env->cap : 32;
    while (cap < need) cap *= 2;
    char **items = realloc(env->items, cap * sizeof(*items));
    if (items == NULL) return -1;
    env->items = items;
    env->cap = cap;
    return 0;
}

void oc_env_free(oc_env *env) {
    if (env == NULL) return;
    for (size_t i = 0; i < env->count; i++) free(env->items[i]);
    free(env->items);
    oc_env_init(env);
}

char **oc_env_take(oc_env *env) {
    char **items = env->items;
    oc_env_init(env);
    return items;
}

int oc_env_from(oc_env *env, char *const base[]) {
    char *const *src = base != NULL ? base : environ;
    int n = count_ptrs(src);
    oc_env_init(env);
    if (env_reserve(env, (size_t)n + 1) != 0) return -1;
    for (int i = 0; i < n; i++) {
        env->items[env->count] = strdup(src[i]);
        if (env->items[env->count] == NULL) {
            oc_env_free(env);
            return -1;
        }
        env->count++;
    }
    env->items[env->count] = NULL;
    return 0;
}

static size_t key_length(const char *item) {
    const char *eq = strchr(item, '=');
    return eq != NULL ? (size_t)(eq - item) : strlen(item);
}

int oc_env_set(oc_env *env, const char *key, const char *value) {
    if (env == NULL || key == NULL || value == NULL) {
        errno = EINVAL;
        return -1;
    }
    size_t klen = strlen(key);
    size_t vlen = strlen(value);
    char *entry = malloc(klen + vlen + 2);
    if (entry == NULL) return -1;
    memcpy(entry, key, klen);
    entry[klen] = '=';
    memcpy(entry + klen + 1, value, vlen + 1);

    for (size_t i = 0; i < env->count; i++) {
        if (key_length(env->items[i]) == klen && env->items[i][klen] == '=' &&
            strncmp(env->items[i], key, klen) == 0) {
            free(env->items[i]);
            env->items[i] = entry;
            return 0;
        }
    }
    if (env_reserve(env, env->count + 2) != 0) {
        free(entry);
        return -1;
    }
    env->items[env->count++] = entry;
    env->items[env->count] = NULL;
    return 0;
}

int oc_env_unset(oc_env *env, const char *key) {
    if (env == NULL || key == NULL) {
        errno = EINVAL;
        return -1;
    }
    size_t klen = strlen(key);
    for (size_t i = 0; i < env->count; i++) {
        if (key_length(env->items[i]) != klen || env->items[i][klen] != '=') continue;
        if (strncmp(env->items[i], key, klen) != 0) continue;
        free(env->items[i]);
        for (size_t j = i; j + 1 < env->count; j++) env->items[j] = env->items[j + 1];
        env->count--;
        env->items[env->count] = NULL;
        return 0;
    }
    return 0;
}

const char *oc_env_get(const oc_env *env, const char *key) {
    if (env == NULL || key == NULL) return NULL;
    size_t klen = strlen(key);
    for (size_t i = 0; i < env->count; i++) {
        if (key_length(env->items[i]) == klen && env->items[i][klen] == '=' &&
            strncmp(env->items[i], key, klen) == 0) {
            return env->items[i] + klen + 1;
        }
    }
    return NULL;
}

int oc_env_ensure_shim(oc_env *env, const char *real_exe, bool strip_loader, bool ensure_shim) {
    if (env == NULL) {
        errno = EINVAL;
        return -1;
    }
    const char *shim = ensure_shim ? oc_shim_path() : NULL;
    if (oc_env_unset(env, "OC_REAL_EXE") != 0) return -1;
    if (strip_loader) {
        if (oc_env_unset(env, "LD_PRELOAD") != 0) return -1;
        if (oc_env_unset(env, "LD_LIBRARY_PATH") != 0) return -1;
    } else if (shim != NULL) {
        /* Replace, never append: a stale second preload would abort a bionic
         * process that cannot load the first one. */
        if (oc_env_unset(env, "LD_PRELOAD") != 0) return -1;
        if (oc_env_set(env, "LD_PRELOAD", shim) != 0) return -1;
    }
    if (real_exe != NULL && real_exe[0] != '\0') {
        if (oc_env_set(env, "OC_REAL_EXE", real_exe) != 0) return -1;
    }
    return 0;
}

static void mkdir_p(const char *path) {
    char tmp[PATH_MAX];
    size_t len = strlen(path);
    if (len == 0 || len >= sizeof(tmp)) return;
    memcpy(tmp, path, len + 1);
    for (size_t i = 1; i < len; i++) {
        if (tmp[i] != '/') continue;
        tmp[i] = '\0';
        if (!is_dir(tmp)) mkdir(tmp, 0700);
        tmp[i] = '/';
    }
    if (!is_dir(tmp)) mkdir(tmp, 0700);
}

static void set_if_empty(oc_env *env, const char *key, const char *value) {
    if (value != NULL && value[0] != '\0' && oc_env_get(env, key) == NULL) {
        oc_env_set(env, key, value);
    }
}

static void set_path_if_dir(oc_env *env, const char *key, const char *dir) {
    if (is_dir(dir)) set_if_empty(env, key, dir);
}

static void set_path_if_file(oc_env *env, const char *key, const char *file) {
    if (is_file(file)) set_if_empty(env, key, file);
}

int oc_env_defaults(oc_env *env, const char *prefix, const char *home) {
    if (env == NULL || prefix == NULL || home == NULL) {
        errno = EINVAL;
        return -1;
    }
    char buf[PATH_MAX];

    set_if_empty(env, "PREFIX", prefix);
    set_if_empty(env, "OC_PREFIX", prefix);
    set_if_empty(env, "HOME", home);
    set_if_empty(env, "OC_USER_HOME", home);
    set_if_empty(env, "LANG", "C.UTF-8");
    set_if_empty(env, "TERM", "xterm-256color");
    set_if_empty(env, "COLORTERM", "truecolor");
    set_if_empty(env, "PAGER", "cat");
    set_if_empty(env, "GIT_CONFIG_NOSYSTEM", "1");

    snprintf(buf, sizeof(buf), "%s/tmp", prefix);
    mkdir_p(buf);
    set_if_empty(env, "TMPDIR", buf);

    snprintf(buf, sizeof(buf), "%s/lib", prefix);
    set_path_if_dir(env, "LD_LIBRARY_PATH", buf);

    snprintf(buf, sizeof(buf), "%s/share/zoneinfo", prefix);
    set_path_if_dir(env, "TZDIR", buf);
    snprintf(buf, sizeof(buf), "%s/share/terminfo", prefix);
    set_path_if_dir(env, "TERMINFO", buf);

    snprintf(buf, sizeof(buf), "%s/etc/tls/cert.pem", prefix);
    set_path_if_file(env, "SSL_CERT_FILE", buf);
    snprintf(buf, sizeof(buf), "%s/etc/tls/cert.pem", prefix);
    set_path_if_file(env, "CURL_CA_BUNDLE", buf);

    snprintf(buf, sizeof(buf), "%s/libexec/git-core", prefix);
    set_path_if_dir(env, "GIT_EXEC_PATH", buf);
    snprintf(buf, sizeof(buf), "%s/share/git-core/templates", prefix);
    set_path_if_dir(env, "GIT_TEMPLATE_DIR", buf);

    snprintf(buf, sizeof(buf), "%s/bin", prefix);
    if (!is_dir(buf)) mkdir_p(buf);

    if (oc_env_get(env, "PATH") == NULL) {
        char path[PATH_MAX * 2];
        int written = snprintf(path, sizeof(path), "%s/bin:%s/libexec/ocbin", prefix, prefix);
#ifdef __ANDROID__
        if (written > 0 && (size_t)written < sizeof(path)) {
            snprintf(path + written, sizeof(path) - (size_t)written,
                     ":/system/bin:/system/xbin");
        }
#else
        (void)written;
#endif
        oc_env_set(env, "PATH", path);
    }
    return 0;
}

/* ------------------------------------------------------------------ paths */

static bool same_file_as_self(const char *path) {
    struct stat self;
    struct stat other;
    if (stat("/proc/self/exe", &self) != 0) return false;
    if (stat(path, &other) != 0) return false;
    return self.st_dev == other.st_dev && self.st_ino == other.st_ino;
}

/* A PATH-bridge entry is a symlink to this runtime. The multicall lookup must
 * skip it and find the real program; a static child still reaches it through
 * the kernel and that is exactly how it gets routed. */
static bool is_runtime_bridge(const char *path) {
    char target[PATH_MAX];
    ssize_t n = readlink(path, target, sizeof(target) - 1);
    if (n <= 0) return false;
    target[n] = '\0';
    const char *name = base_name(target);
    return strcmp(name, "libocenv.so") == 0 || strcmp(name, "libocenv_preload.so") == 0 ||
           strcmp(name, "ocenv") == 0;
}

int oc_find_in_path(const char *name, char *out, size_t out_size) {
    if (name == NULL || out == NULL || out_size == 0) {
        errno = EINVAL;
        return 0;
    }
    if (strchr(name, '/') != NULL) {
        if (strlen(name) + 1 > out_size) {
            errno = ENAMETOOLONG;
            return 0;
        }
        if (is_file(name) && access(name, X_OK) == 0 && !same_file_as_self(name)) {
            snprintf(out, out_size, "%s", name);
            return 1;
        }
        return 0;
    }

    const char *path = getenv("PATH");
    if (path == NULL || path[0] == '\0') path = "/system/bin:/system/xbin";
    const char *cursor = path;
    while (*cursor != '\0') {
        const char *colon = strchr(cursor, ':');
        size_t dir_len = colon != NULL ? (size_t)(colon - cursor) : strlen(cursor);
        if (dir_len > 0) {
            char candidate[PATH_MAX];
            if (dir_len + 1 + strlen(name) + 1 <= sizeof(candidate)) {
                memcpy(candidate, cursor, dir_len);
                candidate[dir_len] = '/';
                snprintf(candidate + dir_len + 1, sizeof(candidate) - dir_len - 1, "%s", name);
                if (is_file(candidate) && access(candidate, X_OK) == 0 &&
                    !same_file_as_self(candidate) && !is_runtime_bridge(candidate)) {
                    if (strlen(candidate) + 1 > out_size) {
                        errno = ENAMETOOLONG;
                        return 0;
                    }
                    snprintf(out, out_size, "%s", candidate);
                    return 1;
                }
            }
        }
        if (colon == NULL) break;
        cursor = colon + 1;
    }
    errno = ENOENT;
    return 0;
}

/* ------------------------------------------------------------- classifier */

static bool interpreter_is_glibc(const char *interp) {
    if (interp == NULL) return false;
    const char *loader = getenv("OC_GLIBC_LOADER");
    if (loader != NULL && loader[0] != '\0' && strcmp(interp, loader) == 0) return true;
    const char *name = base_name(interp);
    return starts_with(name, "ld-linux") || starts_with(name, "ld.so") ||
           strcmp(name, "liboc_ld.so") == 0 || strstr(interp, "/glibc/lib/") != NULL;
}

static bool inspect_elf(int fd, struct oc_target *out) {
    Elf64_Ehdr eh;
    if (pread(fd, &eh, sizeof(eh), 0) != (ssize_t)sizeof(eh)) return false;
    if (memcmp(eh.e_ident, ELFMAG, SELFMAG) != 0) return false;
    if (eh.e_ident[EI_CLASS] != ELFCLASS64) return false;
    if (eh.e_machine != OC_EM_NATIVE) return false;
    if (eh.e_phentsize != sizeof(Elf64_Phdr) || eh.e_phnum == 0) return false;

    Elf64_Phdr *phdrs = calloc(eh.e_phnum, sizeof(*phdrs));
    if (phdrs == NULL) return false;
    bool ok = pread(fd, phdrs, (size_t)eh.e_phnum * sizeof(*phdrs), eh.e_phoff) ==
              (ssize_t)((size_t)eh.e_phnum * sizeof(*phdrs));
    if (!ok) {
        free(phdrs);
        return false;
    }

    bool has_interp = false;
    for (size_t i = 0; i < eh.e_phnum; i++) {
        if (phdrs[i].p_type != PT_INTERP) continue;
        size_t len = phdrs[i].p_filesz;
        if (len > 0 && len < sizeof(out->interp) &&
            pread(fd, out->interp, len, phdrs[i].p_offset) == (ssize_t)len) {
            out->interp[len] = '\0';
            has_interp = true;
        }
        break;
    }
    free(phdrs);

    if (has_interp) {
        out->kind = interpreter_is_glibc(out->interp) ? OC_KIND_GLIBC : OC_KIND_BIONIC;
        return true;
    }
    if (eh.e_type == ET_EXEC) {
        out->kind = OC_KIND_STATIC;
        return true;
    }
    /* ET_DYN without PT_INTERP is a PIE; Android's linker can load it. */
    if (eh.e_type == ET_DYN) {
        out->kind = OC_KIND_BIONIC;
        return true;
    }
    return false;
}

static void map_interpreter(const char *interp, char *out, size_t out_size) {
    const char *prefix = oc_prefix();
    char candidate[PATH_MAX];
    if (starts_with(interp, "/usr/bin/")) {
        snprintf(candidate, sizeof(candidate), "%s/bin/%s", prefix, interp + 9);
        if (is_file(candidate)) {
            snprintf(out, out_size, "%s", candidate);
            return;
        }
    } else if (starts_with(interp, "/bin/")) {
        snprintf(candidate, sizeof(candidate), "%s/bin/%s", prefix, interp + 5);
        if (is_file(candidate)) {
            snprintf(out, out_size, "%s", candidate);
            return;
        }
    }
    snprintf(out, out_size, "%s", interp);
}

static bool parse_shebang(const char *head, size_t len, struct oc_target *out) {
    size_t i = 2;
    while (i < len && (head[i] == ' ' || head[i] == '\t')) i++;
    size_t start = i;
    while (i < len && head[i] != '\n' && head[i] != ' ' && head[i] != '\t') i++;
    if (i == start || i - start >= sizeof(out->interp)) return false;

    char interp[PATH_MAX];
    size_t ilen = i - start;
    memcpy(interp, head + start, ilen);
    interp[ilen] = '\0';

    while (i < len && (head[i] == ' ' || head[i] == '\t')) i++;
    size_t arg_start = i;
    while (i < len && head[i] != '\n') i++;
    size_t arg_end = i;
    while (arg_end > arg_start && (head[arg_end - 1] == '\r' || head[arg_end - 1] == ' ' ||
                                   head[arg_end - 1] == '\t')) {
        arg_end--;
    }

    const char *name = base_name(interp);
    if (strcmp(name, "env") == 0) {
        /* #!/usr/bin/env bash: drop env and resolve the real program. */
        size_t p = arg_start;
        while (p < arg_end && (head[p] == ' ' || head[p] == '\t')) p++;
        size_t p_start = p;
        while (p < arg_end && head[p] != ' ' && head[p] != '\t') p++;
        if (p == p_start) return false;
        char program[PATH_MAX];
        size_t plen = p - p_start;
        if (plen >= sizeof(program)) return false;
        memcpy(program, head + p_start, plen);
        program[plen] = '\0';
        char resolved[PATH_MAX];
        if (oc_find_in_path(program, resolved, sizeof(resolved))) {
            snprintf(out->interp, sizeof(out->interp), "%s", resolved);
        } else {
            map_interpreter(program, out->interp, sizeof(out->interp));
        }
        while (p < arg_end && (head[p] == ' ' || head[p] == '\t')) p++;
        if (p < arg_end) {
            size_t n = arg_end - p;
            if (n >= sizeof(out->interp_arg)) n = sizeof(out->interp_arg) - 1;
            memcpy(out->interp_arg, head + p, n);
            out->interp_arg[n] = '\0';
        }
    } else {
        map_interpreter(interp, out->interp, sizeof(out->interp));
        if (arg_end > arg_start) {
            size_t n = arg_end - arg_start;
            if (n >= sizeof(out->interp_arg)) n = sizeof(out->interp_arg) - 1;
            memcpy(out->interp_arg, head + arg_start, n);
            out->interp_arg[n] = '\0';
        }
    }
    out->kind = OC_KIND_SCRIPT;
    return true;
}

int oc_classify(const char *path, struct oc_target *out) {
    if (path == NULL || path[0] == '\0' || out == NULL) {
        errno = EINVAL;
        return -1;
    }
    memset(out, 0, sizeof(*out));
    out->kind = OC_KIND_MISSING;

    char resolved[PATH_MAX];
    if (realpath(path, resolved) == NULL) return -1;
    snprintf(out->real, sizeof(out->real), "%s", resolved);

    if (oc_is_passthrough_path(out->real)) {
        out->kind = OC_KIND_PASSTHROUGH;
        return 0;
    }

    int fd = open(out->real, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    unsigned char head[1024];
    ssize_t got = read(fd, head, sizeof(head));
    if (got < 0) {
        int saved = errno;
        close(fd);
        errno = saved;
        return -1;
    }
    int rc = 0;
    if (got >= (ssize_t)sizeof(Elf64_Ehdr) && memcmp(head, ELFMAG, SELFMAG) == 0) {
        if (!inspect_elf(fd, out)) {
            errno = ENOEXEC;
            rc = -1;
        }
    } else if (got > 2 && head[0] == '#' && head[1] == '!') {
        if (!parse_shebang((const char *)head, (size_t)got, out)) {
            errno = ENOEXEC;
            rc = -1;
        }
    } else {
        errno = ENOEXEC;
        rc = -1;
    }
    close(fd);
    return rc;
}

bool oc_is_passthrough_path(const char *path) {
    if (path == NULL || path[0] != '/') return false;
    static const char *roots[] = {"/system/", "/apex/", "/vendor/", "/proc/", "/dev/",
                                  "/data/app/"};
    for (size_t i = 0; i < sizeof(roots) / sizeof(roots[0]); i++) {
        if (starts_with(path, roots[i])) return true;
    }
    const char *lib_dir = getenv("OCENV_NATIVE_LIB_DIR");
    if (lib_dir != NULL && lib_dir[0] != '\0' && starts_with(path, lib_dir)) {
        size_t n = strlen(lib_dir);
        if (path[n] == '/' || path[n] == '\0') return true;
    }
    if (strcmp(path, SYSTEM_LINKER) == 0) return true;
    return false;
}

/* ----------------------------------------------------------------- memory */

static void plan_init(struct oc_plan *plan) {
    memset(plan, 0, sizeof(*plan));
    plan->keep_fd = -1;
}

void oc_plan_free(struct oc_plan *plan) {
    if (plan == NULL) return;
    if (plan->argv != NULL) {
        for (size_t i = 0; plan->argv[i] != NULL; i++) free(plan->argv[i]);
        free(plan->argv);
    }
    if (plan->envp != NULL) {
        for (size_t i = 0; plan->envp[i] != NULL; i++) free(plan->envp[i]);
        free(plan->envp);
    }
    if (plan->keep_fd >= 0) close(plan->keep_fd);
    plan_init(plan);
}

static int plan_set(struct oc_plan *plan, const char *exe, const char *const args[], size_t argc,
                    char *const envp[], const char *real_exe, bool strip_loader,
                    bool ensure_shim) {
    snprintf(plan->exe, sizeof(plan->exe), "%s", exe);
    plan->argv = calloc(argc + 1, sizeof(char *));
    if (plan->argv == NULL) return -1;
    for (size_t i = 0; i < argc; i++) {
        plan->argv[i] = strdup(args[i]);
        if (plan->argv[i] == NULL) return -1;
    }
    plan->argv[argc] = NULL;

    oc_env env;
    oc_env_init(&env);
    if (oc_env_from(&env, envp) != 0) return -1;
    if (oc_env_ensure_shim(&env, real_exe, strip_loader, ensure_shim) != 0) {
        oc_env_free(&env);
        return -1;
    }
    plan->envp = oc_env_take(&env);
    return 0;
}

static int memfd_copy(const char *path) {
    int in = open(path, O_RDONLY | O_CLOEXEC);
    if (in < 0) return -1;
    int fd = (int)syscall(SYS_memfd_create, "ocenv", 0u);
    if (fd < 0) {
        close(in);
        return -1;
    }
    char buffer[65536];
    ssize_t got;
    while ((got = read(in, buffer, sizeof(buffer))) > 0) {
        ssize_t off = 0;
        while (off < got) {
            ssize_t written = write(fd, buffer + off, (size_t)(got - off));
            if (written < 0) {
                if (errno == EINTR) continue;
                int saved = errno;
                close(in);
                close(fd);
                errno = saved;
                return -1;
            }
            off += written;
        }
    }
    int saved = errno;
    close(in);
    if (got < 0) {
        close(fd);
        errno = saved;
        return -1;
    }
    if (lseek(fd, 0, SEEK_SET) < 0) {
        saved = errno;
        close(fd);
        errno = saved;
        return -1;
    }
    return fd;
}

static int plan_static(struct oc_plan *plan, const struct oc_target *target, char *const argv[],
                       char *const envp[]) {
    int fd = memfd_copy(target->real);
    if (fd < 0) return -1;
    plan->keep_fd = fd;
    snprintf(plan->exe, sizeof(plan->exe), "/proc/self/fd/%d", fd);

    int argc = count_ptrs(argv);
    plan->argv = calloc((size_t)argc + 1, sizeof(char *));
    if (plan->argv == NULL) return -1;
    for (int i = 0; i < argc; i++) {
        plan->argv[i] = strdup(argv[i]);
        if (plan->argv[i] == NULL) return -1;
    }
    plan->argv[argc] = NULL;

    oc_env env;
    oc_env_init(&env);
    if (oc_env_from(&env, envp) != 0) return -1;
    if (oc_env_ensure_shim(&env, NULL, true, false) != 0) {
        oc_env_free(&env);
        return -1;
    }
    plan->envp = oc_env_take(&env);
    return 0;
}

static int plan_build_depth(const char *path, char *const argv[], char *const envp[],
                            struct oc_plan *plan, int depth) {
    plan_init(plan);
    if (path == NULL || argv == NULL || envp == NULL) {
        errno = EINVAL;
        return -1;
    }
    if (depth > 4) {
        errno = ELOOP;
        return -1;
    }
    if (getenv("OCENV_DISABLE") != NULL) {
        int argc = count_ptrs(argv);
        const char **args = calloc((size_t)argc + 1, sizeof(*args));
        if (args == NULL) return -1;
        for (int i = 0; i < argc; i++) args[i] = argv[i];
        int rc = plan_set(plan, path, args, (size_t)argc, envp, NULL, false, true);
        free(args);
        return rc;
    }

    struct oc_target target;
    if (oc_classify(path, &target) != 0) return -1;

    if (target.kind == OC_KIND_PASSTHROUGH) {
        int argc = count_ptrs(argv);
        const char **args = calloc((size_t)argc + 1, sizeof(*args));
        if (args == NULL) return -1;
        for (int i = 0; i < argc; i++) args[i] = argv[i];
        int rc = plan_set(plan, path, args, (size_t)argc, envp, NULL, false, true);
        free(args);
        return rc;
    }

    switch (target.kind) {
        case OC_KIND_STATIC:
            return plan_static(plan, &target, argv, envp);

        case OC_KIND_BIONIC: {
            int argc = count_ptrs(argv);
            const char **args = calloc((size_t)argc + 2, sizeof(*args));
            if (args == NULL) return -1;
            size_t k = 0;
            args[k++] = SYSTEM_LINKER;
            args[k++] = target.real;
            for (int i = 1; i < argc; i++) args[k++] = argv[i];
            int rc = plan_set(plan, SYSTEM_LINKER, args, k, envp, target.real, false, true);
            free(args);
            return rc;
        }

        case OC_KIND_SCRIPT: {
            int argc = count_ptrs(argv);
            const char **args = calloc((size_t)argc + 3, sizeof(*args));
            if (args == NULL) return -1;
            size_t k = 0;
            args[k++] = target.interp;
            if (target.interp_arg[0] != '\0') args[k++] = target.interp_arg;
            args[k++] = target.real;
            for (int i = 1; i < argc; i++) args[k++] = argv[i];
            int rc = plan_build_depth(target.interp, (char *const *)args, envp, plan, depth + 1);
            free(args);
            return rc;
        }

        case OC_KIND_GLIBC: {
            const char *loader = getenv("OC_GLIBC_LOADER");
            if (loader == NULL || !is_file(loader)) {
                errno = ENOENT;
                return -1;
            }
            char default_lib[PATH_MAX];
            const char *lib_dir = getenv("OC_GLIBC_LIB_DIR");
            if (lib_dir == NULL || lib_dir[0] == '\0') {
                snprintf(default_lib, sizeof(default_lib), "%s/glibc/lib", oc_prefix());
                lib_dir = default_lib;
            }
            char pathmap[PATH_MAX];
            snprintf(pathmap, sizeof(pathmap), "%s/lib/liboc-pathmap.so", oc_prefix());

            int argc = count_ptrs(argv);
            const char **args = calloc((size_t)argc + 8, sizeof(*args));
            if (args == NULL) return -1;
            size_t k = 0;
            args[k++] = loader;
            args[k++] = "--library-path";
            args[k++] = lib_dir;
            if (is_file(pathmap)) {
                args[k++] = "--preload";
                args[k++] = pathmap;
            }
            args[k++] = target.real;
            if (target.interp_arg[0] != '\0') args[k++] = target.interp_arg;
            for (int i = 1; i < argc; i++) args[k++] = argv[i];
            int rc = plan_set(plan, loader, args, k, envp, target.real, true, false);
            free(args);
            return rc;
        }

        default:
            errno = ENOEXEC;
            return -1;
    }
}

int oc_plan_build(const char *path, char *const argv[], char *const envp[], struct oc_plan *out) {
    if (out == NULL) {
        errno = EINVAL;
        return -1;
    }
    int rc = plan_build_depth(path, argv, envp, out, 0);
    if (rc != 0) oc_plan_free(out);
    return rc;
}

int oc_exec_route(const char *path, char *const argv[], char *const envp[]) {
    struct oc_plan plan;
    if (oc_plan_build(path, argv, envp, &plan) != 0) return -1;
    if (getenv("OCENV_DRY_RUN") != NULL) {
        fprintf(stderr, "ocenv: exec %s", plan.exe);
        for (size_t i = 0; plan.argv != NULL && plan.argv[i] != NULL; i++) {
            fprintf(stderr, " %s", plan.argv[i]);
        }
        fputc('\n', stderr);
        oc_plan_free(&plan);
        return 0;
    }
    syscall(SYS_execve, plan.exe, plan.argv, plan.envp);
    int saved = errno;
    oc_plan_free(&plan);
    errno = saved;
    return -1;
}
