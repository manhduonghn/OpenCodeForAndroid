/*
 * liboc_exec.so -- the bionic W^X exec shim of OpenCode for Android.
 *
 * targetSdk 29+ refuses execve() of app_data_file, which includes every program
 * the user installs in the private prefix. The runtime therefore routes the exec
 * instead of handing the app-data path to the kernel:
 *
 *   bionic ELF / script -> /system/bin/linker64 <program> [args...]
 *   glibc ELF           -> liboc_ld.so --library-path ... --preload pathmap ...
 *   static ELF          -> left to oc-gopatch, which patches and starts it
 *
 * The rules, defaults and environment keys all come from common/oc_contract.h.
 * This file is only the bionic hook layer: inspect once, build the route, call the
 * kernel. It must never be preloaded into a glibc process (liboc-pathmap.so is
 * the glibc counterpart).
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <spawn.h>
#include <stdarg.h>
#include <sys/syscall.h>

#include "../common/oc_contract.h"

extern char **environ;

/* Every heap object owned by one route, so a failed exec leaks nothing. */
struct allocation {
    struct allocation *next;
    void *ptr;
};

struct route {
    const char *executable;
    char **argv;
    char **envp;
    struct allocation *allocs;
    struct oc_env_builder env;
    bool env_owned;
    bool ok;
};

static void *track(struct route *route, void *ptr) {
    if (ptr == NULL) return NULL;
    struct allocation *item = malloc(sizeof(*item));
    if (item == NULL) {
        free(ptr);
        return NULL;
    }
    item->ptr = ptr;
    item->next = route->allocs;
    route->allocs = item;
    return ptr;
}

static char *track_string(struct route *route, const char *text) {
    return track(route, strdup(text));
}

static void route_init(struct route *route) {
    memset(route, 0, sizeof(*route));
}

static void route_release(struct route *route) {
    struct allocation *item = route->allocs;
    while (item != NULL) {
        struct allocation *next = item->next;
        free(item->ptr);
        free(item);
        item = next;
    }
    if (route->env_owned) oc_env_free(&route->env);
    route_init(route);
}

/*
 * execvpe() and posix_spawnp() are declared with nonnull on their path argument,
 * and GCC applies that attribute to these definitions, so a literal NULL compare
 * is -Wnonnull-compare under -Werror. The wrappers still map NULL to ENOENT; the
 * helper hides the test from the attribute.
 */
static bool oc_path_missing(const char *path) {
    return path == NULL || path[0] == '\0';
}

static int count_ptrs(char *const *items) {
    int count = 0;
    while (items != NULL && items[count] != NULL) count++;
    return count;
}

/*
 * Address inside this shared object. dladdr() gives its nativeLibraryDir path
 * even when a caller cleared LD_PRELOAD and OC_EXEC_SHIM before an exec call.
 */
static void shim_address_marker(void) {}

static const char *shim_path(void) {
    static char path[PATH_MAX];
    if (path[0] != '\0') return path;
    Dl_info info;
    if (dladdr((void *)shim_address_marker, &info) != 0 && info.dli_fname != NULL &&
        info.dli_fname[0] == '/' && oc_is_regular(info.dli_fname)) {
        snprintf(path, sizeof(path), "%s", info.dli_fname);
    }
    if (path[0] == '\0') {
        const char *fallback = getenv(OC_ENV_SHIM);
        if (fallback != NULL && fallback[0] == '/' && oc_is_regular(fallback)) {
            snprintf(path, sizeof(path), "%s", fallback);
        }
    }
    return path[0] != '\0' ? path : NULL;
}

/*
 * Build the child environment. A glibc child drops LD_PRELOAD/LD_LIBRARY_PATH:
 * the bionic shim would abort it, and liboc-pathmap.so is passed to ld.so with
 * --preload instead. Every other child gets the shim re-inserted, so a wrapper
 * that cleared LD_PRELOAD still cannot escape the W^X routing.
 *
 * OC_REAL_EXE always belongs to this exec, never to the parent.
 */
static bool build_env(struct route *route, char *const *source, bool glibc,
                      const char *real_exe, bool ensure_shim) {
    route->env_owned = true;
    const char *shim = ensure_shim ? shim_path() : NULL;
    for (int i = 0; source != NULL && source[i] != NULL; i++) {
        const char *entry = source[i];
        if (glibc && (oc_env_entry_is(entry, "LD_PRELOAD") ||
                      oc_env_entry_is(entry, "LD_LIBRARY_PATH"))) {
            continue;
        }
        if (ensure_shim && shim != NULL && oc_env_entry_is(entry, "LD_PRELOAD")) continue;
        if (oc_env_entry_is(entry, OC_ENV_REAL_EXE)) continue;
        if (oc_env_push(&route->env, entry) != 0) return false;
    }
    if (shim != NULL && oc_env_set(&route->env, "LD_PRELOAD", shim) != 0) return false;
    if (real_exe != NULL && oc_env_set(&route->env, OC_ENV_REAL_EXE, real_exe) != 0) {
        return false;
    }
    if (oc_env_reserve(&route->env, 0) != 0) return false;
    route->env.items[route->env.count] = NULL;
    route->envp = route->env.items;
    return true;
}

