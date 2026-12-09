# OpenCode for Android

**OpenCode for Android** runs the official [OpenCode](https://opencode.ai) coding
agent natively on Android — no root, no proot, no chroot and no Termux app. The
APK carries its own Linux prefix, downloads the runtime on first start and
connects to the local server with a native chat client written entirely in Kotlin.

| | |
| --- | --- |
| **Requirements** | Android 8.0 (API 26)+ · `arm64-v8a` device or `x86_64` emulator |
| **First start** | ≈27 MB of Termux packages + ≈114 MB of OpenCode, downloaded once |
| **License** | MIT |

## Highlights

- **Native chat client** — streaming Markdown, inline tool and reasoning rows,
  questions and permission prompts, subagent sessions, session export, voice
  dictation and an in-app media viewer. No WebView.
- **Self-contained runtime** — Termux packages are downloaded, SHA-256 verified
  and extracted into the app's own prefix. No `apt`, no `dpkg`, no `com.termux`.
- **`pkg` built in** — add `git`, `gh`, `node`, `python` and more from the Termux
  repository; the runtime repairs itself after an app update.
- **Real terminal** — a PTY with xterm emulation, extra keys, selection and
  sessions that survive rotation and backgrounding.
- **Runs in the background** — a foreground service with wake/Wi-Fi locks,
  session and prompt notifications, and automatic server restart.
- **Material You** — dynamic colour on Android 12+, shared by the editor and the
  Markdown preview.

## Install

1. Download the APK from [Releases](https://github.com/manhduonghn/OpenCodeForAndroid/releases/latest).
2. Allow installation from the download source if Android asks, then install.
3. Launch the app and let the boot card finish — the first start downloads the
   toolchain and OpenCode.
4. Open **Terminal** and sign in to a model provider once:

   ```sh
   opencode auth login
   ```

Then open a project and chat; the model and agent chips above the composer
choose what the agent runs with.

## Documentation

| Document | Contents |
| --- | --- |
| [Overview](docs/OVERVIEW.md) | How the runtime works, installed packages, terminal, lifecycle, security and logging |
| [Building](docs/BUILD.md) | Local builds, NDK, Android SDK and Robolectric notes |
| [Docs index](docs/README.md) | Every technical document in the repository |

## Build

```sh
git clone https://github.com/manhduonghn/OpenCodeForAndroid
cd OpenCodeForAndroid
./gradlew :app:assembleDebug
```

Every push publishes a debug APK as a workflow artifact, and every `v*` tag
publishes a signed release APK with GitHub Releases. See [Building](docs/BUILD.md)
for the NDK, SDK and memory setup.

## Security

- Cleartext HTTP is limited to loopback; everything else requires TLS.
- The Markdown preview is sandboxed and every link asks for confirmation.
- The server password stays in private preferences and
  `$HOME/.opencode/server-password` (mode `0600`).
- No analytics, no crash reporting and no diagnostics files.

## License

MIT — see [LICENSE](LICENSE).
