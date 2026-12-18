# swype-core (Rust)

Native core for Swype. Pure Rust, one runtime dependency (serde_json); JNI bindings only on Android.
**Status:** built and tested on branch ` feat/rust-swype-core `. Not wired into the APK yet, so the
shipped Swype app is unchanged.

## What it contains

| Module | Purpose | Kotlin counterpart |
|---|---|---|
| ` action::parse ` | Lenient parser for one model reply (prose / code fences allowed) | ` AgentProtocol.parse ` |
| ` action::validate_plan ` | Strict multi-step plan validator: exact JSON only, known actions, no unknown fields, integer indexes inside the screen list, max 20 steps, ` done ` last | new (safety gate before executing model plans) |
| ` screen::prune ` | Scores accessibility elements (interactive, editable, task-word match), drops invisible / off-screen / empty / duplicate ones, keeps the best N, restores walk order, returns prompt text + prompt-index -> original-index map | improves ` PhoneActions.describeForModel ` (first 150 in walk order) |
| ` update ` | Semver parse/compare, GitHub release + APK asset selection, newest release in list, updater pill state machine | ` UpdateChecker ` |
| ` sha256 ` | SHA-256 + constant-time hex compare for download verification | ` MessageDigest ` |
| ` ffi ` | C ABI (` swype_core_* `, JSON in / JSON out, panic-safe) and JNI exports ` Java_com_draven_phonecontroller_SwypeCore_native* ` | ` kotlin/SwypeCore.kt ` (bridge with fallback, not compiled) |

## Parity

The Rust ports were compared with the real Kotlin sources (` AgentProtocol.kt `, ` UpdateChecker.kt `,
compiled with kotlinc 1.9.22 + org.json 20231013) on 3,018 model replies, 31 version tags and
403 release lists: 0 differences. One deliberate difference: a version number too large for Int
(e.g. ` 99999999999999999999 `) makes Kotlin throw ` NumberFormatException `; Rust returns "not a version".

## Build

    export PATH=$HOME/.cargo/bin:$PATH
    cargo test                      # unit + integration tests
    cargo clippy --all-targets      # must be warning-free

Android arm64 (NDK r27d at /workspace/phone-controller-tools/sdk/ndk/27.3.13750724, minSdk 26):

    NDK=/workspace/phone-controller-tools/sdk/ndk/27.3.13750724/toolchains/llvm/prebuilt/linux-x86_64/bin
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$NDK/aarch64-linux-android26-clang
    cargo build --release --target aarch64-linux-android
    # -> target/aarch64-linux-android/release/libswype_core.so
    # .cargo/config.toml links with 16 KB page alignment (required for Android 15+ devices).

Copy it to ` app/src/main/jniLibs/arm64-v8a/libswype_core.so ` only in the integration step.

WebAssembly (for web reuse / tests): ` cargo build --release --target wasm32-unknown-unknown `.

## Integration plan (separate release, behind fallback)

1. Add ` kotlin/SwypeCore.kt `, ship the .so, keep Kotlin as the default path.
2. Shadow mode: run Rust and Kotlin side by side on real screens/replies, log mismatches.
3. Switch ` describeForModel ` to Rust pruning only after shadow mode shows no regressions, then
   measure prompt tokens and step success on the S23+.
