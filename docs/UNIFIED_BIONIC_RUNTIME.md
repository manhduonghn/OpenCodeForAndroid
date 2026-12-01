# Runtime Bionic thống nhất cho OpenCode for Android

**Ngày:** 2026-12-01
**Phạm vi:** nghiên cứu `Yhoanes/opencode-android` và các dự án build OpenCode cho Bionic, đề xuất kiến trúc C/C++ thay cho glibc + chuỗi vá `exec`/`pty`/`pathmap` hiện tại.
**Liên quan:** [`TARGET_SDK_36_EXEC_SHIM.md`](TARGET_SDK_36_EXEC_SHIM.md), [`LIBRARY_FIXUPS.md`](LIBRARY_FIXUPS.md), [`PTY_C_PIPE_SUPPORT_RESEARCH.md`](PTY_C_PIPE_SUPPORT_RESEARCH.md)

---

## 0. Kết luận trước khi đi vào chi tiết

1. **Không có "runtime C/C++ thần kỳ" nào trong `Yhoanes/opencode-android` có thể thay glibc cho một binary glibc.** Điều quyết định của dự án đó là **OpenCode được build lại cho Bionic** (`PT_INTERP=/system/bin/linker64`, NDK r27c), cộng với **`targetSdk = 28`** để `execve()` file trong app data vẫn được phép. Cái còn lại chỉ là lớp tiện ích (env, `pkg`, path rewrite, PTY).
2. Vì vậy muốn bỏ glibc và bỏ `liboc-pathmap.so`/`oc-gopatch`/glibc loader, **bắt buộc phải thay binary OpenCode glibc bằng một bản Bionic**. Chỉ viết lại launcher bằng C/C++ là không đủ.
3. Nếu vẫn giữ `targetSdk 36`, Android vẫn chặn `execve()` trong app data. Khi đó cần **đúng một cơ chế** thay cho nhiều mảnh hiện nay: một `LD_PRELOAD` Bionic duy nhất cho mọi tiến trình, dùng chung lõi exec với một binary `ocenv`.
4. Đề xuất: **giữ `targetSdk 36`, chuyển OpenCode sang bản Bionic tự build, gom toàn bộ native runtime vào `native/ocenv/`** (một binary + một preload + một thư viện lõi), rồi xoá toàn bộ nhánh glibc. Nếu chấp nhận hạ `targetSdk` xuống 28 như Yhoanes thì có thể bỏ luôn preload, nhưng sẽ mất các hành vi Android mới và khả năng phát hành Play Store.

---

## 1. `Yhoanes/opencode-android` thực sự làm gì

Đã kiểm tra trực tiếp repo, tài liệu và binary:

| Thành phần | Sự thật đã xác minh | Hệ quả |
| --- | --- | --- |
| OpenCode core | `core/opencode.tar.gz` → ELF 177 MB, `ELF 64-bit LSB arm64, dynamic (/system/bin/linker64), for Android 28, built by NDK r27c` | Không dùng glibc; chạy trực tiếp bằng linker của Android |
| `targetSdk` | `config/app.env`: `MIN_API=28`, `TARGET_SDK=28` | `execve()` file trong `files/` được phép, không cần shim W^X |
| Application ID | `com.oc.ide` / `com.oc.dev`, đúng 10 byte bằng `com.termux` | `.deb` Bionic của Termux chạy được sau khi rewrite prefix cùng độ dài |
| Userspace | Bootstrap + package Bionic của Termux, `oc-box` (Rust) | Không cần glibc cho `bash`, `git`, `rg`, `python`, `node`, `clang`… |
| Prefix rewrite | `oc-box fix-paths`, `TermuxPrefixRewriter` | Vá text/symlink, không vá ELF |
| Exec | Không có `exec` shim trong repo; chỉ `libtermux-exec.so` + `libagy-go-dns.so` preload | Vì targetSdk 28 nên không cần route W^X |
| PTY | `opencode-pty` Rust build Bionic | Không cần re-exec qua linker như bản C hiện tại |
| Env | `env/overlay/etc/profile.d/00-env.sh` + `CoreEnvironment.java` | Một nguồn env tương đối gọn, nhưng vẫn lặp ở hai nơi |
| License | `BY-NC` + bắt buộc attribution | **Không được copy code/binary vào repo này** nếu chưa có phép bằng văn bản |

