# Viết lại lõi: một nguồn chân lý cho runtime → chat native

Tài liệu này chốt kiến trúc cho đợt viết lại lớn. Mục tiêu không phải thêm guard mới cho từng
lỗi, mà **thay các lớp chồng chéo bằng một lõi có hợp đồng rõ ràng**, rồi để UI chỉ render trạng
thái do lõi phát ra.

> Trạng thái: các đợt viết lại lõi đã hoàn tất — vòng đời runtime + HTTP/session, exec routing,
> tách bootstrap/activity và dọn phần còn lại (xem bảng ở §5). WebShell đã được thay bằng
> `ChatScreen` native, nên các đoạn nhắc tới WebView/WebShell dưới đây là mô tả lịch sử của quá
> trình chuyển đổi.

---

## 1. Vì sao phải viết lại

Các commit `fix(runtime)` gần đây đều đúng cho từng ca nhưng để lại nhiều nguồn chân lý song song:

| Triệu chứng | Nguồn chân lý cũ | Hệ quả |
| --- | --- | --- |
| Phase/generation | `RuntimeStateMachine` **và** `OpenCodeService.publishState()` | Service ghi đè state, generation có thể tăng hai lần; test không phản ánh production |
| Health | TCP probe, `/api/info` ở service, gateway và activity | "Port mở" bị coi là "sẵn sàng" |
| Credential | `SessionGateway` + 4 chỗ trong Activity tự sửa cookie/token | Token của server cũ lọt vào page → 401 → stack trace SolidJS |
| HTTP | `OpenCodeApi`, `SessionGateway`, Activity tự dựng `HttpURLConnection` | Timeout/auth/parse lệch nhau |
| Env | `RuntimeEnv`, `RuntimeShellScript`, `bootstrapEnvironment()` | Ba danh sách biến dễ trôi khỏi nhau |
| Exec | exec shim → `oc-run` → `oc-gopatch` → `liboc-pathmap` | Mỗi lớp có một luật riêng, khó suy luận |

Điểm mấu chốt: **UI không được tự quyết định hạ tầng**. Mọi quyết định "đã sẵn sàng chưa",
"credential còn sống không", "server nào đang chạy" phải nằm trong lõi.

---

## 2. Bất biến của lõi

1. **Một state machine duy nhất.** Chỉ `RuntimeStateMachine.reduce()` tạo ra `RuntimeState`.
   Không component nào được `publish()` một snapshot tự dựng.
2. **Một server, một generation.** `generation` tăng đúng một lần cho mỗi danh tính server:
   lần spawn đầu, lần adopt orphan, và lần spawn sau restart. `RESTART_REQUESTED` cấp danh tính
   mới; `SERVER_SPAWNED` kế tiếp giữ nguyên số đó.
3. **HEALTHY = đã xác minh.** Chỉ vào `HEALTHY` qua `HEALTH_OK`, tức `/api/info` trả 200 với
   đúng credential. Socket mở chỉ là `STARTING`.
4. **STOPPED thắng.** Sau khi người dùng dừng, mọi event tự động (`HEALTH_*`, `SERVER_*`,
   watchdog) là no-op; chỉ `START_REQUESTED` mới rời được `STOPPED`.
5. **Một generation, một credential.** `SessionRef` giữ `id`, bỏ `token` khi generation đổi.
   Cookie chỉ được ghi qua `SessionGateway.applyCookie()`.
6. **Một HTTP client.** Mọi request loopback đi qua `LoopbackHttp`; auth, timeout, đọc body và
   mã lỗi chỉ có một định nghĩa.
7. **Env là dữ liệu, không phải code rải rác.** `RuntimeContract.env` là nguồn duy nhất; các
   renderer (`spawnEnvironment`, `shellExports`, `shellEnvironment`) chỉ chiếu từ đó.

---

## 3. Bản đồ module sau viết lại