/* A file the kernel may execute directly: no linker route is needed. */
static struct route plain_route(const char *path, char *const argv[], char *const envp[],
                                bool glibc) {
    struct route route;
    route_init(&route);
    route.executable = path;
    route.argv = (char **)argv;
    if (!build_env(&route, envp, glibc, NULL, !glibc)) {
        route_release(&route);
        return route;
    }
    route.ok = true;
    return route;
}

/*
 * Build the trampoline. `depth` bounds a shebang that names another script;
 * `extra_arg` is the optional argument of the shebang that started this route.
 */
static struct route prepare_route(const char *path, char *const argv[], char *const envp[],
                                  int depth, const char *extra_arg) {
    struct route route;
    route_init(&route);
    route.executable = path;
    route.argv = (char **)argv;
    route.envp = (char **)envp;
    if (path == NULL || argv == NULL || envp == NULL || depth > 2) {
        errno = EFAULT;
        return route;
    }
    if (getenv("OC_EXEC_DISABLE") != NULL) {
        route.ok = true;
        return route;
    }

    char resolved[PATH_MAX];
    const char *target = realpath(path, resolved) != NULL ? resolved : path;

    /* The glibc loader lives in nativeLibraryDir, outside the app-data tree. */
    if (oc_is_glibc_loader(path) || oc_is_glibc_loader(target)) {
        return plain_route(path, argv, envp, true);
    }
    if (!oc_needs_linker_trampoline(path) && !oc_needs_linker_trampoline(target)) {
        return plain_route(path, argv, envp, false);
    }

    struct oc_target info;
    oc_inspect_target(target, &info);
    if (info.kind == OC_TARGET_PLAIN) {
        /* Static ET_EXEC: Android's linker cannot load it. Leave it to the
         * caller (oc-gopatch patches the supported cases). */
        return plain_route(path, argv, envp, false);
    }

    if (info.kind == OC_TARGET_SCRIPT) {
        /*
         * interpreter [shebang-arg] script [args...]. The script path, not the
         * caller's argv[0], is what the kernel passes to an interpreter.
         */
        int argc = count_ptrs(argv);
        char **next = calloc((size_t)argc + 4, sizeof(char *));
        if (track(&route, next) == NULL) {
            errno = ENOMEM;
            return route;
        }
        char *script = track_string(&route, path);
        if (script == NULL) {
            errno = ENOMEM;
            route_release(&route);
            return route;
        }
        int k = 0;
        next[k++] = (char *)info.interpreter;
        next[k++] = script;
        for (int i = 1; i < argc; i++) next[k++] = argv[i];
        next[k] = NULL;

        struct route inner = prepare_route(info.interpreter, next, envp, depth + 1,
                                           info.interp_arg[0] != '\0' ? info.interp_arg
                                                                     : NULL);
        /*
         * Join the two allocation lists before the inner route is returned. The
         * parent owns the interpreter argv, the child owns its trampoline, and a
         * failed route still has to free both at the top-level caller.
         */
        struct allocation *tail = route.allocs;
        while (tail != NULL && tail->next != NULL) tail = tail->next;
        if (tail != NULL) {
            tail->next = inner.allocs;
        } else {
            inner.allocs = route.allocs;
        }
        route.allocs = NULL;
        route_release(&route);
        return inner;
    }

    bool glibc = info.kind == OC_TARGET_GLIBC || oc_is_glibc_loader(target);
    int argc = count_ptrs(argv);
    char **next = calloc((size_t)argc + 12, sizeof(char *));
    if (track(&route, next) == NULL) {
        errno = ENOMEM;
        return route;
    }
    int k = 0;

    if (glibc) {
        char loader[PATH_MAX];
        if (oc_find_loader(loader, sizeof(loader)) != 0) {
            errno = ENOENT;
            route_release(&route);
            return route;
        }
        char libpath[PATH_MAX];
        if (oc_library_path(libpath, sizeof(libpath)) != 0) {
            errno = ENAMETOOLONG;
            route_release(&route);
            return route;
        }
        char pathmap[PATH_MAX];
        bool have_pathmap = oc_pathmap_path(pathmap, sizeof(pathmap)) == 0 &&
                            oc_is_regular(pathmap);

        char *loader_copy = track_string(&route, loader);
        char *libpath_copy = track_string(&route, libpath);
        if (loader_copy == NULL || libpath_copy == NULL) {
            errno = ENOMEM;
            route_release(&route);
            return route;
        }
        next[k++] = loader_copy;
        if (argc > 0 && argv[0] != NULL && strcmp(argv[0], path) != 0 &&
            oc_loader_supports_argv0(loader)) {
            next[k++] = (char *)"--argv0";
            next[k++] = argv[0];
        }
        next[k++] = (char *)"--library-path";
        next[k++] = libpath_copy;
        if (have_pathmap) {
            char *pathmap_copy = track_string(&route, pathmap);
            if (pathmap_copy == NULL) {
                errno = ENOMEM;
                route_release(&route);
                return route;
            }
            next[k++] = (char *)"--preload";
            next[k++] = pathmap_copy;
        }
        next[k++] = (char *)path;
        if (extra_arg != NULL) next[k++] = (char *)extra_arg;
        for (int i = 1; i < argc; i++) next[k++] = argv[i];
        next[k] = NULL;
        /*
         * OC_REAL_EXE only describes a process started through the preload. Without
         * pathmap the glibc child has no /proc/self/exe translation, so a value
         * would be a stale lie inherited by its children.
         */
        if (!build_env(&route, envp, true, have_pathmap ? path : NULL, false)) {
            route_release(&route);
            return route;
        }
        route.executable = loader_copy;
    } else {
        /*
         * execve() runs linker64, so the program path must be argv[1]; the
         * linker then uses it as argv[0] of the program. A bionic child never
         * loads pathmap, so it must not inherit an OC_REAL_EXE from the parent.
         */
        next[k++] = (char *)OC_SYSTEM_LINKER;
        next[k++] = (char *)path;
        if (extra_arg != NULL) next[k++] = (char *)extra_arg;
        for (int i = 1; i < argc; i++) next[k++] = argv[i];
        next[k] = NULL;
        if (!build_env(&route, envp, false, NULL, true)) {
            route_release(&route);
            return route;
        }
        route.executable = OC_SYSTEM_LINKER;
    }
    route.argv = next;
    route.ok = true;
    return route;
}