Bài học quan trọng: **thứ tự ưu tiên là "binary đúng nền tảng" trước, "lớp chạy" sau**. `Yhoanes` đơn giản hơn vì họ kiểm soát được binary OpenCode và hạ `targetSdk`; không phải vì họ có một lớp C/C++ kỳ diệu.

---

## 2. Vì sao runtime hiện tại phải vá nhiều

Hiện tại app có **hai thế giới process**:

```
Thế giới Bionic                         Thế giới glibc
bash, pkg, git, rg, terminal            opencode (Bun)
  LD_PRELOAD=liboc_exec.so                LD_PRELOAD=liboc-pathmap.so
  exec → linker64 / liboc_ld.so           path/exec/socket/syscall hook
  static Go → oc-gopatch + gosys          loader glibc trong APK
        \                                     /
         \── oc-run, oc-rg, PTY re-exec ─────/
```

Hệ quả là mỗi mảnh vá ra đời để bù cho một mảnh khác:

| Mảnh | Tồn tại vì |
| --- | --- |
| `glibc-loader` + `liboc_ld.so` | OpenCode là binary glibc, loader trong prefix bị W^X chặn |
| `pathmap` (4.000 dòng) | Binary glibc hardcode `/usr`, `/etc`, `/tmp`, socket, `/proc/self/exe`… |
| `oc-gopatch` + `gosys` | Binary static/Go không nhận `LD_PRELOAD`, phải vá call site syscall |
| `oc-exec` (571 dòng) | Shim W^X cho mọi tiến trình Bionic, đồng thời phân nhánh glibc |
| `oc-run`, `oc-rg` | Entry point nằm trong app data không exec được, phải là PIE trong `nativeLibraryDir` |
| PTY tự re-exec | Daemon C phải tự nạp lại shim sau khi bị spawn từ server glibc |
| Env ở Kotlin + shell | Mỗi thế giới cần một bộ biến khác nhau (`LD_LIBRARY_PATH`, loader, pathmap) |

Chuỗi này chạy được nhưng có ba hệ quả:

- **Hai nguồn sự thật** cho env và exec, dễ lệch nhau sau mỗi bản OpenCode/Termux.
- **Nhiều điểm có thể hỏng độc lập**: `gh → git`, `rg` cache, `pkg`, terminal, Java, script shebang.
- **Không thể suy luận "một tiến trình được chạy thế nào"** nếu không đọc cả 5–6 file C/Go/Kotlin.

---

## 3. Các phương án

### Phương án A — Theo mô hình Yhoanes: Bionic + `targetSdk 28`

- Thay opencode glibc bằng bản Bionic.
- Hạ `targetSdk` về 28, `minSdk` giữ 26.
- Bỏ toàn bộ preload W^X, loader glibc, pathmap, gopatch.
- Env + `pkg` + PTY gom vào một binary C `ocenv`.

**Ưu:** đơn giản nhất, đúng nghĩa "một môi trường"; `/proc/self/exe` chính xác; không cần shim.
**Nhược:** mất hành vi target mới (FGS type, quyền storage, chính sách Android 14–16), không thể lên Play Store; Android tương lai có thể siết tiếp.

### Phương án B — Bionic + `targetSdk 36` + một runtime C thống nhất (khuyến nghị)

- Thay opencode glibc bằng bản Bionic.
- Giữ `targetSdk 36`; W^X được xử lý bởi **một** preload Bionic duy nhất (`libocenv.so`) dùng chung lõi với binary `ocenv`.
- Không còn glibc, pathmap, gopatch, loader glibc, `oc-run`/`oc-rg` riêng.
- `/proc/self/exe` được virtualize trong chính preload khi chạy qua `linker64`.

**Ưu:** giữ toàn bộ hành vi hiện tại, một cơ chế exec duy nhất, vẫn có thể lên Play.
**Nhược:** vẫn cần một preload vì Android bắt buộc; phải xử lý `/proc/self/exe` và static ELF cẩn thận.

### Phương án C — Giữ glibc, chỉ gom code

- Giữ opencode glibc, gom `oc-exec` + `oc-run` + `oc-rg` + PTY vào một binary, giữ pathmap/loader.
- **Không giải quyết yêu cầu "thay glibc"**; chỉ giảm số file. Loại.

