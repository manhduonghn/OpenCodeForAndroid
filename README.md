# OpenCode for Android

**OpenCode for Android** runs the official [OpenCode](https://opencode.ai) coding agent
natively on Android — no root, no proot, no chroot — inside its **own package id**
(`com.opencode.android`) and its **own Linux prefix**, without the `com.termux` app.

The app is written **entirely in Kotlin** (no Java sources). Its AndroidX
dependencies are `activity`/`lifecycle-viewmodel` for the `AppCompatActivity`
and its retained UI state, `appcompat` + Material 3 for the Material You theme
and dialogs, `recyclerview` for the native chat transcript, and `webkit` only
for the editor's sandboxed, read-only Markdown preview — everything else uses
the framework, and the app keeps no crash log or diagnostics files of its own —
see [Logging](#logging).

## How it works

The app combines the two techniques that make this possible:

1. **Installing Termux packages without Termux.**
   The Termux repository indexes are downloaded, the `.deb` archives are verified
   (SHA-256) and extracted in Kotlin (`commons-compress` + `xz`). While
   extracting, the absolute `/data/data/com.termux/files/usr` paths that are
   baked into the packages are rewritten:

   * `data/data/com.termux/files/usr/...` → `$PREFIX/...`
   * absolute symlinks → relative symlinks inside the prefix
   * `#!/data/data/com.termux/files/usr/bin/sh` shebangs → `$PREFIX/bin/sh`
   * `#!/…/bin/env node` and `#!/…/bin/env python` launchers → `$PREFIX/bin/env …`
   * the dead Android-bridge wrappers of `termux-tools` (`pm`, `cmd`, `am`, …)
     are dropped instead of shadowing the real `/system` commands
   * git's ELF `SHELL_PATH` (`/data/data/com.termux/files/usr/bin/sh`) is patched
     in place to `/system/bin/sh`; git runs hooks, aliases and `!` credential
     helpers through that literal, which does not exist outside the Termux app

   No `apt`/`dpkg` is involved, they would write into the real Termux prefix.

2. **Running OpenCode.** The official npm platform package is downloaded
   **once** (its `sha512` integrity value from the registry is checked) and
   extracted unchanged:

   ```
   $HOME/.opencode/installed/opencode-v<ver>
   ```

   The binary keeps its Termux `PT_INTERP`. It is never patched, so an update
   or downgrade only has to move the `installed` symlink. Every launch goes
   through the relocated glibc loader shipped in the APK
   (`nativeLibraryDir/liboc_ld.so`), with the prefix libraries and the
   path-map preload:

   ```
   exec <nativeLibraryDir>/liboc_ld.so \
       --preload $PREFIX/lib/liboc-pathmap.so \
       --library-path $PREFIX/lib:$PREFIX/glibc/lib \
       $HOME/.opencode/installed/opencode-v<ver> serve ...
   ```

   The APK copy is labelled `apk_data_file`, which targetSdk 36 may execute;
   `$PREFIX` is app data and may not be exec'd directly. The same launcher is
   used by `oc-run` for downloaded programs and by the exec shim for glibc
   children.

   Starting through the loader does not break `opencode serve`: the CLI
   re-executes itself through `/proc/self/exe`, and `liboc-pathmap.so` makes
   that path report the real program instead of `ld-linux`. On the next
   `execve()` the path map routes the target back through the same loader, so
   the self-spawn starts the CLI, not `ld-linux serve`. No `PT_INTERP` rewrite
   and no `--set-rpath` are involved.

   The Termux glibc loader has `/data/data/com.termux/files/usr/glibc/...`
   compiled into its rodata. That prefix and the sandbox root
   (`/data/data/com.opencode.android`) are both 31 characters, so the loader is
   relocated by rewriting those C strings in place. The directory part of every
   rewritten path then lands at the sandbox root (`…/files/usr/bin/bash` becomes
   `<dataDir>/bin/bash`), and since the 31 bytes are already spent on the sandbox
   root itself, a single alias for the prefix is impossible: **every top level
   directory of the prefix** gets a symlink there (`<dataDir>/glibc -> $PREFIX/glibc`,
   `<dataDir>/etc -> $PREFIX/etc`, `bin`, `lib`, `share`, …). `app/build.gradle.kts`
   fails the build when the applicationId or a build type suffix makes that path a
   different length, and a replacement that would be longer than the string it
   replaces is refused instead of moving every ELF offset. The relocation is
   mandatory, not an optimization: the loader and `libc.so.6` resolve their own
   support files from that compiled-in prefix. The APK ships the relocated loader
   copy, and `ensureGlibcRelocated()` rewrites the prefix objects before every
   spawn, so a package update is repaired before the server starts.

   The same replacement is applied to **every runtime object of the glibc
   directory**, not only to the loader. `libc.so.6` carries 21 compiled-in
   paths such as `/data/data/com.termux/files/usr/glibc/etc/resolv.conf`; that
   directory belongs to the Termux app and is unreadable here, so a browser in
   such a sandbox starts, serves the UI and then fails every host lookup with
   `getaddrinfo`. The resolver configuration is written on every server start
   and whenever the default network changes, using the IPv4 DNS servers of the
   active network (`ConnectivityManager`/`LinkProperties`) first, because glibc
   cannot use the resolver of Android (bionic hands DNS over to `netd`).

   The order is what makes every network work. Many carriers report an IPv6
   resolver first even on a connection that has no IPv6 route; glibc then waits
   for that server to time out on **every** lookup and, on networks whose only
   resolver is IPv6, fails with `EAI_AGAIN` while the IPv4 side of the
   connection is fine. `resolv.conf` therefore lists IPv4 servers first, keeps
   an IPv6 server only when the device owns a global IPv6 address, and uses
   `1.1.1.1`/`8.8.8.8` only when the active network reports no resolver at all
   (`timeout:1 attempts:1`, at most three servers, which is glibc's `MAXNS`).
   The network is authoritative: a Wi-Fi, mobile or VPN resolver can be
   split-horizon or enforce the filtering of the provider, so it is never
   replaced by a public resolver. The file is only rewritten when its
   content changes, so a Wi-Fi/mobile handover does not wake the server for
   nothing.

3. **Connecting the native client.** The app does not load a web page: its
   native chat talks to the loopback server with the HTTP Basic password from
   the private preferences. Before the chat is shown, the activity queries
   `/api/info` with that password and compares the supervisor generation, so a
   server that is still booting (or was replaced behind the app's back) never
   leaves a dead screen. The `/api/pair` endpoint still exists for external web
   clients and `opencode pair`, but the Android client does not need a token.

### What gets installed

Only the minimum the runtime needs (≈27 MB of packages):

| package | why |
| --- | --- |
| `bash` (+ `readline`, `ncurses`, `libiconv`, `libandroid-support`) | shell for OpenCode and scripts |
| `coreutils` (+ `libgmp`, …) | `bin/env` for `#!/…/bin/env node` launchers and the standard utilities |
| `grep`, `sed`, `gawk`, `findutils`, `diffutils` (+ `pcre2`, `libmpfr`) | GNU text tools; the toybox copies of Android reject `grep -P`, BRE `\|`, `sed \s`/`\b` |
| `ripgrep` | bionic search backend for the built-in `grep`/`glob` tools |
| `openssl` (+ `zlib`) | `libcrypto`/`libssl` for git, gh and libcurl |
| `glibc` (+ `linux-api-headers-glibc`) | glibc loader and libraries for the OpenCode binary |
| `ca-certificates` | HTTPS trust store (`SSL_CERT_FILE`) |

`termux-tools` is deliberately skipped: it is a set of wrappers around the
Termux app (`am`, `pm`, …) and would pull the Termux app and a dozen extra
packages.

Termux splits OpenSSL into two packages: `openssl` (the libraries, installed by
the app) and `openssl-tool` (the `openssl` command). Run `pkg install
openssl-tool` if you need the command line tool.

Because of that the prefix has **no `apt` or `dpkg`**, and the Termux app is not
needed either. The app ships its own `pkg` command (`$PREFIX/bin/pkg`) that
installs any package of the Termux repository with the same
download/verify/extract code:

```sh
pkg install git gh
pkg install npm
pkg install python-pip
pkg search editor
pkg list-installed
pkg repair
pkg repair "$ANDROID_HOME"   # also rewrite the SDK command-line tool shebangs
```

`pkg install` sends an ordered broadcast to the app's
`OpenCodePkgReceiver`, which starts a short foreground service
(`OpenCodePkgService`); the Kotlin/Native bridge follows a status file, so the
terminal shows the "Downloading… / Extracting…" progress while the app does the
work. The service is not exported; the request comes from the same UID as the
app, which is also why no root is needed. Dependencies are resolved from the
package index — including `Provides:` virtual packages (`python3` → `python`)
and `a | b` alternatives (`nodejs | nodejs-lts`) — the archives are extracted
directly into `$PREFIX`, and `termux-tools`/`termux-exec` are skipped. A
transient network error (DNS after a network change, a dropped socket) is
retried three times per mirror before the install gives up; a rerun repeats the
dependency closure and completes it.

`termux-exec` is not used: the app ships its own bionic `LD_PRELOAD` shim
(`liboc_exec.so`) so binaries and shebang scripts in its prefix still run with
`targetSdk = 36`. Dynamic ELFs go through `/system/bin/linker64`, glibc ELFs
through the relocated loader in `nativeLibraryDir`, and static helpers live in
that directory too. See `docs/TARGET_SDK_36_EXEC_SHIM.md`. The app keeps prefixes
installed by older builds healthy: on every
start it refreshes the cheap entry points (bridge, `opencode`/`pkg` links,
ripgrep cache, resolver and environment), and when the package marker or the
package directories changed it also runs the full repair pass — dangling Termux
symlinks are relinked, dead Termux shebangs are rewritten or removed, and git's
ELF shell path is patched. The full pass is stamped in
`$HOME/.opencode/.maintenance`, so an unchanged runtime starts without scanning
`bin/`, `lib/` and the node tree again. A shebang that names an interpreter
Android does not have (`#!/usr/bin/env node`, `#!/bin/bash`) is pointed at the
copy in `$PREFIX/bin` when that exists. Scripts written after the last repair
pass — a global `npm install -g`, for example — need `pkg repair` (any
`pkg install` also runs the pass) before the new command can be executed
directly; `oc-run COMMAND` works immediately. A package that the marker lists
but whose files are gone is installed again instead of being treated as present.

The Termux binaries are linked against `$PREFIX/lib` with an absolute RUNPATH
that points at the com.termux prefix. `$PREFIX/etc/opencode-env.sh` (sourced by
`etc/profile` and hooked into `etc/bash.bashrc`) exports `PATH`, `TMPDIR`,
`LD_LIBRARY_PATH`, `OPENCODE_DISABLE_AUTOUPDATE`, `OPENCODE_SERVER_PASSWORD`,
the npm/pip caches, the CA bundle (`SSL_CERT_FILE`, `CURL_CA_BUNDLE`,
`NODE_EXTRA_CA_CERTS`), the module paths of the interpreted languages (Perl's
`PERL5LIB`, Ruby's `RUBYLIB`/`RUBYOPT` — both were built for the Termux prefix)
and OpenSSL's relocated paths (`OPENSSL_CONF`, `OPENSSL_MODULES`,
`OPENSSL_ENGINES`). The latter are needed because OpenSSL was
built with `OPENSSLDIR=/data/data/com.termux/files/usr/etc/tls` and
`MODULESDIR=…/lib/ossl-modules`; without them the configuration file and the
legacy provider cannot be found. The OpenCode server gets the same variables in
its environment, so `git`, `gh`, `python`, `node`, … find their libraries. The
git build additionally has `libexec/git-core` and its template directory
compiled in for the old prefix; both are re-pointed with
`GIT_EXEC_PATH`/`GIT_TEMPLATE_DIR`, and the unreadable system git config is
disabled with `GIT_CONFIG_NOSYSTEM`.

The same script prepares the Java/Android toolchain. The Termux JDK would otherwise derive
`user.home` from the home of the Termux app, so `JAVA_TOOL_OPTIONS` sets
`-Duser.home=$HOME -Djava.io.tmpdir=$TMPDIR` (plus `-Drobolectric.conscryptMode=OFF`, see
[Android SDK, Gradle and Robolectric](#android-sdk-gradle-and-robolectric)) for every JVM,
including the Gradle daemon, the Kotlin daemon and forked test workers. `GRADLE_USER_HOME` and
`ANDROID_USER_HOME` are pinned below `$HOME`, a usable SDK below `$HOME` is exported as
`ANDROID_HOME`/`ANDROID_SDK_ROOT`, and its `cmdline-tools`/`platform-tools` directories are added
to `PATH`.

`pkg` is the one exception: it is a bionic program, and the Android linker
resolves the platform libraries it pulls in (`libunwindstack` needs `libz` and
`liblzma`) through `LD_LIBRARY_PATH` as well. The copies in this prefix are not
the ones Android ships, so the command died with
`cannot locate symbol "Xzs_Construct"`. The env script therefore wraps it:
`pkg() { LD_LIBRARY_PATH= command pkg "$@"; }`. The library path is cleared for
that one command only; `LD_PRELOAD` keeps the bionic W^X shim so `pkg` and its
children can still exec files from the prefix.

The same conflict affects the Android commands that are used instead of the
dropped termux-tools wrappers (`am`, `pm`, `cmd`, `settings`, `getprop`, …) and
`/system/bin/curl` on releases that ship it: they are bionic binaries with their
own libraries, and loading the OpenSSL 3 of this prefix makes them die with
`cannot locate symbol "EVP_MD_CTX_create"`. The environment defines small
functions for those commands that clear `LD_LIBRARY_PATH` for the
duration of the command. `curl` is only wrapped while the prefix has no `curl`
of its own; after `pkg install curl`, the Termux binary (which needs the
libraries of the prefix) is used normally.

`pkg remove` is not implemented: packages are extracted without a dpkg
database, so there is nothing to remove from. Clearing the app data is the
supported way to start over. Reinstalling a core package (`bash`, `coreutils`,
`glibc`, `ca-certificates`) is refused as well: the app manages parts of the
relocated runtime, so they are updated from the app's Updates section.

Termux's `libcurl` was built with `/data/data/com.termux/files/usr/etc/tls/cert.pem`
as its default CA file, a path that belongs to the Termux app and does not exist
here. `SSL_CERT_FILE` is not enough because curl passes that explicit file to
OpenSSL, so the app writes `$PREFIX/etc/gitconfig` with
`http.sslCAInfo = $PREFIX/etc/tls/cert.pem` (and the clone command passes
`-c http.sslCAInfo=…` as well), which makes git hand the bundle of this prefix
to libcurl.

The Termux `bash` package has `/data/data/com.termux/files/usr/etc/profile`
compiled in and starts as `bash -l` inside the OpenCode terminal. That path
belongs to another app and is unreadable here, which produced
`bash: …/etc/profile: Permission denied`. The installer therefore rewrites the
compiled-in login paths of `bash` to the sandbox root (same-length byte
replacement), rewrites the `com.termux` paths inside `etc/bash.bashrc`, and
writes a small managed `etc/profile` to replace the one shipped by the bash
package.

`targetSdk` is **36**. Android 10+ denies `execve()` of files inside the app data
directory for apps that target API 29 or newer, so the app routes prefix programs
through its own shim/loader instead of lowering the target (see
`docs/TARGET_SDK_36_EXEC_SHIM.md`).

### Server authentication

The OpenCode 2.x server requires HTTP Basic auth for its API. A random password
is generated once and stored in the shared preferences of the app, passed to the
server as `OPENCODE_SERVER_PASSWORD` and used directly by the native chat client
(and by the lifecycle probe). The environment exports the same password from
`$HOME/.opencode/server-password`, so the terminal and the app can talk to the
same server. Web clients that still need the browser flow can mint a pairing
code with `opencode pair`; the Android client never mints one.

### Terminal helper

The server's terminal daemon does not use the `opencode-pty` copy that OpenCode extracts for
itself. That copy is a glibc executable whose interpreter (`/lib/ld-linux-aarch64.so.1`) does not
exist on Android, and OpenCode rewrites and revalidates its cache on every server start.

The app therefore ships its own pure-C implementation in `native/pty-c`. It is built for each ABI
by the `Native helpers` workflow, packaged as `assets/native/<abi>/opencode-pty`, and extracted by
`OpenCodeBootstrap.ensureTerminalRuntime()` to `$HOME/.opencode/bin/opencode-pty`. The helper is a
normal bionic executable: no glibc loader, path-map preload, ELF patching or per-version asset
carving is involved. It speaks the same framed protocol as OpenCode's daemon, so the server is
still started with `OPENCODE_PTY_BIN` pointing at it (and the shell profile exports the variable as
well). `$HOME/.opencode/.terminal-runtime-c` records the APK build, so the helper is only
reinstalled when the app itself changes.

That is not enough on Android: `opencode-pty` binds its unix socket below
`${XDG_RUNTIME_DIR:-/tmp}/opencode-pty-<uid>`, and `/tmp` does not exist on Android, so the daemon
dies with `EACCES` and the panel hangs with `ENOENT ... service.json`. The server therefore also
exports `OPENCODE_PTY_SOCKET_DIR=$PREFIX/run` (the directory is recreated on every start). The path
has to stay short: a unix socket path is limited to 107 bytes and the daemon appends
`/opencode-pty-<uid>/<32 hex>.sock` (57 more), so `$HOME/.opencode/tmp` would not fit.

### Search tools

OpenCode resolves `rg` from `PATH` before its own cache, then downloads a glibc build to
`~/.cache/opencode/bin/rg` whose interpreter (`/lib/ld-linux-aarch64.so.1`) does not exist on
Android. Executing the prefix `$PREFIX/bin/rg` directly is also denied with targetSdk 36, because
it is app data. The app therefore puts `rg` in the generated PATH wrapper directory
(`$PREFIX/libexec/oc-bin/rg`) and also writes a small wrapper at the cache path; both exec
`$PREFIX/bin/rg` through the system linker. They are checked on every maintenance pass, so a
deleted cache or an OpenCode update is repaired automatically.

The prefix also ships GNU `grep`, `sed`, `gawk`, `find`, `xargs` and `diff`, which come before
`/system/bin` in `PATH`. Android's toybox versions do not support common GNU syntax such as
`grep -P`, the BRE `\|` alternative or `sed \s`/`\b`; using the GNU packages avoids those
surprising "bad regex" errors.

### Startup, reconnect and the native chat

The first start downloads ≈27 MB of toolchain and ≈114 MB of OpenCode, so the
app shows a three-step boot card (environment → server → chat) instead of a
blank screen. The card only gives way to the chat once the supervisor is
`HEALTHY`, the credential belongs to that exact server generation and the
authenticated `/api/info` probe succeeds, so a server that is still starting
never leaves a dead screen.

The activity is an `AppCompatActivity` themed with Material 3. There is no second
app header above the boot card or the chat: navigation starts from the chat drawer,
and the shared drawer used by Files, Git changes, GitHub, the terminal and Settings
keeps the destinations and the workspace consistent. The chat itself is native
(`ChatScreen`): a session header, a live transcript, inline tool rows, pending
permission/form prompts and a composer, all built from ordinary Views.
`ChatAdapter` reconciles the transcript with `DiffUtil`, so streaming deltas
update only the row that changed and expanded tool output keeps its scroll
position. An assistant reply is painted as Markdown blocks (paragraphs and code
cards); while it streams, completed blocks keep their measured views and only the
block that grew is rendered again, so a long answer is not re-laid out from the
top on every token. While the reader stays at the bottom the transcript follows
every new line by the height it just gained; only an actual drag or fling away
from the bottom stops it, and the jump button returns. Assistant replies show model, agent, token usage, cost and duration on
the final text row; tool rows show status, duration and a coloured unified diff
with `+N −M` stats; long transcripts load earlier pages on demand. A tool or
reasoning row stays collapsed until the reader taps it, and a long shell capture
folds to a screenful with a **Hiện tất cả N dòng** control, so a running command
never unfolds itself and resizes the chat.

A Code Mode turn records one `execute` call whose `metadata.toolCalls` name the
`read`, `edit`, `glob` or `shell` calls the script actually made. Before the
transcript is painted, `ChatToolRows.flatten` rewrites that script as those
calls (and turns `metadata.files` into Edit rows), then the adapter groups
consecutive tools under a “Đã dùng N công cụ” header with a breakdown such as
“Đọc 2 · Sửa 1”. Every row carries its own glyph and target, so a read and a
shell command are never mistaken for one another; `docs/FEATURE_PARITY.md`
tracks the remaining differences from the reference client.

While a shell is running, a floating capsule sits over the transcript with the
command it started. Tapping it opens the live capture in a bottom sheet with a
**Dừng** button; the sheet reads what the server still holds, then deletes the
shell, so a command that hangs or ignores its own failures cannot run forever.
Several running shells open as a list, each with its own stop action.

When the model asks the user to choose (the `question` tool), the server exposes the
request as a form. A one-field question is answered inline: its options are painted
directly in the transcript card, and tapping one sends the answer. While the question
waits, the running `question` tool row is folded into that card so the same prompt is not
painted twice. Multiselect and custom answers use checkboxes and a "Khác…" field; larger
forms open the typed form dialog. The contract and the limitations are documented in
[`docs/QUESTION_ANSWERING.md`](docs/QUESTION_ANSWERING.md). The composer autocompletes slash
commands and `@` mentions from the server's own catalogs; see
[`docs/COMPOSER_AUTOCOMPLETE.md`](docs/COMPOSER_AUTOCOMPLETE.md). Sending while a run is live
asks whether to steer or queue, and waiting prompts can be promoted or cancelled from the dock;
see [`docs/QUEUED_PROMPTS.md`](docs/QUEUED_PROMPTS.md). The microphone button dictates into the
composer with the system recognizer; see
[`docs/VOICE_DICTATION.md`](docs/VOICE_DICTATION.md). Sessions can be exported as
Markdown or JSON from the header menu; see
[`docs/SESSION_EXPORT.md`](docs/SESSION_EXPORT.md). A `task`/`subagent` tool card opens the
child transcript in place, with a back button for the parent; see
[`docs/SESSION_LINEAGE.md`](docs/SESSION_LINEAGE.md). A **Phiên mới** launcher shortcut and a
text share target open a new session; see [`docs/APP_SHORTCUTS.md`](docs/APP_SHORTCUTS.md). Video
and audio files open in an in-app player; see [`docs/MEDIA_VIEWER.md`](docs/MEDIA_VIEWER.md).
Parity with the
reference Android client is tracked in
[`docs/FEATURE_PARITY.md`](docs/FEATURE_PARITY.md).

Motion is part of the native surfaces, not a decoration layer: a new reply card rises in, its
badge pops when the first token arrives, each later paragraph joins with the same short rise, and
the streaming caret fades out when its block stops growing. A breathing dot stays in the header
(and on a running tool) for the whole run, so a long answer still reads as live after the typing
dots are gone; when the answer settles the copy/share/retry footer rises in. Tool and reasoning
cards expand with a height/fade transition and a rotating chevron, the boot stepper animates each
stage, the boot panel cross-fades into the chat, and the composer, jump button and attachment chips
ease in and out. A running tool or thought does not open itself and then snap shut when it settles,
which is what kept resizing the transcript; its header shows the state and a tap owns the expansion.
Every animation is interruptible and short (90–280 ms), and panels that are already visible skip the
reveal so a streaming refresh never makes the UI flicker. `ValueAnimator.areAnimatorsEnabled()` gates
the new transcript motion, so Android's "Remove animations" accessibility setting leaves a steady
caret and static dots instead of pulsing them.

`ChatClient` talks to the loopback server with HTTP Basic auth and
`ChatEventStream` subscribes to the server-sent event stream. An event only
schedules one debounced read of the current session, so a missed delta frame
never corrupts the screen. Attachments come from the system picker and are sent
inline as `data:` URIs, with their names also written into the prompt so the
agent can refer to them.

The activity is `singleTop`, and the notification's content intent carries the id
of the session it reports. Tapping the notification reuses the running activity
and opens exactly that chat (`OpenCodeWebActivity.EXTRA_SESSION_ID`) instead of
stacking a second client and a second event stream. Rotating the phone recreates
the activity but keeps the open chat, the session and the pending destination in
`OpenCodeUiState`. A day/night switch also recreates the activity, so the same
ViewModel retains the transcript rows, expanded cards, composer text and scroll
anchor: the new `ChatScreen` paints them immediately and refreshes in the
background instead of showing an empty, reloading chat. While the app is in the
background Android can drop the event stream or stop the server; on return the
activity compares the supervisor
generation, reloads the password and resumes the stream, and the foreground
notification keeps the server alive.

Links and paths in a message stay in the app: directories open in the Files
screen, text in the editor, images in the preview, everything else in the system
chooser; `http`/`https`/`mailto`/`tel` links are handed to the system. There is
no WebView left: the Markdown preview is a read-only native dialog, its text is
escaped by `MarkdownRenderer`, and every link asks for confirmation before it is
opened.

### Material You

The native screens use `Theme.Material3.DayNight.NoActionBar`. On Android 12+ the app applies
`DynamicColors.applyToActivitiesIfAvailable`, so buttons, switches, cards, dialogs and the system
bars take the tones derived from the user's wallpaper. Older releases keep the orange seed palette
from `app/src/main/res/values/colors.xml` (dark variant in `values-night/`).

The editor and its Markdown preview share the same palette. `OpenCodeWebTheme` reads the resolved
Material 3 roles from the activity theme and exposes the syntax, markdown and editor colors as
`EditorTheme`; the preview therefore follows dark mode, wallpaper and custom themes without
duplicating color values, and stays legible without loading any remote stylesheet.


### Terminal usage

```sh
# any Android shell, no Termux needed
$PREFIX/bin/opencode --version
$PREFIX/bin/opencode            # TUI
```

with `PREFIX=/data/data/com.opencode.android/files/usr` and
`HOME=/data/data/com.opencode.android/files/home`.

There are no shell launchers in the APK. `opencode` is a symlink to the managed
binary, and `pkg` is a symlink to a Kotlin/Native executable
(`$PREFIX/libexec/oc-bridge`, source in `cli-bridge/`). The bridge parses the
command, sends the same ordered broadcast/receiver request that the old shell
script used, and follows the status file written by `OpenCodePkgService`. The
maintenance pass of an app update replaces the launchers of an older build in
place, so the migration needs no reinstall.

### Native terminal

The Terminal entry in the shared navigation drawer opens a native shell that does not
depend on the chat or on the server being reachable. It is a pseudo-terminal in the app
process:

- `libopencode_pty.so` (`app/src/main/cpp/pty.cpp`) opens `/dev/ptmx`, forks, makes
  the child a session leader with the slave as its controlling terminal, and execs
  `$PREFIX/bin/bash --rcfile $PREFIX/etc/opencode-terminal.bashrc -i`. The managed
  rc file sources `$PREFIX/etc/profile` (or `opencode-env.sh` plus `~/.bashrc`), so
  the shell has the same `PATH`, `TMPDIR`, JDK and certificate variables as the
  server. After sourcing it re-asserts `$PREFIX/bin` in `PATH` and defines `pkg`
  against `$PREFIX/libexec/oc-bridge` by absolute path, so a user profile that
  replaces `PATH` or a missing `bin/pkg` symlink (an interrupted app update) cannot
  turn the command into "command not found". If the runtime is not installed yet,
  the app downloads it first (with the progress shown in the terminal notice) and
  starts bash when it is ready. Android's `/system/bin/sh -i` is only used when that
  download fails; it reads a generated `$ENV` file that makes `pkg` and `opencode`
  explain that the runtime is missing, the notice offers a retry, and the panel
  replaces that fallback shell with bash as soon as the runtime becomes ready.
- Output is parsed by the xterm emulator in `app/src/main/kotlin/com/opencode/android/terminal/`
  and drawn by `TerminalView`; a focused cursor blinks on a 530 ms cycle (honouring DECSCUSR and
  DECSET 12) and SGR-5 cells blink with it, while a steady cursor set by the program stays solid.
  Soft-keyboard input goes through a raw
  `InputConnection`, hardware keys through `onKeyDown`. Pinch changes the font size,
  drag scrolls back, long-press selects the word under the finger and dragging
  extends the selection (scrolling at the top and bottom edges). After lifting
  the finger, round handles at both ends of the selection stay grabbable so the
  range can be widened or trimmed; a floating Copy action puts the selection on
  the clipboard. The menu copies the whole
  transcript. The extra-keys row supplies Esc, Tab,
  sticky Ctrl/Alt, arrows, paging, `^C`, F1–F12 and common shell symbols. A
  modifier cycles off → next key → locked; the locked state uses the tertiary
  colour and a lock badge, and both states are cleared when the panel closes or
  the shell restarts so a hidden latch cannot swallow the next keypress.
- The shell lives in the `TerminalSessions` singleton, not in the screen. Closing the
  panel, rotating the device or sending the app to the background keeps it and every
  job it started alive. The panel reattaches to the same scrollback and cursor; only
  the Restart action (or process death) replaces the shell.

The native part of the in-app terminal is built only when NDK `27.2.12479018` and
CMake `3.22.1` are installed in the Android SDK. Without them Gradle skips that block,
the APK still builds, and the in-app Terminal reports that PTY support is missing.
The server's terminal daemon uses a separate pure-C `opencode-pty` asset built by
`native/pty-c/build.sh` in the `Native helpers` workflow; CI packages it under
`assets/native/<abi>/`.

The PTY bridge, xterm emulator and terminal view are an original implementation.
The terminal core follows the behaviour described by xterm's control-sequence
documentation and the ECMA-48 standard; the native bridge talks to the kernel
through `posix_openpt`/`forkpty` and the app's own JNI surface.

### Server lifecycle

The server is a child of the app process, and Android does not always kill it
when the app process dies. On start the service therefore looks the server up
(pid file `$HOME/.opencode/server.pid` plus a `/proc` scan) and reuses it when
it runs the current binary, instead of starting a second `serve` that would
fail with `EADDRINUSE`. A server of an older binary is stopped first, and the
service waits until the port is free before spawning.

When the server is replaced (a restart, or a new app process adopting an
orphan), the password changes and the supervisor bumps a generation counter. On
resume the activity compares that generation with the one the chat is connected
to, reloads the password and reopens the same session, so the client never keeps
talking to a server that would only answer 401s.

A server inherits the environment it is spawned with, which is why
`$HOME/.opencode/.server-env` records what the last spawn exported: an orphan
that was started by an older build without the terminal helper is replaced
instead of adopted, so `OPENCODE_PTY_BIN` cannot stay missing until the next
reboot.

Once the runtime is installed, a start is cheap: `opencode --version` needs
≈0.25 s, `serve` accepts a TCP connection in ≈0.5 s and answers `/api/info` in
≈0.7 s. The activity spawns the server and runs the authenticated probe in
parallel, so the native chat is on screen about a second after launch. The slow
first start is the download of the runtime, not the server.

### Screen off and background

The foreground service keeps a `PARTIAL_WAKE_LOCK` while it runs (the switch in
the settings) and holds a Wi-Fi lock so the radio does not drop into power save
during a long answer (`WIFI_MODE_FULL_HIGH_PERF`; the low-latency mode only
works while the screen is on, which is the opposite of what a screen-off lock
needs). The app asks once for the battery optimization exemption, because Doze
can otherwise stop the server while the screen is off; the settings screen
keeps the button for a later change of mind. A
`ConnectivityManager.registerDefaultNetworkCallback` watches the default
network and rewrites the resolver configuration when Wi-Fi, mobile data or a
VPN changes.

The service also heals itself instead of waiting for the 15-minute watchdog. An
unexpected server exit (a crash, a missing library, an OOM kill of the whole
cgroup) is restarted with the same exponential backoff used for a phantom kill,
and a one-minute heartbeat starts the server again when nothing listens on the
port — the case of an adopted server, which has no reader thread to report its
exit. When Android restarts the service after killing the app process,
`onStartCommand(null)` resumes the server right away rather than leaving the
port dead until the next watchdog run.

The foreground notification is the handle that keeps the service alive, and it
also reports what the server is doing. The collapsed form names the session open
in the UI, its project directory and the state of the agent: `đang chạy · 3
phút` while `/api/session/active` lists the session, `nhàn rỗi · 5 phút trước`
otherwise, with a non-`succeeded` outcome appended as `lỗi`. The expanded form
lists up to five sessions — the active one, then every other working session,
then the most recently updated ones — so a turn started from the terminal or a
second tab is visible without opening the app. The service polls
`/api/session/active` every four seconds, because that endpoint is the
authoritative answer for "a run is in flight"; the session timestamps are only a
fallback. It posts only when the fingerprint changes, plus once a minute while
something runs so the elapsed time advances. When no chat is open the
notification follows a session that is still working (then the persisted last
session, then the most recently updated one), and tapping it opens that exact
session in the existing activity instead of stacking a second one.

Chat results use a separate, dismissible channel so they can alert while the
ongoing server notification stays silent. When a session leaves
`/api/session/active`, the service reads its newest message and posts one result
per session: the reply preview for a normal finish, a rate-limit/quota warning,
a provider connection error, or another failure. The `idle` message's
`outcome`/`error` and the assistant message's `error`/`retry` are both
inspected, so the notification never depends on a timestamp guess. A user
interruption is silent, and a result is suppressed while that exact transcript
is open in the app.

The same channel also announces a prompt that blocks the agent. Every poll reads
`/api/form` and `/api/permission/request` for the known project directories,
the open and running ones first; a new `question` tool request, an ordinary
form, or a permission request gets one notification that opens the exact
session. The notification is dismissed when the server stops listing the
request (the user answered it) or when the transcript on screen shows it, so
the agent never waits without the user noticing. If the local server stops
answering the session poll twice in a row, a separate alert explains that a
running turn may have stopped, with actions to open the app or restart the
server. The next successful poll dismisses it.

## Security notes

* **Cleartext HTTP is limited to loopback.** `res/xml/network_security_config.xml`
  permits cleartext only for `127.0.0.1`/`localhost` (the local OpenCode
  server); the base configuration still requires TLS, and the manifest no longer
  sets `android:usesCleartextTraffic="true"`.
* **Sandboxed Markdown preview only.** The editor preview disables JavaScript,
  DOM storage, file and network access, and renders escaped HTML with
  `MarkdownRenderer`; every link needs confirmation. The chat itself is native
  and never loads a web page.
* **No exported services.** Both foreground services are `exported="false"`;
  the `pkg` bridge talks to them from the same UID.
* **Secrets stay in the sandbox.** The server password is generated once, kept in
  the app's private preferences and written to `$HOME/.opencode/server-password`
  with mode `0600`; only the generated environment reads it.
* **No analytics, no crash reporting, no diagnostics directory.** Nothing is
  written outside the app's private data directory.

`targetSdk` is **36**. The W^X restriction still applies; the runtime now works
around it with an APK-based exec shim/loader instead of depending on API 28
(`docs/TARGET_SDK_36_EXEC_SHIM.md`).

## Logging

The app deliberately ships **without** a crash log or a diagnostics dump: the
removed `OpenCodeCrashLog` wrote `opencode-install-*.log`,
`opencode-server-*.log` and `last-error.txt` into the app files directory, which
mostly duplicated what the platform already provides. Progress and errors are
shown in the app UI, in the notification, and on stderr of the `pkg` bridge.

When something goes wrong, use logcat:

```sh
adb logcat -s OpenCodeBootstrap OpenCodeService OpenCodeWebActivity OpenCodePackages
```

## Building

```sh
git clone https://github.com/manhduonghn/OpenCodeForAndroid
cd OpenCodeForAndroid
./gradlew :app:assembleDebug
```

The debug workflow builds a debug APK on every push, the release workflow
builds a signed APK for every `v*` tag.

The `cli-bridge` module compiles the `pkg` executable with
Kotlin/Native for `androidNativeArm64` and `androidNativeX64`. Kotlin/Native
downloads its own Android toolchain and sysroot (see `konan.properties`), so no
separate Android NDK is needed for the bridge; the binaries are packaged under
`assets/cli/<abi>/oc-bridge` and extracted by the app.

The app has one Gradle/NDK module (the PTY bridge of the in-app terminal) and one
CI-built C executable (`native/pty-c`, the server's terminal daemon). The former needs
Android NDK `27.2.12479018` and CMake `3.22.1`; a checkout without them still builds,
just without the in-app terminal. The latter is built by the `Native helpers` workflow.
Install the NDK/CMake once with:

```sh
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --install \
  "ndk;27.2.12479018" "cmake;3.22.1"
```

To build the terminal helper locally, point `NDK` at an Android NDK and run:

```sh
NDK="$ANDROID_HOME/ndk/27.2.12479018" \
  native/pty-c/build.sh arm64-v8a app/src/main/assets/native/arm64-v8a/opencode-pty
NDK="$ANDROID_HOME/ndk/27.2.12479018" \
  native/pty-c/build.sh x86_64 app/src/main/assets/native/x86_64/opencode-pty
```

Debug builds are signed with the committed `keystore/debug.keystore` (password
`android`, alias `androiddebugkey`), so local and CI builds share the same
signature and can be installed as an update without uninstalling first.

## Android SDK, Gradle and Robolectric

A normal Android project can be built from the shell, but the SDK and AGP need a few
adjustments that the app now makes automatically. The terminal of an older session must source
the refreshed environment once: `. "$PREFIX/etc/opencode-env.sh"`.

### SDK command-line tools

Android has no `/usr/bin/env`, while the launchers of the SDK command-line tools start with
`#!/usr/bin/env`. The package repair pass rewrites such shebangs to `$PREFIX/bin/env`; it scans
the common SDK locations (`$HOME/Android/Sdk`, `$HOME/android-sdk`, `$HOME/sdk`,
`$PREFIX/opt/android-sdk`, …) on every maintenance run. After unpacking a new SDK, run the pass
once for its directory (or use `bash sdkmanager` for the very first call):

```sh
pkg repair "$ANDROID_HOME"       # or: pkg repair "$HOME/Android/Sdk"
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --list
```

### Native `aapt2`

AGP downloads an x86_64 `aapt2` from Maven, even on an ARM64 device, and fails with
`AAPT2 … Daemon startup failed`. `pkg install openjdk` (and `pkg bundle java`) now also installs
the native Termux `aapt2`. The app writes a managed block to `$HOME/.gradle/gradle.properties`:

```properties
android.aapt2FromMavenOverride=/data/data/com.opencode.android/files/usr/bin/aapt2
```

A value that the user already put in that file wins, and the block is removed again when
`aapt2` is not installed. No `-P` flag is needed on the command line.

### Java environment

`$PREFIX/etc/opencode-env.sh` exports `JAVA_TOOL_OPTIONS` for every JVM:

```sh
-Duser.home=$HOME -Djava.io.tmpdir=$TMPDIR -Drobolectric.conscryptMode=OFF
```

The first two fix Gradle's metrics directory and Robolectric's download lock (both otherwise
point at `/data/data/com.termux/files/home`, which does not exist here). The third disables the
Conscrypt provider, whose JNI library is only published for x86_64. Existing options are kept;
only missing `-D` flags are added. The OpenCode server starts its terminal with the same
environment, so a build launched from the in-app terminal needs no extra flags either. A Gradle
daemon that was started before this update keeps its old JVM; stop it once with
`./gradlew --stop`.

### Memory

A first `assembleDebug` downloads a large dependency graph and can be killed by the Android
low-memory killer. Limit the workers and set a modest Gradle heap, either on the command line or
in the project's `gradle.properties`:

```sh
./gradlew :app:assembleDebug --max-workers=1 \
  -Dorg.gradle.jvmargs="-Xmx2g -XX:MaxMetaspaceSize=512m"
```

```properties
org.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=512m
org.gradle.workers.max=1
```

On a device with 4 GB of RAM or less, start with `-Xmx1536m` and raise it only if the build
reports `OutOfMemoryError`.

### Robolectric on ARM64

Robolectric 4.16.1 has no Linux ARM64 native runtime. The `conscryptMode=OFF` flag removes the
first failure (`UnsatisfiedLinkError: no conscrypt_openjdk_jni-linux-aarch_64`), and tests that
do not load the native runtime then pass. A test that still needs it fails with
`AssertionError at DefaultNativeRuntimeLoader.ensureLoaded(...)`. That is an upstream ARM64 gap,
not project code, and `-Drobolectric.graphicsMode=LEGACY` does not avoid it. Pure JVM tests and
`assembleDebug` are unaffected; run the Robolectric resource tests on an x86_64 CI runner until
upstream publishes an ARM64 runtime.

## License

MIT — see [LICENSE](LICENSE).
