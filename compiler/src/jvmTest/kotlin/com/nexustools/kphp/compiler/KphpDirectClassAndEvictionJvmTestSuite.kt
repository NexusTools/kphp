package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.jvm.JvmCompiledModule
import com.nexustools.jitdynamo.spi.DynamoExecutionTier
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

private fun readU1(bytes: ByteArray, offset: Int): Int = bytes[offset].toInt() and 0xFF

private fun readU2(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

private fun readU4(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)

private fun collectNativeInstanceofTargetsInMethod(
    classBytes: ByteArray,
    methodNameIgnoreCase: String
): List<String> {
    if (classBytes.size < 10) return emptyList()
    var pos = 8 // skip magic + minor + major
    val cpCount = readU2(classBytes, pos)
    pos += 2
    val utf8Entries = HashMap<Int, String>()
    val classNameIndices = HashMap<Int, Int>()
    var idx = 1
    while (idx < cpCount) {
        val tag = readU1(classBytes, pos++)
        when (tag) {
            1 -> {
                val len = readU2(classBytes, pos)
                pos += 2
                utf8Entries[idx] = classBytes.decodeToString(pos, pos + len)
                pos += len
            }
            3, 4, 9, 10, 11, 12, 17, 18 -> pos += 4
            5, 6 -> {
                pos += 8
                idx++ // Long/Double occupy 2 CP slots
            }
            7 -> {
                classNameIndices[idx] = readU2(classBytes, pos)
                pos += 2
            }
            8, 16, 19, 20 -> pos += 2
            15 -> pos += 3
            else -> return emptyList()
        }
        idx++
    }
    pos += 6 // access_flags, this_class, super_class
    val interfacesCount = readU2(classBytes, pos)
    pos += 2 + interfacesCount * 2

    val fieldsCount = readU2(classBytes, pos)
    pos += 2
    repeat(fieldsCount) {
        pos += 6 // access, name, desc
        val attrCount = readU2(classBytes, pos)
        pos += 2
        repeat(attrCount) {
            val attrLen = readU4(classBytes, pos + 2)
            pos += 6 + attrLen
        }
    }

    val targets = ArrayList<String>()
    val methodsCount = readU2(classBytes, pos)
    pos += 2
    repeat(methodsCount) {
        val nameIdx = readU2(classBytes, pos + 2)
        val mName = utf8Entries[nameIdx].orEmpty()
        val attrCount = readU2(classBytes, pos + 6)
        pos += 8
        repeat(attrCount) {
            val attrName = utf8Entries[readU2(classBytes, pos)].orEmpty()
            val attrLen = readU4(classBytes, pos + 2)
            val attrStart = pos + 6
            if (attrName == "Code" && mName.equals(methodNameIgnoreCase, ignoreCase = true)) {
                val codeLen = readU4(classBytes, attrStart + 4)
                val codeStart = attrStart + 8
                var pc = 0
                while (pc < codeLen) {
                    val op = readU1(classBytes, codeStart + pc)
                    val step = when (op) {
                        0xC1 -> { // instanceof u2
                            val cpIdx = readU2(classBytes, codeStart + pc + 1)
                            val clsUtf8Idx = classNameIndices[cpIdx]
                            if (clsUtf8Idx != null) {
                                utf8Entries[clsUtf8Idx]?.let { targets.add(it) }
                            }
                            3
                        }
                        0x10, 0x12, 0xBC -> 2
                        0x11, 0x13, 0x14, 0x84, in 0x99..0xA8, in 0xB2..0xB8, 0xBB, 0xBD, 0xC0, 0xC6, 0xC7 -> 3
                        0xC5 -> 4
                        0xB9, 0xBA, 0xC8, 0xC9 -> 5
                        0xAA -> { // tableswitch
                            val pad = (4 - ((pc + 1) and 3)) and 3
                            val base = pc + 1 + pad
                            val low = readU4(classBytes, codeStart + base + 4)
                            val high = readU4(classBytes, codeStart + base + 8)
                            1 + pad + 12 + (high - low + 1) * 4
                        }
                        0xAB -> { // lookupswitch
                            val pad = (4 - ((pc + 1) and 3)) and 3
                            val base = pc + 1 + pad
                            val npairs = readU4(classBytes, codeStart + base + 4)
                            1 + pad + 8 + npairs * 8
                        }
                        0xC4 -> { // wide
                            val sub = readU1(classBytes, codeStart + pc + 1)
                            if (sub == 0x84) 6 else 4
                        }
                        else -> 1
                    }
                    pc += step
                }
            }
            pos += 6 + attrLen
        }
    }
    return targets
}

private fun compileEntryAndCaptureWeakRefs(
    compiler: KphpCompiler,
    engine: PhpEngine,
    entryFile: Path
): Pair<WeakReference<ClassLoader>, WeakReference<JvmCompiledModule>> {
    val result = compiler.compileFile(entryFile.toString())
    engine.createContext().use { ctx ->
        result.execute(ctx)
        expect(ctx.outputText).toBe("101:303")
    }
    val jvmMod = result.compiledModule as JvmCompiledModule
    expect(jvmMod.isClosed).toBe(false)
    expect(jvmMod.classLoader.isClosed).toBe(false)
    return WeakReference<ClassLoader>(jvmMod.classLoader) to WeakReference(jvmMod)
}

private fun assertWeakModuleClosed(weakMod: WeakReference<JvmCompiledModule>) {
    val m = weakMod.get()
    if (m != null) {
        expect(m.isClosed).toBe(true)
        expect(m.classLoader.isClosed).toBe(true)
    }
}

@JestSuite
val kphpDirectClassAndEvictionJvmTestSuite: JestSuiteNode = jestSuite("KphpDirectClassAndEvictionJvmTestSuite") {
    describe("Direct PHP->JVM class hierarchy, bridged exceptions, trait flattening, native instanceof/catch, and disk stat cache eviction") {
        it("compiles PHP classes with inheritance, traits, interfaces, native NEW_INSTANCE, native instanceof, and Exception catch") {
            val php = """
                <?php
                interface Measurable {
                    public function measure(): int;
                }
                trait Taggable {
                    public string ${'$'}tag = "ok";
                    public function getTag(): string {
                        return ${'$'}this->tag;
                    }
                }
                class BaseItem implements Measurable, Countable {
                    public function measure(): int {
                        return 10;
                    }
                    public function count(): int {
                        return 1;
                    }
                }
                class SubItem extends BaseItem {
                    use Taggable;
                    public int ${'$'}extra = 5;
                    public function __construct(int ${'$'}extra = 5) {
                        ${'$'}this->extra = ${'$'}extra;
                    }
                    public function measure(): int {
                        return 10 + ${'$'}this->extra;
                    }
                }
                class DomainFailException extends Exception {}

                function checkNative(): string {
                    ${'$'}local = new SubItem(32);
                    return (${'$'}local instanceof SubItem ? "Y" : "N")
                        . (${'$'}local instanceof BaseItem ? "Y" : "N")
                        . (${'$'}local instanceof Measurable ? "Y" : "N");
                }

                ${'$'}item = new SubItem(32);
                ${'$'}a = (${'$'}item instanceof SubItem) ? "Y" : "N";
                ${'$'}b = (${'$'}item instanceof BaseItem) ? "Y" : "N";
                ${'$'}c = (${'$'}item instanceof Measurable) ? "Y" : "N";
                ${'$'}d = (${'$'}item instanceof Countable) ? "Y" : "N";
                ${'$'}caughtMsg = "";
                ${'$'}isEx = "N";
                try {
                    throw new DomainFailException("bad-domain");
                } catch (DomainFailException ${'$'}e) {
                    ${'$'}caughtMsg = ${'$'}e->getMessage();
                    ${'$'}isEx = (${'$'}e instanceof Exception) ? "Y" : "N";
                }
                echo ${'$'}a, ${'$'}b, ${'$'}c, ${'$'}d, "|", ${'$'}item->measure(), "|", ${'$'}item->getTag(), "|", ${'$'}caughtMsg, "|", ${'$'}isEx, "|", checkNative();
            """.trimIndent()

            val engine = PhpEngine()
            val compiler = KphpCompiler(
                engine = engine,
                options = KphpCompilerOptions(
                    tier = DynamoExecutionTier.JVM_BYTECODE,
                    allowInterpreterFallback = false
                )
            )
            val result = compiler.compileSource(php, filePath = "/app/hierarchy.php")
            try {
                val initOps = result.module.topLevelInit!!.blocks.flatMap { it.instructions }.map { it.opcode }
                expect(initOps.contains(DynamoOpcode.NEW_INSTANCE)).toBe(true)
                expect(initOps.contains(DynamoOpcode.DYN_INSTANCEOF)).toBe(true)

                val subDecl = result.module.classes.first { it.name == "SubItem" }
                expect(subDecl.superClass?.endsWith("BaseItem") == true).toBe(true)
                expect(subDecl.methods.any { it.name == "getTag" }).toBe(true)

                val exDecl = result.module.classes.first { it.name == "DomainFailException" }
                expect(exDecl.superClass).toBe("com.nexustools.kphp.compiler.KphpPhpExceptionBase")

                val nativeCheckFn = result.module.functions.first { it.name.equals("checkNative", ignoreCase = true) }
                val nativeInstTargets = nativeCheckFn.blocks.flatMap { it.instructions }
                    .filter { it.opcode == DynamoOpcode.DYN_INSTANCEOF && it.symbolIndex >= 0 }
                    .map { nativeCheckFn.constantPool.symbols[it.symbolIndex] }
                expect(nativeInstTargets.any { it.endsWith(".SubItem") }).toBe(true)
                expect(nativeInstTargets.any { it.endsWith(".BaseItem") }).toBe(true)
                expect(nativeInstTargets.any { it.endsWith(".Measurable") }).toBe(true)

                val jvmMod = result.compiledModule as JvmCompiledModule
                val bytecodeInstanceofTargets = jvmMod.classBytes.values.flatMap { bytes ->
                    collectNativeInstanceofTargetsInMethod(bytes, "checkNative")
                }
                expect(bytecodeInstanceofTargets.any { it == "SubItem" || it.endsWith("/SubItem") }).toBe(true)
                expect(bytecodeInstanceofTargets.any { it == "BaseItem" || it.endsWith("/BaseItem") }).toBe(true)
                expect(bytecodeInstanceofTargets.any { it == "Measurable" || it.endsWith("/Measurable") }).toBe(true)

                val ctx = engine.createContext()
                result.execute(ctx)
                expect(ctx.outputText).toBe("YYYY|42|ok|bad-domain|Y|YYY")
                ctx.close()
            } finally {
                result.close()
                engine.close()
            }
        }

        it("reuses disk-stat cached unchanged dependencies in PhpPerFileIrCache and unloads DynamoClassLoader on transitive include edit") {
            val tmpDir = Files.createTempDirectory("kphp_inc_cache")
            try {
                val incFile = tmpDir.resolve("lib.php")
                val entryFile = tmpDir.resolve("main.php")
                incFile.writeText("<?php function libVal(): int { return 101; }")
                entryFile.writeText("<?php require __DIR__ . '/lib.php'; echo libVal();")

                val engine = PhpEngine()
                val compiler = KphpCompiler(
                    engine = engine,
                    options = KphpCompilerOptions(tier = DynamoExecutionTier.JVM_BYTECODE)
                )

                val res1 = compiler.compileFile(entryFile.toString())
                engine.createContext().use { ctx ->
                    res1.execute(ctx)
                    expect(ctx.outputText).toBe("101")
                }

                // Second compile hits Layer-2 whole-program cache directly
                val resHit = compiler.compileFile(entryFile.toString())
                expect(resHit === res1).toBe(true)
                expect(compiler.wholeProgramCache.hits).toBe(1)

                // Modify lib.php -> next compile must detect change, close old entry, re-parse lib.php ONLY while hitting stat-check on main.php
                Thread.sleep(25L)
                incFile.writeText("<?php function libVal(): int { return 202; }")
                val res2 = compiler.compileFile(entryFile.toString())
                expect(res2 !== res1).toBe(true)
                expect(compiler.wholeProgramCache.evictions >= 1).toBe(true)
                expect(compiler.perFileCache.diskReadsAvoided >= 1).toBe(true)

                engine.createContext().use { ctx ->
                    res2.execute(ctx)
                    expect(ctx.outputText).toBe("202")
                }
                engine.close()
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

        it("evicts transitive include changes, reuses PhpPerFileIrCache for untouched files, and allows WeakReference ClassLoader GC unloading") {
            val tmpDir = Files.createTempDirectory("kphp_gc_unload")
            try {
                val libA = tmpDir.resolve("lib_a.php")
                val libB = tmpDir.resolve("lib_b.php")
                val entry = tmpDir.resolve("entry.php")
                libA.writeText("<?php function valA(): int { return 101; }")
                libB.writeText("<?php function valB(): int { return 303; }")
                entry.writeText("<?php require __DIR__ . '/lib_a.php'; require __DIR__ . '/lib_b.php'; echo valA(), ':', valB();")

                val engine = PhpEngine()
                val compiler = KphpCompiler(
                    engine = engine,
                    options = KphpCompilerOptions(
                        tier = DynamoExecutionTier.JVM_BYTECODE,
                        allowInterpreterFallback = false
                    )
                )

                val (weakLoader, weakMod) = compileEntryAndCaptureWeakRefs(compiler, engine, entry)

                // Re-compile before mutation hits whole-program cache without allocating new ClassLoader
                val (weakLoaderHit, _) = compileEntryAndCaptureWeakRefs(compiler, engine, entry)
                expect(weakLoaderHit.get() === weakLoader.get()).toBe(true)
                expect(compiler.wholeProgramCache.hits >= 1).toBe(true)

                Thread.sleep(25L)
                libA.writeText("<?php function valA(): int { return 707; }")
                engine.invalidateFiles(listOf(PhpFileLoader.canonicalizePath(libA.toString())))
                assertWeakModuleClosed(weakMod)

                // Recompile after transitive dependency mutation -> untouched entry + lib_b hit PhpPerFileIrCache
                val resAfter = compiler.compileFile(entry.toString())
                expect(compiler.perFileCache.diskReadsAvoided >= 2).toBe(true)
                engine.createContext().use { ctx ->
                    resAfter.execute(ctx)
                    expect(ctx.outputText).toBe("707:303")
                }
                resAfter.close()

                // Close engine so AutoCloseable scopes & KphpClassLoaderHandle release all strong references
                engine.close()

                // Trigger GC and verify old DynamoClassLoader WeakReference is collectable
                var collected = false
                for (attempt in 0 until 25) {
                    System.gc()
                    Thread.sleep(20L)
                    if (weakLoader.get() == null && weakMod.get() == null) {
                        collected = true
                        break
                    }
                }
                expect(collected).toBe(true)
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

        it("keeps distinct PHP entrypoints live in the same PhpEngine without colliding on default PhpScript moduleKey") {
            val tmpDir = Files.createTempDirectory("kphp_multi_entry_live")
            try {
                val alpha = tmpDir.resolve("alpha.php")
                val beta = tmpDir.resolve("beta.php")
                alpha.writeText("<?php echo 'alpha:' . (10 + 5);")
                beta.writeText("<?php echo 'beta:' . (20 + 2);")

                val engine = PhpEngine()
                val compiler = KphpCompiler(
                    engine = engine,
                    options = KphpCompilerOptions(
                        tier = DynamoExecutionTier.JVM_BYTECODE,
                        allowInterpreterFallback = false
                    )
                )

                val alphaRes = compiler.compileFile(alpha.toString())
                engine.createContext().use { ctx ->
                    alphaRes.execute(ctx)
                    expect(ctx.outputText).toBe("alpha:15")
                }

                val betaRes = compiler.compileFile(beta.toString())
                engine.createContext().use { ctx ->
                    betaRes.execute(ctx)
                    expect(ctx.outputText).toBe("beta:22")
                }

                // Re-executing alpha after compiling beta must not fail with closed JvmCompiledModule
                engine.createContext().use { ctx ->
                    alphaRes.execute(ctx)
                    expect(ctx.outputText).toBe("alpha:15")
                }

                // Invalidating only alpha must leave beta live and executable
                engine.invalidateFiles(listOf(PhpFileLoader.canonicalizePath(alpha.toString())))
                expect((alphaRes.compiledModule as? JvmCompiledModule)?.isClosed ?: false).toBe(true)
                expect((betaRes.compiledModule as? JvmCompiledModule)?.isClosed ?: true).toBe(false)
                engine.createContext().use { ctx ->
                    betaRes.execute(ctx)
                    expect(ctx.outputText).toBe("beta:22")
                }

                engine.close()
                expect((betaRes.compiledModule as? JvmCompiledModule)?.isClosed ?: false).toBe(true)
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }
    }
}
