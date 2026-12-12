package com.nexustools.kphp.sapi

import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.compiler.KphpCompiler
import com.nexustools.kphp.compiler.KphpCompilerOptions
import com.nexustools.kphp.optimizer.PhpFileLoader
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.Superglobals

@JestSuite
val kphpSapiOptimizationAndCacheTestSuite: JestSuiteNode = jestSuite("KphpSapiOptimizationAndCacheTestSuite") {
    describe("SAPI O3 optimization default, incremental request cache reuse, and PhpContext AutoCloseable cleanup") {
        it("uses O3 by default in KphpCompileCli and parses -O0/-O1/-O2/-O3 flags") {
            val files = mapOf(
                "/app/cli_opt.php" to """<?php echo 10 + 20;"""
            )
            val loader = PhpFileLoader.inMemory(files)
            val resDefault = KphpCompileCli().run(
                args = listOf("--target=kotlin", "/app/cli_opt.php"),
                fileLoader = loader
            )
            expect(resDefault.exitCode).toBe(0)
            expect(resDefault.stdout).toContain("opt=O3")

            val resO0 = KphpCompileCli().run(
                args = listOf("--target=kotlin", "-O0", "/app/cli_opt.php"),
                fileLoader = loader
            )
            expect(resO0.exitCode).toBe(0)
            expect(resO0.stdout).toContain("opt=O0")
        }

        it("reuses PhpWholeProgramCache across sequential SAPI requests and invalidates on engine.invalidateFiles") {
            val files = linkedMapOf(
                "/srv/index.php" to """<?php echo "v1:" . (${'$'}_GET['name'] ?? 'guest');"""
            )
            val loader = PhpFileLoader { path -> files[PhpFileLoader.canonicalizePath(path)] }
            val engine = PhpEngine()
            val compiler = KphpCompiler(
                engine = engine,
                options = KphpCompilerOptions(
                    optimizationLevel = DynamoOptimizationLevel.O3,
                    fileLoader = loader
                )
            )

            val r1 = KphpSapiRequestSupport.executePhpRequest(
                compiler = compiler,
                scriptFilename = "/srv/index.php",
                superglobals = Superglobals(get = mapOf("name" to PhpValue.PhpString.fromString("Alice"))),
                fileLoader = loader
            )
            expect(r1.body.decodeToString()).toBe("v1:Alice")
            expect(compiler.wholeProgramCache.size).toBe(1)

            val r2 = KphpSapiRequestSupport.executePhpRequest(
                compiler = compiler,
                scriptFilename = "/srv/index.php",
                superglobals = Superglobals(get = mapOf("name" to PhpValue.PhpString.fromString("Bob"))),
                fileLoader = loader
            )
            expect(r2.body.decodeToString()).toBe("v1:Bob")
            expect(compiler.wholeProgramCache.hits >= 1).toBe(true)

            files["/srv/index.php"] = """<?php echo "v2:" . (${'$'}_GET['name'] ?? 'guest');"""
            engine.invalidateFiles(listOf("/srv/index.php"))
            expect(compiler.wholeProgramCache.evictions >= 1).toBe(true)

            val r3 = KphpSapiRequestSupport.executePhpRequest(
                compiler = compiler,
                scriptFilename = "/srv/index.php",
                superglobals = Superglobals(get = mapOf("name" to PhpValue.PhpString.fromString("Eve"))),
                fileLoader = loader
            )
            expect(r3.body.decodeToString()).toBe("v2:Eve")
            engine.close()
        }
    }
}