static int run_route(const char *path, char *const argv[], char *const envp[]) {
    struct route route = prepare_route(path, argv, envp, 0, NULL);
    if (!route.ok) {
        int saved = errno;
        route_release(&route);
        errno = saved;
        return -1;
    }
    int result = (int)syscall(SYS_execve, route.executable, route.argv, route.envp);
    int saved = errno;
    route_release(&route);
    errno = saved;
    return result;
}

__attribute__((visibility("default")))
int execve(const char *path, char *const argv[], char *const envp[]) {
    return run_route(path, argv, envp);
}

__attribute__((visibility("default")))
int execv(const char *path, char *const argv[]) { return execve(path, argv, environ); }

__attribute__((visibility("default")))
int execvp(const char *path, char *const argv[]) { return execvpe(path, argv, environ); }

__attribute__((visibility("default")))
int execvpe(const char *name, char *const argv[], char *const envp[]) {
    if (oc_path_missing(name)) {
        errno = ENOENT;
        return -1;
    }
    if (strchr(name, '/') != NULL) return execve(name, argv, envp);

    char fallback[PATH_MAX];
    const char *path = getenv("PATH");
    if (path == NULL || path[0] == '\0') {
        if (oc_default_path(fallback, sizeof(fallback)) != 0) {
            errno = ENAMETOOLONG;
            return -1;
        }
        path = fallback;
    }
    char *copy = strdup(path);
    if (copy == NULL) {
        errno = ENOMEM;
        return -1;
    }
    char *save = NULL;
    bool saw_eacces = false;
    for (char *dir = strtok_r(copy, ":", &save); dir != NULL;
         dir = strtok_r(NULL, ":", &save)) {
        char candidate[PATH_MAX];
        snprintf(candidate, sizeof(candidate), "%s/%s", dir[0] == '\0' ? "." : dir, name);
        execve(candidate, argv, envp);
        switch (errno) {
        case EACCES:
            saw_eacces = true;
            break;
        case EISDIR:
        case ELOOP:
        case ENAMETOOLONG:
        case ENOENT:
        case ENOTDIR:
            break;
        case ENOEXEC: {
            /* A file without a shebang: run it with the prefix shell. */
            char *script_argv[count_ptrs(argv) + 3];
            int k = 0;
            script_argv[k++] = argv[0];
            script_argv[k++] = candidate;
            for (int i = 1; argv[i] != NULL; i++) script_argv[k++] = argv[i];
            script_argv[k] = NULL;
            char shell[PATH_MAX];
            if (oc_join(shell, sizeof(shell), oc_prefix(), "bin/sh") != 0 ||
                !oc_is_executable(shell)) {
                snprintf(shell, sizeof(shell), "%s", "/system/bin/sh");
            }
            execve(shell, script_argv, envp);
            free(copy);
            if (saw_eacces) errno = EACCES;
            return -1;
        }
        default:
            free(copy);
            if (saw_eacces) errno = EACCES;
            return -1;
        }
    }
    free(copy);
    if (saw_eacces) errno = EACCES;
    return -1;
}

