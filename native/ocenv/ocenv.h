/*
 * ocenv -- the single runtime environment of OpenCode for Android.
 *
 * One core answers three questions for every process:
 *   1. which environment does it get,
 *   2. which executable is really started, and
 *   3. how are app-data files executed under targetSdk 36 (W^X).
 *
 * The same translation unit is compiled into two artifacts:
 *   - libocenv.so          PIE multicall executable (applets + PATH bridge),
 *   - libocenv_preload.so  bionic LD_PRELOAD shim (exec/posix_spawn hooks
 *                          and /proc/self/exe virtualisation).
 *
 * Keeping both on this header is deliberate: a route planned by the
 * executable and a route planned by the preload can never diverge.
 */
#ifndef OCENV_H
#define OCENV_H

#include <limits.h>
#include <stdbool.h>
#include <stddef.h>

#ifndef PATH_MAX
#define PATH_MAX 4096
#endif

/* The kind of a file as far as execution is concerned. */
enum oc_kind {
    OC_KIND_MISSING = 0,
    OC_KIND_PASSTHROUGH, /* /system, /apex, /vendor, nativeLibraryDir */
    OC_KIND_BIONIC,      /* dynamic ELF, PT_INTERP=/system/bin/linker64 */
    OC_KIND_STATIC,      /* ELF without PT_INTERP (ET_EXEC) */
    OC_KIND_SCRIPT,      /* #! interpreter script */
    OC_KIND_GLIBC,       /* legacy glibc ELF, only when a loader is configured */
};

struct oc_target {
    enum oc_kind kind;
    char real[PATH_MAX];       /* resolved path of the program */
    char interp[PATH_MAX];     /* interpreter for OC_KIND_SCRIPT */
    char interp_arg[PATH_MAX]; /* optional shebang argument */
};

/*
 * A fully planned execution: what to execve(), the exact argv and envp, and
 * an optional descriptor that must stay open for `/proc/self/fd/N` (static
 * binaries live in a memfd). `oc_plan_build` never execs, which makes the
 * router testable and lets posix_spawn reuse it.
 */
struct oc_plan {
    char exe[PATH_MAX];
    char **argv;
    char **envp;
    int keep_fd;
};

/* Environment vector with stable KEY=VALUE ownership. */
typedef struct {
    char **items;
    size_t count;
    size_t cap;
} oc_env;

void oc_env_init(oc_env *env);
void oc_env_free(oc_env *env);
int oc_env_from(oc_env *env, char *const base[]);
int oc_env_set(oc_env *env, const char *key, const char *value);
int oc_env_unset(oc_env *env, const char *key);
const char *oc_env_get(const oc_env *env, const char *key);
/* Transfers ownership of the NULL-terminated vector to the caller. */
char **oc_env_take(oc_env *env);

/*
 * Apply the runtime contract to a child environment:
 *   - optionally strip LD_PRELOAD/LD_LIBRARY_PATH (glibc/static targets),
 *   - optionally install this preload for bionic children,
 *   - always rewrite OC_REAL_EXE so /proc/self/exe stays truthful.
 */
int oc_env_ensure_shim(oc_env *env, const char *real_exe, bool strip_loader, bool ensure_shim);

/* Canonical variables (PREFIX, HOME, TMPDIR, PATH, TLS, git, caches). */
int oc_env_defaults(oc_env *env, const char *prefix, const char *home);

/* Identity of the sandbox, from OC_PREFIX/OC_USER_HOME or the build default. */
const char *oc_prefix(void);
const char *oc_home(void);

/* Absolute path of libocenv_preload.so, or NULL when it cannot be found. */
const char *oc_shim_path(void);

/* Files that the kernel can execve() without W^X routing. */
bool oc_is_passthrough_path(const char *path);

/* Classify a file. Returns 0 on success, -1 with errno set. */
int oc_classify(const char *path, struct oc_target *out);

/* Resolve `name` (with or without '/') to an executable, never this binary. */
int oc_find_in_path(const char *name, char *out, size_t out_size);

/* Plan / execute. Both return -1 with errno set on failure. */
int oc_plan_build(const char *path, char *const argv[], char *const envp[], struct oc_plan *out);
void oc_plan_free(struct oc_plan *plan);
int oc_exec_route(const char *path, char *const argv[], char *const envp[]);

#endif /* OCENV_H */