```
┌ RuntimeContract ───────────────────────────────────────────────┐
│ RuntimeInputs → RuntimeEnv.build() → RuntimeContract            │
│   env / launchCommand / toJson / contractHash                   │
│   spawnEnvironment()  (server, có secret)                       │
│   shellEnvironment()  (terminal + PTY shell)                    │
│   bootstrapEnvironment() (helper bionic ngắn)                   │
└───────────────────────────┬────────────────────────────────────┘
                            │
┌ RuntimeState ─────────────▼────────────────────────────────────┐
│ RuntimeEvent → RuntimeStateMachine.reduce() → RuntimeState      │
│ RuntimeStateHolder: typed helpers + listeners                   │
│   bootstrapStarted / runtimeReady / serverSpawned / healthOk …  │
└───────────────────────────┬────────────────────────────────────┘
                            │
┌ OpenCodeService ──────────▼────────────────────────────────────┐
│ chỉ là adapter Android: spawn/kill process, notification,       │
│ watchdog, network; mọi thay đổi phase đều phát event            │
└───────────────────────────┬────────────────────────────────────┘
                            │ state + credential
┌ SessionGateway ───────────▼────────────────────────────────────┐
│ pair → verify /api/info → credential → cookie → SessionRef      │
│ LoopbackHttp là transport duy nhất                              │
└───────────────────────────┬────────────────────────────────────┘
                            │ credential + generation
┌ Chat native (Activity/UiState) ─▼──────────────────────────────┐
│ chỉ render UiState; reveal = HEALTHY(g) ∧ credential(g)         │
│            ∧ API 200 ∧ route đã báo                             │
└─────────────────────────────────────────────────────────────────┘
```

---

## 4. Đợt 1 đã thay (đã commit)

- **`RuntimeState.kt` viết lại toàn bộ**
  - `RuntimeStateMachine.reduce()` là hàm thuần, đầy đủ mọi cặp (phase, event).
  - Thêm `SERVER_ADOPTED`, `BOOTSTRAP_FAILED`; bỏ `HEALTH_RECOVERED` (dùng `HEALTH_OK`).
  - `RuntimeStateHolder` chỉ còn typed helper (`serverSpawned()`, `healthOk()`, …), không còn
    `publish()`.
  - Invariant generation: restart cấp số mới, spawn sau restart giữ số; spawn tự phát sinh
    ngoài restart cấp số mới.
  - `RuntimeState.isRevealable(generation)` gom điều kiện reveal của chat native.
- **`OpenCodeService.kt`**
  - Xoá `publishState()`; mọi chuyển phase đi qua `RuntimeStateHolder`.
  - Health timeout: `STARTING → DEGRADED` bằng `healthLost()` thay vì ghi đè phase.
  - Heartbeat/restart: `restartRequested()` thay vì tự dựng `RESTARTING`.
  - Mọi đường restart (heartbeat, action, đổi token GitHub) đi qua `restartBlocking()`:
    request → `stopExisting()` → spawn. Trước đây heartbeat chỉ `restartRequested()` rồi
    `startServerBlocking()`, gặp process cũ còn sống nên return và không hề restart.
  - Adopt/spawn phân biệt `serverAdopted()` / `serverSpawned()`.
- **`LoopbackHttp.kt` (mới)**
  - Một `HttpURLConnection` duy nhất: GET/POST, basic auth, Accept, body, drain, timeout.
- **`SessionGateway.kt` viết lại**
  - Dùng `LoopbackHttp`; bỏ toàn bộ code HTTP trùng lặp.
  - Port là tham số (mặc định `RuntimeContract.DEFAULT_PORT`), không hardcode trong class.
  - Pair → redeem → verify → cookie vẫn là một đường duy nhất.
  - `reloadPassword()` tái đọc mật khẩu từ bootstrap; activity không còn tự gọi
    `getServerPassword()` ở bốn chỗ.
  - `seedHttpAuth()` là chỗ duy nhất điền Basic realm; activity không còn chạm
    `WebViewDatabase` trực tiếp.
  - `OpenCodeUiState` (tên cũ `OpenCodeWebViewModel`) không còn `serverPassword`: activity đọc
    thẳng `gateway.password`, nên không còn bản sao mật khẩu thứ hai sống qua rotation.
  - `openSession()`/`reportSession()` gọi `gateway.remember()` thay vì tự ghi
    `OpenCodeSettings.setLastSessionId()` + `OpenCodeSessionTracker.setActiveSession()`.
  - `BOOTSTRAP_FAILED` chỉ còn tác dụng khi chưa có server; callback cài đặt muộn không thể kéo
    một runtime đang `HEALTHY` về `PREPARING`.
