/*
 * oc-rg.c -- the ripgrep entry point for targetSdk 36.
 *
 * OpenCode (a glibc process) execs its configured ripgrep binary directly. A
 * binary or script under $PREFIX is app_data_file and cannot be execve'd with
 * targetSdk 29+. The installer therefore points the ripgrep cache entry at this
 * APK library, and the wrapper starts $PREFIX/bin/rg through Android's system
 * linker. The linker mmap()s the app-data ELF without execve().
 *
 * The contract gives the bionic shim and the APK loader to the ripgrep process:
 * a bionic ripgrep can then start prefix programs itself, and a glibc child still
 * finds the relocated loader.
 */
#define _GNU_SOURCE
#include <sys/syscall.h>

#include "../common/oc_contract.h"

extern char **environ;

static void set_default(const char *name, const char *value) {
    const char *current = getenv(name);
    if (current == NULL || current[0] == '\0') setenv(name, value, 1);
}

int main(int argc, char **argv) {
    const char *prefix = oc_prefix();
    const char *home = oc_home();
    set_default(OC_ENV_PREFIX, prefix);
    set_default(OC_ENV_HOME, home);
    // This process is bionic; a stale OC_REAL_EXE belongs to the glibc parent's
    // loader route and must not describe the ripgrep process.
    unsetenv(OC_ENV_REAL_EXE);

    char self[PATH_MAX];
    if (oc_self_dir(self, sizeof(self)) != 0) return 127;

    char shim[PATH_MAX];
    char loader[PATH_MAX];
    if (oc_join(shim, sizeof(shim), self, OC_LIB_EXEC) != 0 ||
        oc_join(loader, sizeof(loader), self, OC_LIB_LOADER) != 0) {
        return 127;
    }
    if (oc_is_executable(shim)) {
        setenv("LD_PRELOAD", shim, 1);
        setenv(OC_ENV_SHIM, shim, 1);
    }
    if (oc_is_executable(loader)) setenv(OC_ENV_LOADER, loader, 1);

    char glibc_dir[PATH_MAX];
    if (oc_join(glibc_dir, sizeof(glibc_dir), prefix, "glibc/lib") == 0) {
        set_default(OC_ENV_LIB_DIR, glibc_dir);
    }

    /*
     * The glibc server strips LD_LIBRARY_PATH before it starts ld-linux, so the
     * cache entry it execs has none. The prefix ripgrep is a bionic Termux build
     * with DT_NEEDED libraries in $PREFIX/lib; rebuild the path before the linker
     * loads it.
     */
    char lib_dir[PATH_MAX];
    if (oc_join(lib_dir, sizeof(lib_dir), prefix, "lib") == 0) {
        oc_prepend_library_path(lib_dir);
    }

    char binary[PATH_MAX];
    if (oc_join(binary, sizeof(binary), prefix, "bin/rg") != 0) return 127;
    if (!oc_is_regular(binary)) {
        fprintf(stderr, "oc-rg: missing %s\n", binary);
        return 127;
    }

    char **next = calloc((size_t)argc + 3, sizeof(char *));
    if (next == NULL) return 125;
    next[0] = (char *)OC_SYSTEM_LINKER;
    next[1] = binary;
    for (int i = 1; i < argc; i++) next[i + 1] = argv[i];
    next[argc + 1] = NULL;
    syscall(SYS_execve, OC_SYSTEM_LINKER, next, environ);

    /*
     * A static ripgrep build cannot be loaded by the linker. Fall back to the
     * kernel route; on the host this also runs a script-based test double.
     */
    char **fallback = calloc((size_t)argc + 1, sizeof(char *));
    if (fallback == NULL) return 125;
    fallback[0] = (argc > 0 && argv[0] != NULL) ? argv[0] : (char *)"rg";
    for (int i = 1; i < argc; i++) fallback[i] = argv[i];
    execv(binary, fallback);
    perror("oc-rg");
    free(fallback);
    free(next);
    return 127;
}