**Khuyến nghị: B.** Nếu ưu tiên tuyệt đối "không preload" và chấp nhận hạ target thì chọn A.

---

## 4. Kiến trúc đích (phương án B)

```
Kotlin/Java: chỉ còn lifecycle, tải/vá package, WebView
        │ ProcessBuilder (exec file trong nativeLibraryDir)
        ▼
┌───────────────────────────────┐
│ ocenv (PIE, nativeLibraryDir) │  applets:
│  serve  exec  pty  env  sync  │  - dựng env duy nhất
│  doctor                       │  - route exec duy nhất
└──────────────┬────────────────┘
               │ exec / spawn
               ▼
┌───────────────────────────────┐
│ $PREFIX: bash, git, rg, pkg…  │  toàn bộ Bionic
│ opencode (Bionic, Bun)        │  không còn glibc
└──────────────┬────────────────┘
               │ mọi exec/spawn
               ▼
┌───────────────────────────────┐
│ libocenv.so (LD_PRELOAD)      │  một shim duy nhất:
│  execve/execv*/posix_spawn*   │  - route app_data → linker64/memfd/script
│  readlink /proc/self/exe      │  - giữ shim cho process con
└───────────────────────────────┘
```

### 4.1 Một nguồn env duy nhất

Toàn bộ env do `libocrt` (C) dựng. Kotlin không tự ghép env nữa; shell profile chỉ source kết quả:

```sh
# $PREFIX/etc/ocenv.env do `ocenv env --shell` sinh ra
eval "$("$OCENV" env --shell)"
```

Các nhóm biến:

| Nhóm | Ví dụ | Quy tắc |
| --- | --- | --- |
| Định danh | `PREFIX`, `HOME`, `TMPDIR`, `XDG_*` | Luôn tuyệt đối, tạo thư mục nếu thiếu |
| Exec | `PATH`, `LD_LIBRARY_PATH`, `LD_PRELOAD` | Chỉ set khi file/thư mục tồn tại |
| TLS/OpenSSL | `SSL_CERT_FILE`, `CURL_CA_BUNDLE`, `OPENSSL_CONF` | Fallback CA bundle trong APK |
| Git | `GIT_EXEC_PATH`, `GIT_TEMPLATE_DIR`, `GIT_CONFIG_NOSYSTEM` | Chỉ set khi đường dẫn có thật |
| Java/Android | `JAVA_HOME`, `JDK_JAVA_OPTIONS`, `ANDROID_HOME` | Chỉ set khi có JDK/SDK |
| Cache | `npm_config_cache`, `PIP_CACHE_DIR`, `GRADLE_USER_HOME` | Ra ngoài prefix |
| OpenCode | `OPENCODE_CONFIG_DIR`, `OPENCODE_SERVER_PASSWORD`, `OPENCODE_PTY_BIN` | Do app truyền vào, không hardcode |

Loại bỏ dần `$PREFIX/etc/opencode-env.sh` tự sinh trong Kotlin; nếu cần cho người dùng mở shell ngoài app, sinh file từ `ocenv env` một lần.

### 4.2 Một thuật toán exec duy nhất

`ocenv` và `libocenv.so` dùng **cùng** hàm `oc_exec_route()`:

```c
enum oc_kind {
    OC_KIND_PASSTHROUGH,  /* /system, /apex, /vendor, chính ocenv */
    OC_KIND_BIONIC,       /* ELF động, PT_INTERP=/system/bin/linker64 */
    OC_KIND_STATIC,       /* ELF tĩnh */
    OC_KIND_SCRIPT,       /* #!… */
    OC_KIND_GLIBC,        /* chỉ còn nếu người dùng cài gói glibc cũ */
};

struct oc_target {
    enum oc_kind kind;
    char real[PATH_MAX];      /* đường dẫn thật sau khi resolve */
    char interp[PATH_MAX];    /* cho script */
    char interp_arg[PATH_MAX];
};

int oc_classify(const char *path, struct oc_target *out);
int oc_exec_route(const char *path, char *const argv[], char *const envp[]);
```

Quy tắc:

