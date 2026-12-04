/*
 * oc-run.c -- the generic exec entry point of OpenCode for Android.
 *
 * A shell script in $PREFIX/bin cannot be executed with targetSdk 36: it lives
 * in app_data_file. This bionic PIE does, so the installer replaces the script
 * with a symlink to liboc_ocrun.so inside nativeLibraryDir. The wrapper opens
 * the static Go patcher next to itself and lets it choose the route:
 *
 *   glibc ELF  -> APK liboc_ld.so + --preload pathmap + --library-path
 *   bionic ELF -> /system/bin/linker64
 *   static ELF -> patched copy in a memfd
 *   script     -> the interpreter, routed again
 *
 * The generated PATH contains one symlink per prefix executable, all pointing at
 * this wrapper. When argv[0] is not "oc-run", its basename selects the real
 * program in $PREFIX/bin. That is what gives Go programs (which issue raw
 * execve syscalls that LD_PRELOAD cannot see) the same routing.
 *
 * The static patcher cannot load LD_PRELOAD, but its children inherit the
 * environment exported here, so dynamic children keep using the bionic shim.
 */
#define _GNU_SOURCE
#include <sys/syscall.h>

#include "../common/oc_contract.h"

extern char **environ;

static void set_default(const char *name, const char *value) {
    const char *current = getenv(name);
    if (current == NULL || current[0] == '\0') setenv(name, value, 1);
}

static const char *base_name(const char *path) {
    const char *slash = strrchr(path, '/');
    return slash == NULL ? path : slash + 1;
}

int main(int argc, char **argv) {
    char self[PATH_MAX];
    if (oc_self_dir(self, sizeof(self)) != 0) {
        fprintf(stderr, "oc-run: cannot find the APK native library directory\n");
        return 127;
    }

    char patcher[PATH_MAX];
    char shim[PATH_MAX];
    char loader[PATH_MAX];
    if (oc_join(patcher, sizeof(patcher), self, OC_LIB_GOPATCH) != 0 ||
        oc_join(shim, sizeof(shim), self, OC_LIB_EXEC) != 0 ||
        oc_join(loader, sizeof(loader), self, OC_LIB_LOADER) != 0) {
        fprintf(stderr, "oc-run: native library path is too long\n");
        return 127;
    }

    const char *prefix = oc_prefix();
    const char *home = oc_home();
    set_default(OC_ENV_PREFIX, prefix);
    set_default(OC_ENV_HOME, home);
    set_default(OC_ENV_SHIM, shim);

    char glibc_dir[PATH_MAX];
    if (oc_join(glibc_dir, sizeof(glibc_dir), prefix, "glibc/lib") == 0) {
        set_default(OC_ENV_LIB_DIR, glibc_dir);
    }

    /*
     * A glibc server strips LD_LIBRARY_PATH, and its bionic children do not read
     * a shell profile. Prepend the prefix lib so a bionic child can still resolve
     * its DT_NEEDED libraries. The value is harmless for scripts; oc-gopatch
     * removes it again before it starts a glibc target.
     */
    char lib_dir[PATH_MAX];
    if (oc_join(lib_dir, sizeof(lib_dir), prefix, "lib") == 0) {
        oc_prepend_library_path(lib_dir);
    }

    /* Always prefer the APK loader; the prefix copy is app_data_file. */
    if (oc_is_executable(loader)) setenv(OC_ENV_LOADER, loader, 1);
    if (oc_is_executable(shim)) setenv("LD_PRELOAD", shim, 1);

    /*
     * A symlink in the generated wrapper directory invokes us under the name of
     * the real program. Resolve it inside $PREFIX/bin instead of using PATH: the
     * wrapper directory is first in PATH, so a lookup would find this PIE again.
     * `oc-run` itself keeps the "oc-run COMMAND" behaviour.
     */
    const char *called = base_name(argv[0]);
    int wrapper_mode = strcmp(called, "oc-run") != 0 && strcmp(called, OC_LIB_OCRUN) != 0;
    char command_path[PATH_MAX];
    const char *command = NULL;
    int first_arg = 1;
    if (wrapper_mode) {
        char bin_dir[PATH_MAX];
        if (oc_join(bin_dir, sizeof(bin_dir), prefix, "bin") != 0 ||
            oc_join(command_path, sizeof(command_path), bin_dir, called) != 0) {
            fprintf(stderr, "oc-run: command path is too long\n");
            return 127;
        }
        if (access(command_path, F_OK) != 0) {
            fprintf(stderr, "oc-run: %s is not installed in the prefix\n", called);
            return 127;
        }
        command = command_path;
    } else {
        if (argc < 2) {
            fprintf(stderr, "oc-run: no command given\n");
            return 127;
        }
        command = argv[1];
        first_arg = 2;
    }

    if (oc_is_executable(patcher)) {
        size_t need = (size_t)argc + 5;
        char **next = calloc(need, sizeof(char *));
        if (next == NULL) return 125;
        size_t k = 0;
        next[k++] = patcher;
        next[k++] = (char *)"run";
        next[k++] = (char *)"--";
        next[k++] = (char *)command;
        for (int i = first_arg; i < argc; i++) next[k++] = argv[i];
        next[k] = NULL;
        /*
         * A raw syscall: a live LD_PRELOAD shim intercepts execv() and fails this
         * static patcher, after which the linker route would hand a script to the
         * Android linker. The patcher needs no shim; its children inherit
         * LD_PRELOAD from the unchanged environ and keep the normal routing.
         */
        syscall(SYS_execve, patcher, next, environ);
        free(next);
    }

    /* No patcher: prefer the system linker, which can map app-data files. */
    size_t need = (size_t)argc + 4;
    char **next = calloc(need, sizeof(char *));
    if (next == NULL) return 125;
    size_t k = 0;
    next[k++] = (char *)OC_SYSTEM_LINKER;
    next[k++] = (char *)command;
    for (int i = first_arg; i < argc; i++) next[k++] = argv[i];
    next[k] = NULL;
    syscall(SYS_execve, OC_SYSTEM_LINKER, next, environ);
    free(next);

    /* Host tests (and devices without the linker) still need a normal exec. */
    if (wrapper_mode) {
        /*
         * PATH would find this wrapper again, so use the resolved prefix file.
         * A raw syscall keeps a live shim from rewriting this last resort, which
         * is also the host-test route (there is no /system/bin/linker64).
         */
        size_t count = (size_t)argc + 2;
        char **fallback = calloc(count, sizeof(char *));
        if (fallback == NULL) return 125;
        fallback[0] = (char *)command;
        for (int i = 1; i < argc; i++) fallback[i] = argv[i];
        fallback[argc] = NULL;
        syscall(SYS_execve, command, fallback, environ);
        free(fallback);
    } else {
        execvp(argv[1], argv + 1);
    }
    fprintf(stderr, "oc-run: cannot start %s\n", command);
    return 127;
}
