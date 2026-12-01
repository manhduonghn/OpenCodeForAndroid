/*
 * ocenv multicall entry point.
 *
 * Applets:
 *   ocenv env [--shell]     print the canonical environment
 *   ocenv exec CMD [ARG..]  route one command through the shared core
 *   ocenv doctor [PATH..]   classification diagnostics
 *   ocenv pty ...           embedded protocol-9 PTY daemon
 *   ocenv version
 *
 * Any other invocation name is a PATH bridge: `$PREFIX/libexec/ocbin/git` is a
 * symlink to this binary, so a Go/static program that execvp("git") reaches
 * the router without being patched itself.
 */
#define _GNU_SOURCE
#include "ocenv.h"

#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

extern char **environ;

#ifdef OCENV_EMBED_PTY
int opencode_pty_main(int argc, char **argv);
#endif

static const char *self_name(const char *argv0) {
    const char *slash = strrchr(argv0, '/');
    return slash != NULL ? slash + 1 : argv0;
}

static bool is_runtime_name(const char *name) {
    return strncmp(name, "ocenv", 5) == 0 || strcmp(name, "libocenv.so") == 0;
}

static void usage(FILE *out) {
    fputs("usage: ocenv env [--shell]\n"
          "       ocenv exec COMMAND [ARG...]\n"
          "       ocenv doctor [PATH...]\n"
          "       ocenv pty daemon --runtime-dir DIR --name NAME\n"
          "       ocenv version\n"
          "       COMMAND [ARG...]        (multicall PATH bridge)\n",
          out);
}

static void print_shell_value(const char *value) {
    fputc('\'', stdout);
    for (const char *p = value; *p != '\0'; p++) {
        if (*p == '\'') fputs("'\\''", stdout);
        else fputc(*p, stdout);
    }
    fputc('\'', stdout);
}

static int cmd_env(int argc, char **argv) {
    bool shell = false;
    for (int i = 2; i < argc; i++) {
        if (strcmp(argv[i], "--shell") == 0 || strcmp(argv[i], "-s") == 0) {
            shell = true;
        } else {
            fprintf(stderr, "ocenv env: unknown option %s\n", argv[i]);
            return 2;
        }
    }
    oc_env env;
    oc_env_init(&env);
    if (oc_env_from(&env, environ) != 0 || oc_env_defaults(&env, oc_prefix(), oc_home()) != 0) {
        oc_env_free(&env);
        perror("ocenv env");
        return 1;
    }
    for (size_t i = 0; i < env.count; i++) {
        const char *item = env.items[i];
        if (shell) {
            const char *eq = strchr(item, '=');
            if (eq == NULL) continue;
            fputs("export ", stdout);
            fwrite(item, 1, (size_t)(eq - item), stdout);
            fputc('=', stdout);
            print_shell_value(eq + 1);
            fputc('\n', stdout);
        } else {
            fputs(item, stdout);
            fputc('\n', stdout);
        }
    }
    oc_env_free(&env);
    return 0;
}

static const char *kind_name(enum oc_kind kind) {
    switch (kind) {
        case OC_KIND_PASSTHROUGH: return "passthrough";
        case OC_KIND_BIONIC: return "bionic";
        case OC_KIND_STATIC: return "static";
        case OC_KIND_SCRIPT: return "script";
        case OC_KIND_GLIBC: return "glibc";
        default: return "missing";
    }
}