- **`OpenCodeApi.kt` viết lại**
  - Chỉ còn parse payload OpenCode; transport do `LoopbackHttp` lo.
  - `createSession()` bỏ tham số `cookie` không ai dùng.
  - Bỏ `serverVersion()`: health không còn hai định nghĩa (xem dưới).
- **`OpenCodeHttp.kt`**
  - Giữ `basicAuth`; `isPortOpen` uỷ quyền cho `LoopbackHttp`.
- **`LoopbackHttp.healthy()`**
  - Một primitive duy nhất: `/api/info` trả 200 với đúng credential. Service, gateway và
    watchdog đều gọi nó; không còn chỗ nào coi "cổng TCP mở" là sẵn sàng.
- **`RuntimeContract.kt`**
  - `AUTH_USER`, `HEALTH_PATH`, `PAIR_PATH`, `CONNECT_PATH`, `COOKIE_PREFIX` là hằng số của
    contract. Gateway/service/HTTP client dùng chúng thay vì literal rải rác; các field
    `healthPath`/`pairPath`/`connectPath` của contract cũng lấy từ đây.
- **`RuntimeShellScript.kt`**
  - Bỏ việc export lại `OC_PREFIX`/`OC_USER_HOME`; `RuntimeContract.env` là nguồn duy nhất.
- **`OpenCodeService.kt` — sửa một lỗi thật của adoption**
  - `writeRuntimeContract(contract, stampServer)` tách "ghi manifest" khỏi "đóng dấu server".
    Trước đây `.server-contract` bị ghi **trước** khi kiểm tra adopt, nên
    `serverEnvironmentCurrent()` luôn so contract với chính nó và chấp nhận orphan của bản cũ.
  - `startServerBlocking()` từ chối khởi động khi người dùng đã `STOPPED`, kể cả khi callback
    bootstrap hoàn tất muộn.
- **`RuntimeStateMachineTest.kt` / `RuntimeContractTest.kt`**
  - Test invariant mới: spawn đầu, restart một lần, spawn sau restart, adopt, STOPPED thắng,
    health của process cũ không lọt vào restart.
  - Test script chỉ định nghĩa `OC_PREFIX`/`OC_USER_HOME` đúng một lần.

---

## 4b. Native layer: một contract cho mọi helper (đợt 4 đã thay)

Trước đây `oc-exec`, `oc-launcher`, `oc-run`, `oc-rg`, `opencode-pty` và `oc-gopatch` mỗi file tự
giữ một bản default prefix/home, một hàm tìm loader, một bảng phân loại ELF và một cách dựng env.
Chỉ cần một bản sửa ở `oc-exec` là các helper còn lại lệch ngay. Đợt này gom tất cả vào
`native/common/oc_contract.h` (header-only, `static inline`, dùng chung cho các binary bionic).

Hai file **không** dùng header này, vì mỗi file chạy trong một thế giới không có libc bionic:

- `liboc-pathmap.so` chạy trong glibc và phải gọi syscall thô trước khi cài hook của chính nó.
- `native/gosys/gosys.c` là blob freestanding gắn vào binary tĩnh; nó không có libc, không include
  được `<stdio.h>`, và cố ý giữ bảng Termux → prefix riêng ở dạng hằng chuỗi.

Hai ngoại lệ này được ghi ngay đầu file. Mọi helper bionic còn lại đều đi qua contract.

### Bất biến của native contract