1. `/system`, `/apex`, `/vendor`, `/proc/self/fd/*` → exec trực tiếp.
2. ELF động Bionic → `execve("/system/bin/linker64", [linker, real, args…], env)`.
   - Đặt `OC_REAL_EXE=real` để preload trả đúng `/proc/self/exe`.
3. ELF tĩnh → `memfd_create` + copy + `execve("/proc/self/fd/N", …)`.
   - Đây là cách duy nhất chạy static ELF trong app data dưới targetSdk 36.
   - Bỏ hoàn toàn `gosys`/`gopatch`; nếu gặp syscall bị seccomp chặn thì xử lý ở tầng package, không vá từng binary.
4. Script → đọc shebang, map `/usr/bin/env`, `/bin/sh`, `/usr/bin/bash` về prefix, rồi route interpreter đệ quy.
   - Truyền **đường dẫn script** làm đối số, không dùng `argv[0]` (bài học đã ghi trong `TARGET_SDK_36_EXEC_SHIM.md`).
5. glibc (legacy, không mặc định) → loader trong APK nếu còn; nếu không có thì báo lỗi rõ ràng thay vì im lặng.
6. Mọi nhánh đều bảo đảm `LD_PRELOAD` chứa `libocenv.so` cho process con Bionic, trừ khi target là glibc/static.

Không còn `oc-run`, `oc-rg`, `oc-launcher`, `oc-gopatch` riêng lẻ. Một binary `ocenv` với `argv[0]` đa hình thay thế:

```
$PREFIX/libexec/ocbin/git   -> nativeLibraryDir/libocenv.so
$PREFIX/libexec/ocbin/gh    -> nativeLibraryDir/libocenv.so
$HOME/.cache/opencode/bin/rg-> nativeLibraryDir/libocenv.so
```

`ocenv` nhận diện tên gọi, tìm binary thật trong `$PREFIX/bin`, rồi route. `PATH` đặt `$PREFIX/libexec/ocbin` lên đầu. Nhờ vậy cả Go static gọi `git` bằng `execvp` cũng đi qua `ocenv` mà không cần vá binary.

### 4.3 `/proc/self/exe` khi chạy qua linker64

Đây là điểm dễ hỏng nhất của phương án B. Khi exec `linker64 opencode`, kernel báo `/proc/self/exe` là **linker**, không phải opencode. Bun/OpenCode có thể dùng đường dẫn này để:

- tìm web assets/entrypoint,
- re-exec worker,
- tính `dirname` của binary.

Giải pháp: `libocenv.so` chặn tối thiểu:

- `readlink`/`readlinkat` cho `/proc/self/exe`, `/proc/thread-self/exe`;
- `stat`/`lstat`/`access`/`open` trên `/proc/self/exe` nếu cần;
- exec lại `/proc/self/exe` → route về `OC_REAL_EXE`.

Đây là phần đã có trong `pathmap` nhưng chỉ cần một tập nhỏ, viết lại cho Bionic, không kéo theo toàn bộ path translation. Nếu OpenCode Bionic không thực sự cần, có thể tắt bằng `OCENV_FAKE_EXE=0` để dễ chẩn đoán.

### 4.4 PTY và pipe

Gộp `native/pty-c/` vào `ocenv pty`:

- Giữ protocol v9 (`create_pty`, `create_pipe`, `wait`, `signal`, `set_metadata`, `list`).
- Dùng chung `oc_exec_route()` và env builder, không còn nhánh re-exec qua linker.
- Output pipe ghi đúng `output_path`, process group riêng, `env_clear` + env do `ocenv` dựng.
- Terminal UI của app gọi cùng binary; không cần `OPENCODE_PTY_BIN` trỏ tới file riêng.

### 4.5 Layout prefix

```
$PREFIX/
  bin/                 binary Bionic thật (pkg quản lý)
  libexec/ocbin/       symlink → nativeLibraryDir/libocenv.so
  libexec/ocenv.env    env do `ocenv env` sinh (tùy chọn)
  etc/tls/             CA bundle
  tmp/
$HOME/
  .opencode/bin/opencode -> $PREFIX/bin/opencode (hoặc store)
  .cache/opencode/bin/rg -> nativeLibraryDir/libocenv.so
```

Không còn `glibc/`, `lib/liboc-pathmap.so`, `lib/liboc_exec.so`, `bin/oc-run`.

