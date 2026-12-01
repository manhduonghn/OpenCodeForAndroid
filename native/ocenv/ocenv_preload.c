/*
 * libocenv_preload.so -- the only LD_PRELOAD of the runtime.
 *
 * It does two jobs and nothing else:
 *   1. every exec/spawn goes through oc_plan_build(), so W^X, shebangs and
 *      PATH lookups behave the same as `ocenv exec`;
 *   2. while a program runs through /system/bin/linker64, readlink of
 *      /proc/self/exe returns OC_REAL_EXE instead of the linker.
 *
 * It is bionic-only. glibc and static targets get it stripped by the router
 * before they are started.
 */
#define _GNU_SOURCE
#include "ocenv.h"

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

extern char **environ;

static bool is_self_exe(const char *path) {
    return path != NULL && (strcmp(path, "/proc/self/exe") == 0 ||
                            strcmp(path, "/proc/thread-self/exe") == 0);
}

static const char *fake_exe(void) {
    const char *value = getenv("OC_REAL_EXE");
    return (value != NULL && value[0] != '\0') ? value : NULL;
}

/* ------------------------------------------------------ /proc/self/exe */

typedef ssize_t (*readlink_fn)(const char *, char *, size_t);
typedef ssize_t (*readlinkat_fn)(int, const char *, char *, size_t);

/* dlsym() itself can touch /proc/self/exe on some loaders. Never recurse
 * through the resolver while the real symbol is being looked up. */
static bool resolving_symbol;

ssize_t readlink(const char *path, char *buf, size_t size) {
    const char *fake = is_self_exe(path) ? fake_exe() : NULL;
    if (fake != NULL) {
        size_t n = strlen(fake);
        if (n > size) n = size;
        memcpy(buf, fake, n);
        return (ssize_t)n;
    }
    static readlink_fn real;
    if (real == NULL && !resolving_symbol) {
        resolving_symbol = true;
        real = (readlink_fn)dlsym(RTLD_NEXT, "readlink");
        resolving_symbol = false;
    }
    if (real == NULL) {
        errno = ENOSYS;
        return -1;
    }
    return real(path, buf, size);
}

ssize_t readlinkat(int dirfd, const char *path, char *buf, size_t size) {
    const char *fake = (path != NULL && path[0] == '/' && is_self_exe(path)) ? fake_exe() : NULL;
    if (fake != NULL) {
        size_t n = strlen(fake);
        if (n > size) n = size;
        memcpy(buf, fake, n);
        return (ssize_t)n;
    }
    static readlinkat_fn real;
    if (real == NULL && !resolving_symbol) {
        resolving_symbol = true;
        real = (readlinkat_fn)dlsym(RTLD_NEXT, "readlinkat");
        resolving_symbol = false;
    }
    if (real == NULL) {
        errno = ENOSYS;
        return -1;
    }
    return real(dirfd, path, buf, size);
}

/* ------------------------------------------------------------- exec hooks */

int execve(const char *path, char *const argv[], char *const envp[]) {
    if (getenv("OCENV_DISABLE") != NULL) {
        return (int)syscall(SYS_execve, path, argv, envp);
    }
    return oc_exec_route(path, argv, envp);
}

int execv(const char *path, char *const argv[]) {
    return execve(path, argv, environ);
}

static int exec_search(const char *name, char *const argv[], char *const envp[]) {
    if (name == NULL) {
        errno = ENOENT;
        return -1;
    }
    if (strchr(name, '/') != NULL) return execve(name, argv, envp);
    char resolved[PATH_MAX];
    if (!oc_find_in_path(name, resolved, sizeof(resolved))) {
        errno = ENOENT;
        return -1;
    }
    return execve(resolved, argv, envp);
}

int execvp(const char *name, char *const argv[]) {
    return exec_search(name, argv, environ);
}

int execvpe(const char *name, char *const argv[], char *const envp[]) {
    return exec_search(name, argv, envp);
}

/* ------------------------------------------------------------- spawn hooks */

typedef int (*spawn_fn)(pid_t *, const char *, const posix_spawn_file_actions_t *,
                        const posix_spawnattr_t *, char *const[], char *const[]);

static spawn_fn real_spawn(void) {
    static spawn_fn fn;
    if (fn == NULL) fn = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawn");
    return fn;
}

int posix_spawn(pid_t *pid, const char *path, const posix_spawn_file_actions_t *actions,
                const posix_spawnattr_t *attr, char *const argv[], char *const envp[]) {
    spawn_fn spawn = real_spawn();
    if (spawn == NULL) return ENOSYS;
    if (getenv("OCENV_DISABLE") != NULL) return spawn(pid, path, actions, attr, argv, envp);

    struct oc_plan plan;
    if (oc_plan_build(path, argv, envp, &plan) != 0) return errno;
    int rc = spawn(pid, plan.exe, actions, attr, plan.argv, plan.envp);
    oc_plan_free(&plan);
    return rc;
}

int posix_spawnp(pid_t *pid, const char *name, const posix_spawn_file_actions_t *actions,
                 const posix_spawnattr_t *attr, char *const argv[], char *const envp[]) {
    spawn_fn spawn = real_spawn();
    if (spawn == NULL) return ENOSYS;
    if (getenv("OCENV_DISABLE") != NULL) {
        static int (*real_p)(pid_t *, const char *, const posix_spawn_file_actions_t *,
                             const posix_spawnattr_t *, char *const[], char *const[]);
        if (real_p == NULL) real_p = (int (*)(pid_t *, const char *,
                                              const posix_spawn_file_actions_t *,
                                              const posix_spawnattr_t *, char *const[],
                                              char *const[]))dlsym(RTLD_NEXT, "posix_spawnp");
        if (real_p == NULL) return ENOSYS;
        return real_p(pid, name, actions, attr, argv, envp);
    }
    char resolved[PATH_MAX];
    if (strchr(name, '/') != NULL) {
        snprintf(resolved, sizeof(resolved), "%s", name);
    } else if (!oc_find_in_path(name, resolved, sizeof(resolved))) {
        return ENOENT;
    }
    return posix_spawn(pid, resolved, actions, attr, argv, envp);
}
