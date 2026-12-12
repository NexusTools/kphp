# kphp

**kphp** (`com.nexustools.kphp`) is a pure-Kotlin Multiplatform PHP 8.5 engine, two-stage multistate whole-program optimizer, extensible runtime & C ABI v2 framework, and `jitdynamo`-backed multi-target compiler (`O3` default).

It uses **`jitdynamo`** for both dynamic runtime execution (Tier 0 register VM, Tier 1 direct JVMS v55 bytecode, and Tier 1 Desktop Native `x86_64` / `AArch64` W^X JIT) and ahead-of-time compilation (runnable JARs, native binaries, and 1:1 Kotlin/Java class wrappers for PHP & Composer PSR-4 packages).

---

## Documentation Index

- [Architecture Overview (`ARCHITECTURE.md`)](ARCHITECTURE.md)
- [Detailed System Architecture (`docs/architecture.md`)](docs/architecture.md)
- [Extensions, Optimization SPI & C ABI v2 (`docs/extensions-and-abi.md`)](docs/extensions-and-abi.md)
- [Gradle Plugin, Composer Frontend & Tier 0 `klib` Packaging (`docs/gradle-plugin-and-packaging.md`)](docs/gradle-plugin-and-packaging.md)

---

## Compilation & Execution Pipeline

```mermaid
flowchart LR
    PHP["PHP 8.5 Sources / composer.json"] --> P["Parser (:parser)"]
    P --> OPT1["Stage 1 Intra-File Optimizer (:optimizer)"]
    OPT1 --> OPT2["Stage 2 Whole-Program Linker & CTFE (:optimizer)"]
    OPT2 --> IR["PhpToDynamoIrLowerer -> DynamoModule (:compiler)"]
    IR --> JD["jitdynamo O3 Pipeline & Execution Backends"]
    JD --> JVM["Tier 1 JVM (.class + DynamoClassLoader)"]
    JD --> NAT["Tier 1 Native (x86_64 / AArch64 W^X JIT)"]
    JD --> INT["Tier 0 Portable Interpreter"]
    JD --> AOT["AOT JAR / Native Bundle / 1:1 Kotlin & Java Wrappers"]
```

---

## Module Matrix

| Module | Targets | Responsibility |
| :--- | :--- | :--- |
| `:parser` | Portable (JVM, Android, iOS, Desktop Native) | `PhpLexer` + `PhpParser` + AST (`PhpProgram`) for PHP 7.4–8.5 (`match`, enums, traits, hooks, attributes, alternate syntax, `\|>`), pre-canonicalized lowercase `ns$$sub$$name` keys |
| `:optimizer` | Portable | Stage 1 `PhpIntraFileOptimizer` + Stage 2 `PhpWholeProgramOptimizer` -> `PhpLinkedProgram`, `PhpBuiltinOptFuns` CTFE (`PhpCompileTimeCrypto`, `PhpCompileTimePack`, `PhpCompileTimeValue`), `PhpStandaloneNoopAnalyzer` |
| `:extension-abi` | Portable | Kotlin/JVM SPI (`KphpExtensionProvider`, `KphpOptimizingExtension`, `KphpExtensionRegistrar`, `KphpOptimizationRegistrar`) & C ABI v2 (`kphp_extension_abi.h`, `KphpExtensionLoader`, `KphpNativeHostAbiBridge`) |
| `:runtime` | Portable + `knode` | `PhpValue` (`DynamoForeignValue`, `PhpInt` `-256..4096`, `PhpString.fromPreencodedBytes`, dual-mode COW `PhpArray`, `PhpObject: DynamoShapeObject`), `PhpOverlayMap`, zero-alloc `PhpFrameMetadata`, `PhpContext`, `PhpEngine` (`AutoCloseable`) |
| `:compiler` | Portable + `jitdynamo` (`:jvm` / `:native`) | `PhpScopeUsageAnalyzer`, `PhpToDynamoIrLowerer`, `KphpDynamoRuntimeHooks`, `PhpPerFileIrCache`, `PhpWholeProgramCache`, `KphpClassLoaderHandle`, `KphpCompiler` (`O3` default) |
| `:extensions` + 12 subprojects | Portable + `knode` | `curl`, `gd`, `hash`, `json`, `mbstring`, `mysqli`, `openssl`, `pcre`, `pdo`, `session`, `spl`, `xml` |
| `:sapi` | JVM + Desktop Native | `KphpCli` (`kphp`), `KphpCompileCli` (`kphp-compile`), `KphpFastCgiServer`, `KphpHttpServer` |
| `:gradle-plugin` | `id("com.nexustools.kphp")` | `kphp { ... }` & `composer { ... }` DSL, `KphpTranspileTask`, `KphpComposerFrontendProvider`, and desktop-native split shared libraries |
| `:tests` | JVM + Desktop Native | KJest unit, stdlib, C ABI v2 `.dll`/`.so`/`.dylib` & JVM plugin, optimizer, SAPI, and E2E suites |

---

## CLI & SAPI Quick Start

### `kphp` CLI SAPI (`KphpCli`)

```powershell
# Execute inline PHP code or script file
kphp -r "echo 'Hello from kphp';"
kphp -f script.php -- --flag

# Syntax check (-l), list loaded extensions (-m), override ini (-d), select tier
kphp -l script.php
kphp -d memory_limit=256M --tier=jvm --extension=./myext.dll script.php
kphp -S 127.0.0.1:8080 -t ./public router.php
```

### `kphp-compile` CLI (`KphpCompileCli`)

```powershell
kphp-compile -o dist/app.jar --target=jar --opt=O3 src/index.php
kphp-compile -o build/generated/kotlin --target=kotlin --stage2 src/index.php
```

### Gradle Plugin (`com.nexustools.kphp`)

```kotlin
plugins {
    id("com.nexustools.kphp")
}

kphp {
    sourceDir = "src/main/php"
    packageName = "com.example.phpapp"
    moduleName = "PhpApp"
    optimizationLevel = "O3"
    stage2Linking = true
    splitNativeSharedLibs = true

    composer {
        rootDir = "vendor/acme/lib"
        basePackage = "com.example.acme"
    }
}
```