---

## 5. OpenCode Bionic: nguồn và cách build

Hiện OpenCode được tải từ npm (`@opencode/cli-linux-*`) và là **glibc**. Cần thay bằng binary Bionic. Có ba hướng:

1. **Tự build trong CI (khuyến nghị dài hạn).**
   - Bun đã có build Android chính thức; các dự án MIT đã chứng minh pipeline:
     - `bd-loser/opencode-bionic` (MIT): patch upstream + `bun-termux` + `opentui` Android, build trong Termux Docker, publish `.deb`.
     - `Hope2333/opencode-termux` (MIT): transplant module graph vào Bun Android ELF.
     - `Astreele/opencode-android` (MIT): patch `bun-pty`, `opentui`, watcher.
   - Ta có thể vendor **recipe/patches** (kèm attribution MIT) và pin `opencode`, `opentui`, `bun` trong `versions.json` của repo.
   - CI tạo artifact `opencode-bionic-aarch64` + SHA-256; app tải từ release của chính repo, không phụ thuộc binary bên thứ ba.
2. **Pin binary MIT từ release bên ngoài.**
   - Nhanh, nhưng phụ thuộc availability/trust; phải pin SHA-256 và có fallback.
3. **Dùng binary của Yhoanes.**
   - **Không** dùng vì license `BY-NC` và không có nguồn build trong repo.

Kích thước tham khảo: binary Bionic ~177–207 MB, `.deb` ~69–84 MB (tùy có web UI). App hiện tải OpenCode lúc cài, nên APK vẫn nhỏ; cần giữ cơ chế tải + resume + verify như hiện tại.

Lưu ý tích hợp:

- Web UI của OpenCode server nằm trong binary; nếu build không kèm web assets, WebView sẽ trắng. Phải build với `OPENCODE_WEB_UI=1` hoặc kiểm tra asset.
- Có thể **không cần** `bun-pty` Bionic vì app đã có `ocenv pty`; nhưng binary vẫn có thể dlopen bun-pty khi tool shell chạy. Cần test cả hai đường.
- API/cookie handshake (`/api/info`, `/api/pair`, `/auth/connect`) phải test lại theo phiên bản Bionic.
- `opencode` có thể hardcode `/data/data/com.termux/files/usr` trong FFI/asset path; prefix parity 31 ký tự và patch của recipe xử lý phần lớn. Phần còn lại do `ocenv` map shebang/FHS.

---

## 6. Kế hoạch chuyển đổi

### Giai đoạn 0 — Chốt quyết định (1 buổi)

- Chọn A hay B (khuyến nghị B).
- Chọn nguồn binary Bionic: tự build hay pin MIT release.
- Chấp nhận tăng thời gian CI (build Bun/opencode có thể 30–90 phút).

### Giai đoạn 1 — Đưa OpenCode Bionic vào app

- Thêm workflow build/pin binary Bionic; sinh SHA-256 + manifest.
- Sửa `OpenCodeBootstrap`/`OpenCodePackages`: tải binary Bionic thay npm glibc; bỏ `glibc` khỏi `CORE_PACKAGES` và repo `termux-glibc`.
- Giữ app chạy với `oc-launcher` hiện tại nhưng trỏ nhánh Bionic qua `linker64`; đây là bước trung gian để test.
- Tiêu chí: `opencode serve` chạy, WebView load, terminal/PTY hoạt động, `git`/`gh`/`rg` OK.

### Giai đoạn 2 — Viết `native/ocenv/`

- `ocrt.h/.c`: env builder, classify, route, spawn, log.
- `main.c`: applets `serve`, `exec`, `pty`, `env`, `sync`, `doctor`.
- `preload.c`: exec/spawn hook + `/proc/self/exe` virtualization.
- `pty.c`: port protocol v9 từ `native/pty-c` sang lõi mới.
- `build.sh` + test host (GCC) cho classify/shebang/env; CI build NDK cho arm64-v8a/x86_64.
- Thay `oc-exec`, `oc-run`, `oc-rg`, `oc-launcher`, `opencode-pty` bằng `ocenv`.
- Tiêu chí: cùng một binary xử lý được bash, script, ELF động, ELF tĩnh, `gh → git`, terminal, pipe.

