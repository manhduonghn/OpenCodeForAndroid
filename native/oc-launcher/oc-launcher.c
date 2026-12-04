/*
 * oc-launcher.c -- the bionic entry point for the installed OpenCode CLI.
 *
 * The launcher itself is extracted from the APK so Android can start it, but the
 * program it has to run is a glibc build living in the writable prefix. Android's
 * linker cannot load ld-linux, and targetSdk 29+ refuses to execve() app-data
 * files, so the launcher builds the loader trampoline:
 *
 *   <APK nativeLibraryDir>/liboc_ld.so
 *       --preload <prefix>/lib/liboc-pathmap.so
 *       --argv0 <name>
 *       --library-path <prefix>/lib:<prefix>/glibc/lib
 *       <real OpenCode binary> [args...]
 *
 * The real binary is whatever $HOME/.opencode/bin/opencode points at, i.e. the
 * currently installed build under $HOME/.opencode/installed/. The launcher never
 * patches that file: updating the CLI only replaces the symlink target.
 *
 * Every path, name and environment key comes from common/oc_contract.h. The
 * contract gives OC_PREFIX/OC_USER_HOME precedence over the Termux PREFIX/HOME
 * hints, and the launcher re-exports the resolved values so the glibc process
 * and all of its children agree with the app.
 */
#define _GNU_SOURCE
#include <stdarg.h>
#include <sys/syscall.h>

#include "../common/oc_contract.h"

extern char **environ;

static void die(const char *fmt, ...) {
    va_list ap;
    fprintf(stderr, "opencode: ");
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fputc('\n', stderr);
    exit(127);
}

/*
 * Build the environment of the loader. LD_PRELOAD/LD_LIBRARY_PATH belong to the
 * bionic world and would abort the glibc loader; pathmap is passed with
 * --preload instead. The contract keys are rewritten rather than inherited so a
 * stale loader from a previous APK update cannot survive this launch.
 */
static void build_environment(struct oc_env_builder *env, const char *prefix,
                              const char *home, const char *loader,
                              const char *real_bin) {
    static const char *const drop[] = {
        "LD_PRELOAD", "LD_LIBRARY_PATH", OC_ENV_REAL_EXE, OC_ENV_PREFIX,
        OC_ENV_HOME, OC_ENV_LOADER, OC_ENV_LIB_DIR,
    };
    if (oc_env_copy(env, environ, drop, sizeof(drop) / sizeof(drop[0])) != 0 ||
        oc_env_set(env, OC_ENV_PREFIX, prefix) != 0 ||
        oc_env_set(env, OC_ENV_HOME, home) != 0 ||
        /* Only a route through pathmap may claim a different /proc/self/exe. */
        (real_bin != NULL && oc_env_set(env, OC_ENV_REAL_EXE, real_bin) != 0) ||
        oc_env_set(env, OC_ENV_LOADER, loader) != 0) {
        die("out of memory");
    }

    char glibc_dir[PATH_MAX];
    if (oc_glibc_lib_dir(glibc_dir, sizeof(glibc_dir)) == 0) {
        if (oc_env_set(env, OC_ENV_LIB_DIR, glibc_dir) != 0) die("out of memory");
    }
    if (oc_env_reserve(env, 0) != 0) die("out of memory");
    env->items[env->count] = NULL;
}

int main(int argc, char **argv) {
    (void)argc;
    const char *prefix = oc_prefix();
    const char *home = oc_home();

    char link_path[PATH_MAX];
    if (oc_join(link_path, sizeof(link_path), home, ".opencode/bin/opencode") != 0) {
        die("the home path is too long (%s)", home);
    }

    /* Resolve the installation symlink; an older layout may use a real file. */
    char real_bin[PATH_MAX];
    if (realpath(link_path, real_bin) == NULL) {
        if (!oc_is_regular(link_path)) {
            die("OpenCode is not installed (%s is missing). Open the app to install it.",
                link_path);
        }
        size_t length = strlen(link_path);
        if (length + 1 > sizeof(real_bin)) die("the install path is too long (%s)", link_path);
        memcpy(real_bin, link_path, length + 1);
    }
    if (!oc_is_regular(real_bin)) {
        die("The OpenCode binary was not found (%s). Open the app to install it.", real_bin);
    }

    char loader[PATH_MAX];
    if (oc_find_loader(loader, sizeof(loader)) != 0) {
        die("The glibc loader was not found in %s/glibc/lib. Open the app to repair the runtime.",
            prefix);
    }

    char pathmap[PATH_MAX];
    int have_pathmap =
        oc_pathmap_path(pathmap, sizeof(pathmap)) == 0 && oc_is_regular(pathmap);

    char libpath[PATH_MAX];
    if (oc_library_path(libpath, sizeof(libpath)) != 0) {
        die("the library path is too long for %s", prefix);
    }

    int want_argv0 = oc_loader_supports_argv0(loader);
    const char *arg0 = (argv != NULL && argv[0] != NULL) ? argv[0] : "opencode";

    int rest = 0;
    while (argv != NULL && argv[rest + 1] != NULL) rest++;

    size_t needed = (size_t)rest + 9;
    char **next = calloc(needed, sizeof(char *));
    if (next == NULL) die("out of memory");

    size_t k = 0;
    next[k++] = loader;
    if (have_pathmap) {
        next[k++] = (char *)"--preload";
        next[k++] = pathmap;
    }
    if (want_argv0) {
        next[k++] = (char *)"--argv0";
        next[k++] = (char *)arg0;
    }
    next[k++] = (char *)"--library-path";
    next[k++] = libpath;
    next[k++] = real_bin;
    for (int i = 1; i <= rest; i++) next[k++] = argv[i];
    next[k] = NULL;

    struct oc_env_builder env = {0};
    build_environment(&env, prefix, home, loader, have_pathmap ? real_bin : NULL);

    oc_keep_semaphore_fd();

    /*
     * A raw syscall, not execve(): if this launcher was itself started with the
     * bionic exec shim preloaded, the shim would rewrite the loader route and
     * drop OC_REAL_EXE from the environment that was just built.
     */
    syscall(SYS_execve, loader, next, env.items);
    fprintf(stderr, "opencode: could not start %s: %s\n", loader, strerror(errno));

    oc_env_free(&env);
    free(next);
    return 127;
}
