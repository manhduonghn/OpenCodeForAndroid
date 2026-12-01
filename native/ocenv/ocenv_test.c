/*
 * Host-side tests for the ocenv core. They run on the CI runner with the host
 * compiler, so the classifier, environment builder and route planner are
 * verified without an Android device.
 */
#define _GNU_SOURCE
#include "ocenv.h"

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static int failures;

#define CHECK(cond)                                                           \
    do {                                                                      \
        if (!(cond)) {                                                        \
            fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);   \
            failures++;                                                       \
        }                                                                     \
    } while (0)

static void write_file(const char *path, const char *body, mode_t mode) {
    int fd = open(path, O_CREAT | O_WRONLY | O_TRUNC, mode);
    if (fd < 0) {
        perror(path);
        exit(2);
    }
    size_t len = strlen(body);
    if (write(fd, body, len) != (ssize_t)len) {
        perror(path);
        exit(2);
    }
    close(fd);
    chmod(path, mode);
}

static void remove_tree(const char *root) {
    char command[PATH_MAX + 32];
    snprintf(command, sizeof(command), "rm -rf '%s'", root);
    if (system(command) != 0) fprintf(stderr, "cleanup failed: %s\n", root);
}

int main(void) {
    char template[] = "/tmp/ocenv-test-XXXXXX";
    char *root = mkdtemp(template);
    CHECK(root != NULL);
    if (root == NULL) return 1;

    setenv("OC_PREFIX", root, 1);
    setenv("OC_USER_HOME", root, 1);

    /* ---------------------------------------------------------- env vector */
    oc_env env;
    oc_env_init(&env);
    char *base[] = {"A=1", "B=2", "EMPTY=", NULL};
    CHECK(oc_env_from(&env, base) == 0);
    CHECK(oc_env_get(&env, "A") != NULL && strcmp(oc_env_get(&env, "A"), "1") == 0);
    CHECK(oc_env_get(&env, "EMPTY") != NULL && oc_env_get(&env, "EMPTY")[0] == '\0');
    CHECK(oc_env_set(&env, "A", "3") == 0);
    CHECK(strcmp(oc_env_get(&env, "A"), "3") == 0);
    CHECK(oc_env_set(&env, "C", "4") == 0);
    CHECK(strcmp(oc_env_get(&env, "C"), "4") == 0);
    CHECK(oc_env_unset(&env, "B") == 0);
    CHECK(oc_env_get(&env, "B") == NULL);

    /* shim installation replaces, never appends */
    char shim[PATH_MAX];
    snprintf(shim, sizeof(shim), "%s/libocenv_preload.so", root);
    write_file(shim, "not a real library\n", 0644);
    setenv("OCENV_PRELOAD", shim, 1);
    CHECK(oc_env_set(&env, "LD_PRELOAD", "/stale/lib.so") == 0);
    CHECK(oc_env_ensure_shim(&env, "/data/app/x", false, true) == 0);
    CHECK(strcmp(oc_env_get(&env, "LD_PRELOAD"), shim) == 0);
    CHECK(strcmp(oc_env_get(&env, "OC_REAL_EXE"), "/data/app/x") == 0);
    CHECK(oc_env_ensure_shim(&env, NULL, true, false) == 0);
    CHECK(oc_env_get(&env, "LD_PRELOAD") == NULL);
    CHECK(oc_env_get(&env, "OC_REAL_EXE") == NULL);

    /* defaults only fill empty keys and create the tmp dir */
    oc_env_free(&env);
    oc_env_init(&env);
    unsetenv("TMPDIR");
    CHECK(oc_env_from(&env, NULL) == 0);
    CHECK(oc_env_defaults(&env, root, root) == 0);
    CHECK(oc_env_get(&env, "OC_PREFIX") != NULL);
    CHECK(strcmp(oc_env_get(&env, "OC_PREFIX"), root) == 0);
    char tmpdir[PATH_MAX];
    snprintf(tmpdir, sizeof(tmpdir), "%s/tmp", root);
    CHECK(oc_env_get(&env, "TMPDIR") != NULL);
    CHECK(strcmp(oc_env_get(&env, "TMPDIR"), tmpdir) == 0);
    struct stat st;
    CHECK(stat(tmpdir, &st) == 0 && S_ISDIR(st.st_mode));
    oc_env_free(&env);

    /* ---------------------------------------------------------- classifier */
    char script[PATH_MAX];
    snprintf(script, sizeof(script), "%s/script.sh", root);
    write_file(script, "#!/bin/sh\necho hi\n", 0755);

    struct oc_target target;
    CHECK(oc_classify(script, &target) == 0);
    CHECK(target.kind == OC_KIND_SCRIPT);
    CHECK(strstr(target.interp, "sh") != NULL);

    char envscript[PATH_MAX];
    snprintf(envscript, sizeof(envscript), "%s/envscript", root);
    write_file(envscript, "#!/usr/bin/env sh\necho hi\n", 0755);
    CHECK(oc_classify(envscript, &target) == 0);
    CHECK(target.kind == OC_KIND_SCRIPT);
    CHECK(strstr(target.interp, "sh") != NULL);
    CHECK(strchr(target.interp, ' ') == NULL);

    char notexec[PATH_MAX];
    snprintf(notexec, sizeof(notexec), "%s/data.txt", root);
    write_file(notexec, "hello\n", 0644);
    CHECK(oc_classify(notexec, &target) != 0);
    CHECK(errno == ENOEXEC);

    /* /system-style passthrough is recognised without touching the file */
    CHECK(oc_is_passthrough_path("/system/bin/sh"));
    CHECK(oc_is_passthrough_path("/apex/com.android.runtime/bin/linker64"));
    CHECK(!oc_is_passthrough_path(root));

    /* real ELF from the host */
    CHECK(oc_classify("/bin/sh", &target) == 0);
    CHECK(target.kind == OC_KIND_GLIBC || target.kind == OC_KIND_BIONIC ||
          target.kind == OC_KIND_STATIC);
    CHECK(target.real[0] == '/');

    /* ------------------------------------------------------- route planner */
    char found[PATH_MAX];
    CHECK(oc_find_in_path("sh", found, sizeof(found)) == 1);
    CHECK(oc_find_in_path("definitely-not-a-real-command", found, sizeof(found)) == 0);

    /* Shebang expansion: /bin/sh is glibc on the host, so point the legacy
     * loader at a real file and inspect the plan without executing it. */
    setenv("OC_GLIBC_LOADER", shim, 1);
    setenv("OC_GLIBC_LIB_DIR", root, 1);
    struct oc_plan plan;
    char *argv[] = {"script.sh", "one", "two", NULL};
    CHECK(oc_plan_build(script, argv, environ, &plan) == 0);
    CHECK(strcmp(plan.exe, shim) == 0);
    CHECK(plan.argv != NULL && plan.argv[4] != NULL);
    CHECK(plan.argv[4] != NULL && strcmp(plan.argv[4], script) == 0);
    CHECK(plan.argv[5] != NULL && strcmp(plan.argv[5], "one") == 0);
    oc_plan_free(&plan);
    unsetenv("OC_GLIBC_LOADER");
    unsetenv("OC_GLIBC_LIB_DIR");

    /* OCENV_DISABLE is the escape hatch: plan exactly what was asked for. */
    setenv("OCENV_DISABLE", "1", 1);
    CHECK(oc_plan_build(script, argv, environ, &plan) == 0);
    CHECK(plan.argv != NULL && plan.argv[0] != NULL);
    CHECK(strcmp(plan.argv[0], "script.sh") == 0);
    CHECK(plan.argv[1] != NULL && strcmp(plan.argv[1], "one") == 0);
    oc_plan_free(&plan);

    char *direct[] = {"/bin/sh", "-c", "true", NULL};
    CHECK(oc_plan_build("/bin/sh", direct, environ, &plan) == 0);
    CHECK(strcmp(plan.exe, "/bin/sh") == 0);
    oc_plan_free(&plan);
    unsetenv("OCENV_DISABLE");

    /* Without a glibc loader configured, a glibc ELF must fail loudly. */
    CHECK(oc_classify("/bin/sh", &target) == 0);
    if (target.kind == OC_KIND_GLIBC) {
        unsetenv("OC_GLIBC_LOADER");
        CHECK(oc_plan_build("/bin/sh", direct, environ, &plan) != 0);
        CHECK(errno == ENOENT);
    }

    /* dry-run must not execute but still report success */
    setenv("OCENV_DRY_RUN", "1", 1);
    setenv("OCENV_DISABLE", "1", 1);
    CHECK(oc_exec_route("/bin/true", (char *const[]){"/bin/true", NULL}, environ) == 0);
    unsetenv("OCENV_DISABLE");
    unsetenv("OCENV_DRY_RUN");

    remove_tree(root);
    if (failures != 0) {
        fprintf(stderr, "%d check(s) failed\n", failures);
        return 1;
    }
    puts("ocenv host tests: ok");
    return 0;
}