### Giai đoạn 3 — Xoá nhánh glibc

- Xoá `native/glibc-loader`, `native/pathmap`, `native/gosys`, `native/gopatch`, `native/oc-exec`, `native/oc-launcher`, `native/wrappers`, `native/pty-c` (sau khi port).
- Xoá code Kotlin: `relocateGlibc`, `ensureGlibcRelocated`, `glibcLibDir`, `pathmapPath`, `OC_GLIBC_LOADER`, `OC_EXEC_SHIM`, `oc-run`/`oc-gopatch` trong `RuntimeContract`, `OpenCodeBootstrap`, `OpenCodeService`.
- Xoá `glibc`, `linux-api-headers-glibc` khỏi danh sách gói và mirror.
- Cập nhật docs cũ hoặc đánh dấu historical.

### Giai đoạn 4 — Kiểm thử thiết bị và phát hành

- API 35/36 thật: cài mới, nâng cấp từ 1.0.32, xoá cache, đổi mạng.
- Kịch bản: server, WebView, terminal, `pkg install`, `git`, `gh`, `rg`, `python`, `node`, Java/Gradle, pipe tool, static binary.
- Chỉ release khi tất cả pass; giữ nhánh rollback.

---

## 7. Kiểm thử chấp nhận

```sh
# 1. Không còn glibc trong runtime
file "$PREFIX/bin/opencode"          # phải là /system/bin/linker64
ls "$PREFIX/glibc" 2>/dev/null        # phải không tồn tại
echo "$LD_PRELOAD"                    # chỉ libocenv.so

# 2. Exec route
"$OCENV" doctor
"$OCENV" exec /system/bin/true
"$OCENV" exec "$PREFIX/bin/bash" -lc 'echo ok'
"$OCENV" exec "$PREFIX/bin/git" --version
gh --version && gh repo view        # gh → git qua PATH bridge

# 3. Server + WebView
curl -s -u "opencode:$PASSWORD" "http://127.0.0.1:$PORT/api/info"
# terminal: mở, chạy `echo $LD_PRELOAD`, `opencode --version`

# 4. PTY/pipe (tool shell)
# chạy một lệnh shell không tương tác trong OpenCode; không được "unsupported request"

# 5. Static ELF
"$OCENV" exec /path/to/static-binary --version
```

Tiêu chí không hồi quy:

- `git` thấy thay đổi trong tab VCS.
- `rg` cache hoạt động sau khi OpenCode tự cập nhật.
- `pkg install` không làm hỏng bridge.
- Không còn warning `CANNOT LINK EXECUTABLE`.
- `/proc/self/exe` trong tiến trình opencode trỏ đúng binary.

---

## 8. Rủi ro và cách giảm

| Rủi ro | Mức | Giảm |
| --- | --- | --- |
| Build Bionic OpenCode lệch upstream/không reproduce | Cao | Pin version + patch + SHA; CI build từ source; lưu artifact |
| `/proc/self/exe` sai dưới linker64 | Cao | Virtualize trong preload; test sớm bằng `ocenv doctor` |
| Bun/OpenCode spawn bằng absolute path ra app data | Trung bình | Preload chặn `execve`; bridge PATH; test `gh → git` |
| Static ELF bị seccomp/SIGSYS | Trung bình | memfd exec; không vá binary; ghi nhận package lỗi |
| Tăng kích thước/thời gian tải | Trung bình | Tải lúc cài, resume, verify; không nhúng vào APK |
| License | Cao | Không dùng code/binary Yhoanes; chỉ dùng recipe MIT kèm NOTICE |
| Mất hành vi nếu hạ targetSdk 28 | Cao | Khuyến nghị giữ 36 |
| CI không có thiết bị Android | Cao | Test host + artifact; cần thiết bị API 35/36 trước release |

---

## 9. Quyết định cần chốt

1. **`targetSdk`**: giữ 36 (một preload, khuyến nghị) hay hạ 28 (không preload, đơn giản như Yhoanes)?
2. **Nguồn OpenCode Bionic**: tự build trong CI (khuyến nghị) hay pin binary MIT từ release bên ngoài?
3. **Phạm vi triển khai ngay**: làm giai đoạn 1 trước (thay core Bionic, giữ runtime cũ) hay làm song song giai đoạn 2 (`ocenv`)?

