# Gradle Plugin, Composer Frontend & Packaging (`kphp`)

Reference for `:gradle-plugin` (`id("com.nexustools.kphp")`), Composer PSR-4 1:1 compilation, and desktop-native Tier 0 `klib` shared-library coordination.

---

## 1. Gradle DSL (`kphp { ... }`)

Configured via `KphpGradleExtension` in projects applying `id("com.nexustools.kphp")`:

| Property | Default | Description |
| :--- | :--- | :--- |
| `sourceDir` | `"src/main/php"` | Input PHP source directory for `transpilePhp` (`KphpTranspileTask`) |
| `entrypoint` | `""` | Entrypoint PHP file path (relative or absolute) |
| `outputDir` | `"build/generated/kphp"` | Generated Kotlin/Java/JAR/native bundle output directory |
| `packageName` | `"com.nexustools.kphp.generated"` | Package for emitted classes |
| `moduleName` | `"PhpApp"` | Module / runtime class name prefix |
| `bundleTarget` | `"jar"` | Output mode (`"jar"`, `"native"`, `"kotlin"`, `"java"`) |
| `wrapperMode` | `"COMPILED_BACKED"` | `"COMPILED_BACKED"` (delegates to live JIT/interpreter) or `"STANDALONE_AOT"` |
| `optimizationLevel` | `"O3"` | Optimizer level (`"O0"`, `"O1"`, `"O2"`, `"O3"`) |
| `stage2Linking` | `true` | Enables Stage 2 whole-program static-import linking (`PhpWholeProgramOptimizer`) |
| `enableNoopBypass` | `true` | Enables `PhpStandaloneNoopAnalyzer` dismissal for no-op entrypoints |
| `treeShakeDeadSymbols` | `true` | Removes unreachable symbols during Stage 2 linking |
| `splitNativeSharedLibs` | `true` | Enables tiered shared library splitting on desktop native targets (`KphpNativeSharedLinkHook`) |
| `lazyLoadExtensions` | `false` | Defers extension initialization on desktop native until first use |
| `bundleJitDynamoIntoCore` | `true` | Bundles `jitdynamo` into `kphp` core unless `genericUiBridge`, `multiFrontendActive`, or `composer { ... }` forces standalone Tier 1 `jitdynamo` sharing |
| `genericUiBridge` | `false` | Emits GenericUI `Pair<String, Any>` companion bridges and shares `jitdynamo` |
| `multiFrontendActive` | `false` | Coordinates shared `klib` / `jitdynamo` libraries across multiple active frontends (e.g. `NJS` + `kphp`) |
| `includedExtensions` | `KphpNativeSharedLibraryCatalog.DEFAULT_EXTENSIONS` | Set of enabled modular extensions (`curl`, `gd`, `hash`, `json`, `mbstring`, `mysqli`, `openssl`, `pcre`, `pdo`, `session`, `spl`, `xml`) |

---

## 2. Composer PSR-4 Compilation (`composer { ... }` & `KphpComposerFrontendProvider`)

`KphpComposerFrontendProvider` implements `jitdynamo`'s `JitDynamoLibraryFrontendProvider` (`id = "composer"`, `manifestFileNames = {"composer.json"}`). Inside `kphp { composer { ... } }`, each `KphpComposerConfig` configures:

- `rootDir` (Composer package root containing `composer.json`)
- `basePackage` (Kotlin/Java target package)
- `outputDir` (defaults to `"build/generated/kphp-composer"`)
- `wrapperMode` (`"COMPILED_BACKED"` or `"STANDALONE_AOT"`)
- `genericUiBridge` (`Boolean`)
- `optimizationLevel` (`"O3"` default)
- `emitJavaWrappers` (`Boolean`)

The Gradle task `transpileComposer` runs automatically before `transpilePhp`, compiling Composer PSR-4 packages into 1:1 Kotlin/Java classes via `KphpCompiler` Stage 2. When `composer { ... }` is configured, `bundleJitDynamoIntoCore` automatically switches to `false` so `jitdynamo` stays a shared Tier 1 library across both `kphp` and Composer/sibling frontends.

---

## 3. Desktop Native Shared Library Hierarchy & Single-Artifact Non-Desktop Targets

On **desktop native** targets ONLY (`mingwX64`, `linuxX64`, `linuxArm64`, `macosX64`, `macosArm64`), `KphpNativeSharedLibraryCatalog`, `KphpBuildNativeSharedLibsTask`, and `KphpNativeSharedLinkHook` produce deduplicated layered shared libraries:

```
Tier 0: klib         (klib.dll / libklib.so / libklib.dylib)       <- Konan stdlib + platform.*
Tier 1: knode        (knode.dll / libknode.so / libknode.dylib)    <- knode portable core
Tier 1: jitdynamo    (jitdynamo.dll / libjitdynamo.so / ...)       <- shared IR + Native JIT (when split)
Tier 2: kphp         (kphp.dll / libkphp.so / libkphp.dylib)       <- parser/optimizer/runtime/compiler
Tier 3: kphp-ext-*   (kphp-ext-json.dll, kphp-ext-pcre.dll, ...)   <- optional modular extensions
```

### Key Packaging Rules (`KphpPackagingMode`)
- **Desktop Native (`mingwX64`, `linuxX64`, `linuxArm64`, `macosX64`, `macosArm64`)**: Links Tier 0 `klib` + `jitdynamo` + `knode` + `kphp` (and `kphp-ext-*` when enabled). When co-hosted in a project with `knode`, `jitdynamo`, `NJS`, or `GenericUI`, a single shared `klib` and `jitdynamo` library is produced and reused across all consumers without duplicate runtime symbol collisions.
- **Non-Desktop Targets (JVM, Android, iOS, Web)**: `packagingModeForTarget` selects single-artifact embedded packaging (a single JAR, APK/AAR, iOS framework, or JS/Wasm bundle) with zero external shared `.dll`/`.so`/`.dylib` splitting.
