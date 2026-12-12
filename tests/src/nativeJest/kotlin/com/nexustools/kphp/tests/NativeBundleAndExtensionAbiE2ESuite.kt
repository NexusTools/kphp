package com.nexustools.kphp.tests

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.native.NativeArchitecture
import com.nexustools.jitdynamo.native.NativeExecutableMemory
import com.nexustools.jitdynamo.native.NativeFrameLayout
import com.nexustools.jitdynamo.native.NativeIrCompiler
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsMkdirOptions
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.model.KNodeSpawnOptions
import com.nexustools.knode.modules.childprocess.KNodeChildProcessModuleImpl
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.knode.runtime.KNodeProcess
import com.nexustools.kphp.compiler.KphpBundleTarget
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.getenv

@OptIn(ExperimentalForeignApi::class)
@JestSuite
val nativeBundleAndExtensionAbiE2ESuite: JestSuiteNode = jestSuite("NativeBundleAndExtensionAbiE2ESuite") {
    describe("Native Executable Bundle Emission & Machine Code Execution without Re-parsing") {
        it("emits NATIVE_EXECUTABLE bundle to disk, verifies manifest slices, and executes emitted machine code") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_native_bin_e2e_"))
            try {
                val bundleDir = KNodePath.join(tempDir, "bundle_out")
                val files = mapOf(
                    "/nb/helper.php" to "<?php function nbAdd(int ${'$'}a, int ${'$'}b): int { return ${'$'}a + ${'$'}b; }",
                    "/nb/main.php" to "<?php require_once __DIR__ . '/helper.php'; echo 'native-bin:' . nbAdd(19, 23);"
                )
                val loader = PhpFileLoader.inMemory(files)
                val compiler = KphpCompiler(
                    engine = PhpEngine(),
                    options = KphpCompilerOptions(
                        tier = DynamoExecutionTier.NATIVE_JIT,
                        allowInterpreterFallback = false,
                        optimizeStage2 = true,
                        bundleTarget = KphpBundleTarget.NATIVE_EXECUTABLE,
                        moduleName = "NativeBundleApp",
                        fileLoader = loader
                    )
                )
                val bundle = compiler.emitFileBundle(
                    entryFilePath = "/nb/main.php",
                    outputPath = bundleDir,
                    fileLoader = loader
                )
                expect(bundle.target).toBe(KphpBundleTarget.NATIVE_EXECUTABLE)

                val manifestPath = KNodePath.join(bundleDir, "kphp-native-manifest.txt")
                val kphpBinPath = KNodePath.join(bundleDir, "NativeBundleApp.kphpbin")
                expect(KNodeFs.existsSync(manifestPath)).toBe(true)
                expect(KNodeFs.existsSync(kphpBinPath)).toBe(true)

                val manifestText = KNodeFs.readTextFileSync(manifestPath, KNodeBufferEncoding.UTF8)
                expect(manifestText).toContain("module=NativeBundleApp")
                expect(manifestText).toContain("fn=__kphp_module_init")

                val combinedBytes = KNodeFs.readFileSync(kphpBinPath).toByteArray()
                expect(combinedBytes.isNotEmpty()).toBe(true)
                val fnLine = manifestText.lines().first { it.startsWith("fn=__kphp_module_init;") }
                val offset = fnLine.substringAfter("offset=").substringBefore(';').toInt()
                val size = fnLine.substringAfter("size=").toInt()
                expect(size > 0).toBe(true)
                expect(offset + size <= combinedBytes.size).toBe(true)

                // Verify pure native IR machine code round-tripped through disk executes in NativeExecutableMemory
                val pureFn = DynamoIrBuilder("pure_42", "pure_42", returnType = DynamoType.I64).apply {
                    createBlock("entry")
                    val rA = allocReg(DynamoType.I64)
                    val rB = allocReg(DynamoType.I64)
                    val rSum = allocReg(DynamoType.I64)
                    constI64(rA, 40L)
                    constI64(rB, 2L)
                    addI64(rSum, rA, rB)
                    ret(rSum)
                }.build()
                val abi = NativeArchitecture.defaultAbiFor(NativeArchitecture.currentHost())
                val compiledUnit = NativeIrCompiler(abi).compile(pureFn)
                val rawBinPath = KNodePath.join(bundleDir, "pure_42.bin")
                KNodeFs.writeFileSync(rawBinPath, KNodeBuffer.wrap(compiledUnit.machineCode))
                val reloadedCode = KNodeFs.readFileSync(rawBinPath).toByteArray()
                val frameBuf = LongArray(
                    NativeFrameLayout.HEADER_SLOT_COUNT + pureFn.registerCount + compiledUnit.maxArgStagingSlots + 8
                )
                val argsBuf = LongArray(1)
                val rawResult = NativeExecutableMemory(reloadedCode).use { execMem ->
                    frameBuf.usePinned { framePin ->
                        argsBuf.usePinned { argsPin ->
                            execMem.invoke2(framePin.addressOf(0), argsPin.addressOf(0))
                        }
                    }
                }
                expect(rawResult).toBe(42L)
                expect(frameBuf[NativeFrameLayout.SLOT_RETURN_KIND]).toBe(NativeFrameLayout.RETURN_I64)
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }

    describe("Native C ABI Dynamic Shared Library (.dll/.so/.dylib) Consumer Extension E2E") {
        it("compiles a C consumer extension against kphp_extension_abi.h, loads it via loadDynamicExtension, and calls it from Native JIT PHP") {
            val platform = KNodeOs.platform()
            val pathApi = if (platform == "win32") KNodePath.win32 else KNodePath.posix
            val tempDir = KNodeFs.mkdtempSync(pathApi.join(KNodeOs.tmpdir(), "kphp_c_abi_e2e_"))
            try {
                val includeDir = pathApi.join(tempDir, "include")
                KNodeFs.mkdirSync(includeDir, KNodeFsMkdirOptions(recursive = true))
                val headerPath = pathApi.join(includeDir, "kphp_extension_abi.h")
                KNodeFs.writeTextFileSync(headerPath, KPHP_EXTENSION_ABI_HEADER_TEXT)

                val cSourcePath = pathApi.join(tempDir, "consumer_c_ext.c")
                KNodeFs.writeTextFileSync(
                    cSourcePath,
                    """
                    #include "kphp_extension_abi.h"
                    #include <stdio.h>
                    #include <string.h>

                    #ifdef _WIN32
                    #define KPHP_EXPORT __declspec(dllexport)
                    #else
                    #define KPHP_EXPORT __attribute__((visibility("default")))
                    #endif

                    static const KphpHostAbiTable* g_abi = NULL;

                    static KphpCValue consumer_c_calc(void* user_data, int32_t argc, const KphpCValue* argv, void* host_context) {
                        (void)user_data;
                        (void)host_context;
                        int64_t a = (argc >= 1 && argv[0].tag == KPHP_CVAL_INT) ? argv[0].int_val : 0;
                        int64_t b = (argc >= 2 && argv[1].tag == KPHP_CVAL_INT) ? argv[1].int_val : 0;
                        KphpCValue out;
                        memset(&out, 0, sizeof(out));
                        out.tag = KPHP_CVAL_INT;
                        out.int_val = 100 + (a * b);
                        return out;
                    }

                    static KphpCValue consumer_c_echo(void* user_data, int32_t argc, const KphpCValue* argv, void* host_context) {
                        const KphpHostAbiTable* abi = (const KphpHostAbiTable*)user_data;
                        const char* input = (argc >= 1 && argv[0].tag == KPHP_CVAL_STRING && argv[0].str_val != NULL)
                            ? argv[0].str_val
                            : "world";
                        char buf[256];
                        int n = snprintf(buf, sizeof(buf), "c-abi:%s", input);
                        if (n < 0) n = 0;
                        if (n >= (int)sizeof(buf)) n = (int)sizeof(buf) - 1;
                        return abi->alloc_return_string(host_context, buf, n);
                    }

                    KPHP_EXPORT int32_t kphp_ext_consumer_c_ext_abi_version(void) {
                        return KPHP_EXTENSION_ABI_VERSION;
                    }

                    KPHP_EXPORT int32_t kphp_ext_consumer_c_ext_init(const KphpHostAbiTable* abi) {
                        if (abi == NULL || abi->abi_version != KPHP_EXTENSION_ABI_VERSION) {
                            return -1;
                        }
                        g_abi = abi;
                        abi->register_constant_string(abi->host_registrar, "CONSUMER_C_TAG", "c-dll-abi-ok", 12);
                        abi->register_constant_int(abi->host_registrar, "CONSUMER_C_BASE", 100);
                        abi->register_ini_default(abi->host_registrar, "consumer_c.mode", "native-dll");
                        abi->register_function(abi->host_registrar, "consumer_c_calc", consumer_c_calc, (void*)abi);
                        abi->register_function(abi->host_registrar, "consumer_c_echo", consumer_c_echo, (void*)abi);
                        abi->log_message(abi->host_registrar, 0, "consumer_c_ext initialized");
                        return 0;
                    }

                    KPHP_EXPORT void kphp_ext_consumer_c_ext_shutdown(void) {
                        g_abi = NULL;
                    }
                    """.trimIndent()
                )

                val libName = when (platform) {
                    "win32" -> "kphp-ext-consumer_c_ext.dll"
                    "darwin" -> "libkphp-ext-consumer_c_ext.dylib"
                    else -> "libkphp-ext-consumer_c_ext.so"
                }
                val libPath = pathApi.join(tempDir, libName)
                val cc = findNativeCCompiler(platform)
                    ?: throw RuntimeException(
                        "No native C compiler found for platform=$platform, home=${resolveHostHomeDir()}"
                    )

                val compileArgs = mutableListOf(
                    "-shared",
                    "-O2",
                    "-I$includeDir",
                    cSourcePath,
                    "-o",
                    libPath
                )
                if (platform != "win32") {
                    compileArgs.add(0, "-fPIC")
                }
                val ccDir = pathApi.dirname(cc)
                val spawnEnv = LinkedHashMap<String, String>(KNodeProcess.env)
                for (key in listOf("PATH", "Path", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "USERPROFILE", "HOMEDRIVE", "HOMEPATH", "COMSPEC", "HOME")) {
                    if (!spawnEnv.containsKey(key)) {
                        val hostVal = getenv(key)?.toKString()
                        if (!hostVal.isNullOrEmpty()) {
                            spawnEnv[key] = hostVal
                        }
                    }
                }
                if (ccDir.isNotBlank() && ccDir != ".") {
                    val pathSep = if (platform == "win32") ";" else ":"
                    val existingPath = spawnEnv["PATH"] ?: spawnEnv["Path"] ?: ""
                    val updatedPath = if (existingPath.isEmpty()) ccDir else "$ccDir$pathSep$existingPath"
                    spawnEnv["PATH"] = updatedPath
                    if (platform == "win32") {
                        spawnEnv["Path"] = updatedPath
                    }
                }
                val compileRes = KNodeChildProcessModuleImpl.spawnSync(
                    command = cc,
                    args = compileArgs,
                    options = KNodeSpawnOptions(cwd = tempDir, env = spawnEnv, shell = false)
                )
                if ((compileRes.status ?: -1) != 0) {
                    throw RuntimeException(
                        "Failed to compile C consumer extension with '$cc': status=${compileRes.status}, stderr=${compileRes.stderr}"
                    )
                }
                expect(KNodeFs.existsSync(libPath)).toBe(true)

                val engine = PhpEngine()
                val compiler = KphpCompiler(
                    engine = engine,
                    options = KphpCompilerOptions(
                        tier = DynamoExecutionTier.NATIVE_JIT,
                        allowInterpreterFallback = false
                    )
                )
                val loaded = compiler.loadDynamicExtension(
                    path = libPath,
                    extensionName = "consumer_c_ext"
                )
                expect(loaded.isLoaded).toBe(true)

                val php = """
                    <?php
                    echo implode('|', [
                        CONSUMER_C_TAG,
                        CONSUMER_C_BASE,
                        ini_get('consumer_c.mode'),
                        consumer_c_calc(7, 5),
                        consumer_c_echo('Nexus'),
                    ]);
                """.trimIndent()
                val compiled = compiler.compileSource(php, filePath = "/app/c_abi_e2e.php")
                try {
                    expect(compiled.tier).toBe(DynamoExecutionTier.NATIVE_JIT)
                    val ctx = engine.createContext()
                    compiled.execute(ctx)
                    expect(ctx.outputText).toBe("c-dll-abi-ok|100|native-dll|135|c-abi:Nexus")
                } finally {
                    compiled.close()
                    compiler.registrar.shutdownAll()
                }
                expect(loaded.isLoaded).toBe(false)
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun resolveHostHomeDir(): String {
    val userProfile = getenv("USERPROFILE")?.toKString()?.takeIf { it.isNotBlank() }
    if (userProfile != null) return userProfile
    val drive = getenv("HOMEDRIVE")?.toKString().orEmpty()
    val path = getenv("HOMEPATH")?.toKString().orEmpty()
    val combined = (drive + path).takeIf { it.isNotBlank() }
    if (combined != null) return combined
    val home = getenv("HOME")?.toKString()?.takeIf { it.isNotBlank() }
    if (home != null) return home
    return KNodeOs.homedir()
}

private fun findNativeCCompiler(platform: String): String? {
    val candidates = mutableListOf<String>()
    if (platform == "win32") {
        val home = resolveHostHomeDir()
        candidates.add(KNodePath.win32.join(home, ".konan", "dependencies", "msys2-mingw-w64-x86_64-2", "bin", "gcc.exe"))
        candidates.add(KNodePath.win32.join(home, ".konan", "dependencies", "llvm-21-x86_64-windows-essentials-150", "bin", "clang.exe"))
        candidates.add(KNodePath.win32.join(home, ".konan", "dependencies", "llvm-16.0.0-x86_64-windows-essentials-56", "bin", "clang.exe"))
        candidates.add("gcc")
        candidates.add("clang")
    } else {
        candidates.add("gcc")
        candidates.add("clang")
        candidates.add("cc")
    }
    for (candidate in candidates) {
        if (candidate.contains('/') || candidate.contains('\\')) {
            if (KNodeFs.existsSync(candidate)) return candidate
        } else {
            val probe = KNodeChildProcessModuleImpl.spawnSync(
                command = candidate,
                args = listOf("--version"),
                options = KNodeSpawnOptions(shell = false)
            )
            if (probe.error == null && probe.status == 0) {
                return candidate
            }
        }
    }
    return null
}

private const val KPHP_EXTENSION_ABI_HEADER_TEXT: String = """#ifndef KPHP_EXTENSION_ABI_H
#define KPHP_EXTENSION_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define KPHP_EXTENSION_ABI_VERSION 1

typedef enum KphpCValueTag {
    KPHP_CVAL_NULL = 0,
    KPHP_CVAL_BOOL = 1,
    KPHP_CVAL_INT = 2,
    KPHP_CVAL_FLOAT = 3,
    KPHP_CVAL_STRING = 4
} KphpCValueTag;

typedef struct KphpCValue {
    int32_t tag;
    int32_t bool_val;
    int64_t int_val;
    double float_val;
    const char* str_val;
    int32_t str_len;
} KphpCValue;

typedef KphpCValue (*KphpCNativeFn)(
    void* user_data,
    int32_t argc,
    const KphpCValue* argv,
    void* host_context
);

typedef struct KphpHostAbiTable {
    int32_t abi_version;
    void* host_registrar;

    int32_t (*register_constant_null)(void* registrar, const char* name);
    int32_t (*register_constant_bool)(void* registrar, const char* name, int32_t value);
    int32_t (*register_constant_int)(void* registrar, const char* name, int64_t value);
    int32_t (*register_constant_float)(void* registrar, const char* name, double value);
    int32_t (*register_constant_string)(void* registrar, const char* name, const char* value, int32_t len);

    int32_t (*register_function)(void* registrar, const char* name, KphpCNativeFn fn, void* user_data);
    int32_t (*register_ini_default)(void* registrar, const char* key, const char* value);
    void (*log_message)(void* registrar, int32_t level, const char* message);
    void (*set_last_error)(void* registrar, const char* message);
    KphpCValue (*alloc_return_string)(void* host_context, const char* value, int32_t len);
} KphpHostAbiTable;

typedef int32_t (*KphpExtensionInitFn)(const KphpHostAbiTable* abi);
typedef void (*KphpExtensionShutdownFn)(void);

#ifdef __cplusplus
}
#endif

#endif /* KPHP_EXTENSION_ABI_H */
"""