static int cmd_doctor(int argc, char **argv) {
    int failures = 0;
    char self[PATH_MAX];
    ssize_t len = readlink("/proc/self/exe", self, sizeof(self) - 1);
    if (len > 0) self[len] = '\0';
    else snprintf(self, sizeof(self), "%s", argv[0]);

    printf("prefix      %s\n", oc_prefix());
    printf("home        %s\n", oc_home());
    printf("self        %s\n", self);
    const char *shim = oc_shim_path();
    printf("preload     %s\n", shim != NULL ? shim : "(not found)");
    printf("linker      %s%s\n", "/system/bin/linker64",
           access("/system/bin/linker64", X_OK) == 0 ? "" : " (absent)");
    printf("oc_disable  %s\n", getenv("OCENV_DISABLE") != NULL ? "yes" : "no");

    if (shim == NULL) {
        fputs("ocenv doctor: preload not found; set OCENV_PRELOAD or OCENV_NATIVE_LIB_DIR\n",
              stderr);
#ifdef __ANDROID__
        failures++;
#endif
    }

    int first = 2;
    if (argc == first) {
        char bash[PATH_MAX];
        if (oc_find_in_path("bash", bash, sizeof(bash))) {
            struct oc_target target;
            if (oc_classify(bash, &target) == 0) {
                printf("%-11s %s\n", kind_name(target.kind), bash);
            }
        }
        struct oc_target self_target;
        if (oc_classify(self, &self_target) == 0) {
            printf("%-11s %s\n", kind_name(self_target.kind), self);
        }
        return failures;
    }

    for (int i = first; i < argc; i++) {
        struct oc_target target;
        if (oc_classify(argv[i], &target) != 0) {
            fprintf(stderr, "%-11s %s (%s)\n", "error", argv[i], strerror(errno));
            failures++;
            continue;
        }
        printf("%-11s %s", kind_name(target.kind), argv[i]);
        if (target.kind == OC_KIND_SCRIPT) {
            printf("  -> %s", target.interp);
            if (target.interp_arg[0] != '\0') printf(" %s", target.interp_arg);
        } else if (target.interp[0] != '\0') {
            printf("  [%s]", target.interp);
        }
        fputc('\n', stdout);
    }
    return failures;
}

static int cmd_exec(int argc, char **argv) {
    if (argc < 3) {
        usage(stderr);
        return 2;
    }
    oc_exec_route(argv[2], &argv[2], environ);
    int saved = errno;
    fprintf(stderr, "ocenv: %s: %s\n", argv[2], strerror(saved));
    return saved == ENOENT ? 127 : 126;
}

static int multicall(int argc, char **argv) {
    const char *name = self_name(argv[0]);
    char real[PATH_MAX];
    if (!oc_find_in_path(name, real, sizeof(real))) {
        fprintf(stderr, "ocenv: %s: command not found\n", name);
        return 127;
    }
    char **args = calloc((size_t)argc + 1, sizeof(char *));
    if (args == NULL) return 126;
    args[0] = real;
    for (int i = 1; i < argc; i++) args[i] = argv[i];
    oc_exec_route(real, args, environ);
    int saved = errno;
    fprintf(stderr, "ocenv: %s: %s\n", real, strerror(saved));
    free(args);
    return saved == ENOENT ? 127 : 126;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    if (argc < 1 || argv[0] == NULL) return 2;

    const char *name = self_name(argv[0]);
    /* Allow OPENCODE_PTY_BIN to point directly at this binary or a symlink named
     * opencode-pty/liboc_pty.so, or invoked as "... daemon ...". */
    if (strcmp(name, "opencode-pty") == 0 || strcmp(name, "liboc_pty.so") == 0) {
#ifdef OCENV_EMBED_PTY
        return opencode_pty_main(argc, argv);
#else
        fputs("ocenv: this build has no embedded PTY daemon\n", stderr);
        return 2;
#endif
    }
    if (argc >= 2 && strcmp(argv[1], "daemon") == 0) {
#ifdef OCENV_EMBED_PTY
        return opencode_pty_main(argc, argv);
#else
        fputs("ocenv: this build has no embedded PTY daemon\n", stderr);
        return 2;
#endif
    }
    if (!is_runtime_name(name)) return multicall(argc, argv);

    if (argc < 2) {
        usage(stderr);
        return 2;
    }
    const char *applet = argv[1];
    if (strcmp(applet, "env") == 0) return cmd_env(argc, argv);
    if (strcmp(applet, "exec") == 0) return cmd_exec(argc, argv);
    if (strcmp(applet, "doctor") == 0) return cmd_doctor(argc, argv);
    if (strcmp(applet, "version") == 0 || strcmp(applet, "--version") == 0 ||
        strcmp(applet, "-V") == 0) {
        puts("ocenv 1.0.0 (protocol 9)");
        return 0;
    }
#ifdef OCENV_EMBED_PTY
    if (strcmp(applet, "pty") == 0) return opencode_pty_main(argc - 1, argv + 1);
#else
    if (strcmp(applet, "pty") == 0) {
        fputs("ocenv: this build has no embedded PTY daemon\n", stderr);
        return 2;
    }
#endif
    fprintf(stderr, "ocenv: unknown applet %s\n", applet);
    usage(stderr);
    return 2;
}