static int exec_variants(const char *path, const char *arg0, va_list ap, bool use_env,
                         bool search_path) {
    size_t count = 1;
    va_list counter;
    va_copy(counter, ap);
    while (va_arg(counter, char *) != NULL) count++;
    va_end(counter);

    char **argv = calloc(count + 1, sizeof(char *));
    if (argv == NULL) {
        errno = ENOMEM;
        return -1;
    }
    argv[0] = (char *)arg0;
    for (size_t i = 1; i < count; i++) argv[i] = va_arg(ap, char *);
    char **envp = environ;
    if (use_env) {
        (void)va_arg(ap, char *); /* the NULL that terminates the varargs */
        envp = va_arg(ap, char **);
    }
    int result = search_path ? execvp(path, argv) : execve(path, argv, envp);
    int saved = errno;
    free(argv);
    errno = saved;
    return result;
}

__attribute__((visibility("default")))
int execl(const char *path, const char *arg0, ...) {
    va_list ap;
    va_start(ap, arg0);
    int result = exec_variants(path, arg0, ap, false, false);
    va_end(ap);
    return result;
}

__attribute__((visibility("default")))
int execle(const char *path, const char *arg0, ...) {
    va_list ap;
    va_start(ap, arg0);
    int result = exec_variants(path, arg0, ap, true, false);
    va_end(ap);
    return result;
}

__attribute__((visibility("default")))
int execlp(const char *path, const char *arg0, ...) {
    va_list ap;
    va_start(ap, arg0);
    int result = exec_variants(path, arg0, ap, false, true);
    va_end(ap);
    return result;
}

__attribute__((visibility("default")))
int fexecve(int fd, char *const argv[], char *const envp[]) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
    execve(path, argv, envp);
    if (errno == ENOENT) errno = EBADF;
    return -1;
}

__attribute__((visibility("default")))
int posix_spawn(pid_t *pid, const char *path, const posix_spawn_file_actions_t *actions,
                const posix_spawnattr_t *attr, char *const argv[], char *const envp[]) {
    static int (*real_spawn)(pid_t *, const char *, const posix_spawn_file_actions_t *,
                             const posix_spawnattr_t *, char *const[], char *const[]);
    if (real_spawn == NULL) {
        real_spawn = dlsym(RTLD_NEXT, "posix_spawn");
        if (real_spawn == NULL) {
            errno = ENOSYS;
            return -1;
        }
    }
    struct route route = prepare_route(path, argv, envp, 0, NULL);
    if (!route.ok) {
        route_release(&route);
        return -1;
    }
    int result = real_spawn(pid, route.executable, actions, attr, route.argv, route.envp);
    int saved = errno;
    route_release(&route);
    errno = saved;
    return result;
}

__attribute__((visibility("default")))
int posix_spawnp(pid_t *pid, const char *path, const posix_spawn_file_actions_t *actions,
                 const posix_spawnattr_t *attr, char *const argv[], char *const envp[]) {
    if (oc_path_missing(path)) {
        errno = ENOENT;
        return -1;
    }
    if (strchr(path, '/') == NULL) {
        char fallback[PATH_MAX];
        const char *search = getenv("PATH");
        if (search == NULL || search[0] == '\0') {
            if (oc_default_path(fallback, sizeof(fallback)) != 0) {
                errno = ENAMETOOLONG;
                return -1;
            }
            search = fallback;
        }
        char *copy = strdup(search);
        if (copy == NULL) {
            errno = ENOMEM;
            return -1;
        }
        char *save = NULL;
        char *found = NULL;
        for (char *dir = strtok_r(copy, ":", &save); dir != NULL;
             dir = strtok_r(NULL, ":", &save)) {
            char candidate[PATH_MAX];
            snprintf(candidate, sizeof(candidate), "%s/%s", dir[0] == '\0' ? "." : dir, path);
            if (access(candidate, X_OK) == 0) {
                found = strdup(candidate);
                break;
            }
        }
        free(copy);
        if (found == NULL) {
            errno = ENOENT;
            return -1;
        }
        int result = posix_spawn(pid, found, actions, attr, argv, envp);
        int saved = errno;
        free(found);
        errno = saved;
        return result;
    }
    return posix_spawn(pid, path, actions, attr, argv, envp);
}