Khi có ba quyết định này, việc triển khai có thể chia thành các PR nhỏ, mỗi PR giữ app chạy được và có tiêu chí test riêng.

---

## 10. Trạng thái triển khai (2026-12-01)

Ba quyết định đã chốt:

1. **Giữ `targetSdk 36`** — W^X được xử lý bằng đúng một preload.
2. **Tự build core Bionic trong CI**, không dùng binary của Yhoanes.
3. **Làm song song** track core Bionic và track `ocenv`.

### 10.1 Track A — pipeline core Bionic

- Thêm `.github/workflows/bionic-core.yml` (chạy tay `workflow_dispatch`):
  - runner `ubuntu-24.04-arm`, container `termux/termux-docker:aarch64`;
  - fetch **recipe MIT** `bd-loser/opencode-bionic` tại commit pin
    (`0f6944c5…`), dựng upstream OpenCode với `bun-termux`/`opentui` Android;
  - build với `OPENCODE_WEB_UI=1` để WebView có asset;
  - verify `PT_INTERP=/system/bin/linker64`, đúng AArch64, không có `ld-linux`;
  - upload artifact `opencode` + `SHA-256`, không commit binary vào git.
- Workflow này **chưa được đưa vào release**: release hiện tại vẫn dùng core cũ
  cho tới khi có bản build Bionic được test trên thiết bị thật.

License của recipe: `bd-loser/opencode-bionic` là MIT. Workflow chỉ **fetch tại
build time**, không vendor code; nếu sau này vendor để build offline thì phải
kèm `NOTICE` và giữ nguyên copyright. Không có code/binary nào từ
`Yhoanes/opencode-android` (BY-NC) trong repo này.

### 10.2 Track B — `native/ocenv/`

Đã thêm lõi runtime dùng chung:

| File | Nội dung |
| --- | --- |
| `ocenv.h` | contract: `oc_kind`, `oc_target`, `oc_env`, `oc_plan` |
| `ocenv_core.c` | env builder, ELF/shebang classifier, route planner, memfd static exec |
| `ocenv_main.c` | applet `env`, `exec`, `doctor`, `pty`, `version` + PATH bridge |
| `ocenv_preload.c` | hook `execve/execv/execvp/execvpe`, `posix_spawn/p`, `readlink/at` cho `/proc/self/exe` |
| `ocenv_test.c` | host test cho env/classify/plan/PATH (chạy trên CI, không cần thiết bị) |
| `build.sh` | NDK PIE `libocenv.so` + `.so` preload, nhúng `native/pty-c` với `OCENV_EMBED_PTY` |
| `run-test.sh` | build + chạy host test trước cross-build |

Quan hệ với code cũ:

- `native/pty-c/opencode-pty.c` chỉ thêm hai `#ifdef OCENV_EMBED_PTY`: đổi
  `main` thành `opencode_pty_main` và bỏ re-exec shim. Build standalone của
  `pty-c` không đổi hành vi.
- `native/ocenv/build.sh` đã được `native.yml` build cho `arm64-v8a` và
  `x86_64`, copy vào `jniLibs` thành `libocenv.so` / `libocenv_preload.so`.
- App **chưa** chuyển sang dùng `ocenv`: các biến `RuntimeContract` và nhánh
  glibc vẫn nguyên, nên bản phát hành hiện tại không bị ảnh hưởng.

### 10.3 Việc còn lại trước khi bật mặc định

1. Chạy `bionic-core.yml`, tải artifact, test `opencode serve` + WebView trên
   thiết bị API 35/36.
2. Đổi `OpenCodeBootstrap`/`OpenCodePackages` sang tải artifact Bionic và bỏ
   `glibc` khỏi `CORE_PACKAGES`.
3. Trong `RuntimeContract`, thay `loader`/`pathmap`/`execShim` bằng
   `ocenv`/`libocenv_preload.so`; PATH bridge trỏ `$PREFIX/libexec/ocbin`.
4. Chạy checklist mục 7, rồi mới xoá `glibc-loader`, `pathmap`, `gosys`,
   `gopatch`, `oc-exec`, `oc-launcher`, `wrappers`.
5. Chỉ release sau khi pass; giữ tag `v1.0.32` làm rollback.