1. **`OC_PREFIX`/`OC_USER_HOME` thắng `PREFIX`/`HOME`.** Đây là key hợp đồng app ghi ra; các biến
   Termux chỉ còn là fallback cho host test. `oc_prefix()`/`oc_home()` là nơi duy nhất quyết định.
2. **W^X chỉ áp cho app-data.** `oc_needs_linker_trampoline()` trả false cho `/system`, `/apex`,
   `/vendor`, `/proc` và `/data/app/.../lib` (apk_data_file). Mọi đường khác dưới prefix/home phải
   đi qua linker hoặc loader.
3. **Thứ tự tìm loader là cố định.** `OC_GLIBC_LOADER` (nếu executable) → `liboc_ld.so` cạnh
   `OC_EXEC_SHIM` → quét `$PREFIX/glibc/lib`. Loader trong prefix là app_data_file nên không bao
   giờ được ưu tiên hơn bản APK.
4. **`--library-path` luôn là `$PREFIX/lib:$GLIBC_DIR`.** `OC_GLIBC_LIB_DIR` chỉ thay nửa sau;
   `$PREFIX/lib` đứng trước để lib Termux đã vá thắng bản phân phối. Loader, gopatch, launcher,
   exec shim và `RuntimeContract.libraryPathForLoader` / `OpenCodeBootstrap.GLIBC_LIBRARY_PATH`
   dùng cùng một công thức. Ba chỗ từng chỉ truyền `GLIBC_DIR` nay đã khớp.
5. **Env glibc và env bionic là hai luật khác nhau, không phải hai danh sách chép tay.**
   - glibc: bỏ `LD_PRELOAD`/`LD_LIBRARY_PATH`; thêm `OC_REAL_EXE` **chỉ khi** pathmap thực sự
     được preload (không có pathmap thì biến này là lời nói dối).
   - bionic/script: giữ/khôi phục shim, luôn bỏ `OC_REAL_EXE` cũ để `/proc/self/exe` không nói dối.
   Builder duy nhất là `oc_env_builder`; gopatch mirror đúng luật này trong `runEnv()`.
   `RuntimeEnv.build()` **không** đưa `OC_REAL_EXE` vào env dùng chung: nó là biến route-local do
   `oc-exec`/`oc-gopatch`/`oc-launcher` đặt, và `RuntimeContract.launchCommand()` chỉ `export` nó
   trong chính lệnh `exec` khi có `--preload`, nên shell bionic và script không bao giờ thừa hưởng.
   Khi loader được gọi tay, pathmap tự lấy target từ `/proc/self/cmdline` (`cmdline_target()`).
   `liboc-pathmap.so` nhận cả tên loader APK `liboc_ld.so` lẫn `ld-linux-*`/`ld.so`; nếu chỉ so
   `ld-linux` thì server chạy qua loader APK sẽ mất virtualize `/proc/self/exe`.
6. **Script shebang được resolve một lần.** `/bin/*` và `/usr/bin/*` map vào `$PREFIX/bin`, tham số
   của shebang (`#!/usr/bin/env -S ...`) được chèn sau interpreter, không thay `argv[0]` của script.
7. **Semaphore fd = 9.** `oc_keep_semaphore_fd()` là nơi duy nhất mở `OC_SEMAPHORE_DIR` và `dup2`
   sang fd 9; descriptor không có `FD_CLOEXEC` nên alias 40-byte sống qua execve.
8. **gopatch là bản Go của cùng contract.** `native/gopatch/contract.go` mirror hằng số/predicate;
   `classify.go` dùng `ocIsGlibcLoader`, `run.go` dùng `ocLibraryPath`/`ocShimLoader`. Vì là binary
   static nên không include được header; hai file phải sửa cùng lúc.

### File đã thay

| File | Vai trò sau viết lại |
| --- | --- |
| `native/common/oc_contract.h` | default, key, tên lib, ELF/script classifier, loader, env builder |
| `native/oc-exec/oc-exec.c` | chỉ còn hook bionic: inspect → route → `SYS_execve` |
| `native/oc-launcher/oc-launcher.c` | dựng loader trampoline bằng contract, exec thô để shim không viết lại env |
| `native/wrappers/oc-run.c` | argv[0] dispatch, patcher, linker/script fallback, LD_LIBRARY_PATH |
| `native/wrappers/oc-rg.c` | ripgrep qua linker, cùng loader/shim contract |
| `native/pty-c/opencode-pty.c` | bỏ bản sao semaphore/linker/shim; dùng `oc_keep_semaphore_fd`, `oc_self_path`, `oc_join` |
| `native/gopatch/contract.go` | mirror Go của header |
| `native/gopatch/classify.go` | phân loại ELF bằng predicate chung |
| `native/gopatch/run.go` | loader/library-path/env/script dùng contract |
| `OpenCodeBootstrap` / `RuntimeContract` | `--library-path` của Kotlin khớp `oc_library_path()` |

### Điều không đổi

- OpenCode binary vẫn giữ `PT_INTERP` Termux; app không vá binary.
- `pathmap` vẫn là glibc-only, `oc-exec` vẫn là bionic-only.
- `gosys` blob và ABI (`0x00` header, `0x20` thunk, `0x40` entry, 16×4096 slot) không đổi; đây là
  blob freestanding nên tiếp tục giữ hằng chuỗi riêng.
- Không thêm file log chẩn đoán mới.

---

## 5. Các đợt tiếp theo (thay file, không vá)

### Đợt 2 — Supervisor: quyết định đã chốt

Đợt 1 đã đưa **toàn bộ bảng quyết định** vào `RuntimeStateMachine.reduce()` và **toàn bộ
primitive** vào `LoopbackHttp`/`SessionGateway`. `OpenCodeService` còn lại đúng phần cần
Android: `ProcessBuilder`, pid file, notification, wake lock, network callback, session poll.
Tách thêm một `RuntimeSupervisor` thuần Kotlin lúc này chỉ tạo thêm một lớp uỷ quyền quanh
`ProcessBuilder`, không test được trên JVM vì `Process`/`Service` vẫn là Android; vì vậy đợt này
được **gộp vào đợt 1** thay vì sinh thêm file. Nếu sau này cần test lifecycle trên JVM, điểm cắt
đã rõ: mọi chuyển phase phải đi qua `RuntimeStateHolder`, mọi spawn/kill qua một host interface.

### Đợt 3 — WebShell (đã bị thay bằng chat native)

`OpenCodeWebViewModel` từng gộp thành một `WEB_SHELL_SCRIPT` + bridge `OpenCodeHostV1`, activity
chỉ còn các `Runnable` điều phối poll/boot/timeout. Sau đó toàn bộ WebShell đã bị xoá: `ChatScreen`
native vẽ transcript/composer bằng Android Views và đọc trực tiếp API của server, nên không còn
`WEB_SHELL_SCRIPT`, bridge hay WebView trong app. Đoạn này giữ lại làm hồ sơ chuyển đổi.

### Đợt 4 — Exec routing (đã xong, xem §4b)

Một contract duy nhất cho 4 lớp:

| Đầu vào | Đường đi |
| --- | --- |
| ELF bionic trong prefix | exec shim → `/system/bin/linker64` |
| ELF glibc trong prefix | exec shim → `liboc_ld.so --preload liboc-pathmap.so` |
| Binary tĩnh AArch64 | `oc-gopatch` vá `svc #0` |
| Script | resolve shebang → route interpreter |

`oc-run`, `oc-exec`, `oc-gopatch`, `oc-launcher` và `oc-rg` giờ đọc cùng một contract
(`native/common/oc_contract.h`), không còn default riêng.

### Đợt 5 — Dọn phần còn lại

- `OpenCodeBootstrap` tách theo trách nhiệm: installer, relocation, repair, env.
- `OpenCodeWebActivity` tách thành các controller nhỏ.
- Thống nhất storage/settings/preferences thành một schema có version.

Trạng thái thực tế sau các commit tách lõi (đối chiếu code, không chỉ docs):

| Mục | Trạng thái | Bằng chứng |
| --- | --- | --- |
| Env/resolver/cert/profile ra khỏi bootstrap | ✅ | `OpenCodeEnvironment.kt` |
| Relocation glibc | ✅ | `GlibcRuntime.kt` |
| Native helper (loader/shim/pty/rg) | ✅ | `NativeRuntime.kt` |
| Một preference store có version | ✅ | `AppPreferences.kt` (`SCHEMA_VERSION = 1`) |
| Install-state có version | ✅ | `OpenCodeInstallState.kt` |
| Path/const tách khỏi bootstrap | ✅ | `RuntimePaths.kt`; bootstrap giữ alias `internal const val X = RuntimePaths.X` |
| Một client release/version dùng chung | ✅ | `OpenCodeRelease.kt`; installer và `OpenCodeApi.latestVersion()` cùng đọc |
| JSON settings (repo/editor) có version | ✅ | `VersionedJson.kt` (`schemaVersion` + đọc dữ liệu cũ) |
| Installer/repair/entrypoints/notification | ✅ | `OpenCodeInstaller.kt`; state ở `InstallStateStore.kt`, quyết định ở `InstallCoordinator.kt`, hằng số ở `RuntimeConfig.kt`; `OpenCodeBootstrap` còn ~230 dòng facade |
| `OpenCodeWebActivity` controller | ✅ | `BootStepper.kt`, `UpdatesController.kt`, `BatteryController.kt`, `StorageAccessController.kt`; activity còn ~1.870 dòng điều phối boot/session/install, không còn web shell |

Đợt này đã sửa thêm một lỗi hồi quy do lần tách trước để lại: profile đăng nhập sinh ra
`export OpenCodeBootstrap.HOME=…` (tên biến shell có dấu chấm), làm hỏng `$HOME`/`$PREFIX` của
shell login. Đúng phải là `HOME`, `PREFIX`, `$PREFIX/...`; cùng lỗi được sửa trong đoạn sinh
`oc-run` của `NativeRuntime`.

Việc còn lại của Đợt 5 giữ nguyên thứ tự an toàn: tách activity controller khỏi
`OpenCodeWebActivity`. Mỗi bước giữ nguyên API công khai của `OpenCodeBootstrap` và chỉ di
chuyển code, không đổi hành vi trong cùng commit. Các nhóm settings (update, battery/keep-alive,
storage access) đã tách xong; activity còn lại phần boot/session/GitHub navigation và bảng install
gắn với `SessionGateway`, không còn `WebView`.

---

## 6. Kiểm chứng

Các bước Gradle dưới đây chạy trong GitHub Actions (`native.yml`, `nightly.yml`) vì môi trường
trên thiết bị không có JDK/Android SDK/NDK, Go hay trình biên dịch C:

```sh
./gradlew :app:testDebugUnitTest --no-daemon --stacktrace
./gradlew :app:assembleDebug --no-daemon --stacktrace
```

Native (đúng thứ tự của `.github/workflows/native.yml`):

```sh
native/pathmap/run-test.sh x86_64
native/pathmap/run-test.sh aarch64
bash native/wrappers/run-test.sh
(cd native/gopatch && go vet ./... && go test ./...)
native/gosys/build.sh          # sinh gosys_blob.go trước khi build gopatch
native/test/run.sh
```

Smoke test tối thiểu:

1. Cold start → boot card → `HEALTHY` → chat native hiện.
2. Restart từ notification khi agent đang chạy → không reload trắng, session giữ nguyên.
3. `opencode service stop` → `STOPPED`, watchdog không bật lại.
4. Giết app process rồi mở lại → adopt server, generation mới, pair lại một lần.
5. Đổi Wi-Fi ↔ 4G → resolv.conf mới, server vẫn `HEALTHY` hoặc restart có kiểm soát.
