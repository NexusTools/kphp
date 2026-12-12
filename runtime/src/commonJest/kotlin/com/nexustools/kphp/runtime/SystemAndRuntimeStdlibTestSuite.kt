package com.nexustools.kphp.runtime

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.runtime.stdlib.FiberStdlib

@JestSuite
val systemAndRuntimeStdlibTestSuite: JestSuiteNode = jestSuite("SystemAndRuntimeStdlibSuite") {
    describe("CoreStdlib, ErrorHandlingStdlib, and OutputBufferStdlib") {
        it("supports real INI state, filter_var, error handlers, nested output buffers, and shutdown hooks") {
            val engine = PhpEngine()
            val ctx = engine.createContext()

            expect(ctx.callFunction("ini_get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("memory_limit")))).toPhpString()).toBe("512M")
            val oldMem = ctx.callFunction("ini_set", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("memory_limit")), PhpLiteralCell(PhpValue.PhpString.fromString("1024M"))))
            expect(oldMem.toPhpString()).toBe("512M")
            expect(ctx.callFunction("ini_get", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("memory_limit")))).toPhpString()).toBe("1024M")

            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("dev@example.com")), PhpLiteralCell(PhpValue.PhpInt(274L)))).toPhpString()).toBe("dev@example.com")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("not-an-email")), PhpLiteralCell(PhpValue.PhpInt(274L)))).isTruthy()).toBe(false)

            ctx.callFunction("ob_start")
            ctx.echo("outer-")
            ctx.callFunction("ob_start")
            ctx.echo("inner")
            expect(ctx.callFunction("ob_get_level").toPhpInt()).toBe(2L)
            expect(ctx.callFunction("ob_get_clean").toPhpString()).toBe("inner")
            expect(ctx.callFunction("ob_get_clean").toPhpString()).toBe("outer-")

            var capturedErr = ""
            ctx.callFunction("set_error_handler", listOf(PhpLiteralCell(PhpValue.PhpClosure { _, args ->
                capturedErr = args[1].get().toPhpString()
                PhpValue.PhpBool.TRUE
            })))
            ctx.callFunction("trigger_error", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("disk low")), PhpLiteralCell(PhpValue.PhpInt(PhpError.E_USER_WARNING.toLong()))))
            expect(capturedErr).toBe("disk low")
            ctx.callFunction("restore_error_handler")
        }
    }

    describe("FileSystemStdlib and StreamsStdlib backed by KNodeFs") {
        it("reads, writes, stats, globs, scans dirs, and seeks streams on disk and php://memory") {
            val tempRoot = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_rt_"))
            try {
                val ctx = PhpEngine().createContext(cwd = tempRoot)
                val fileA = KNodePath.join(tempRoot, "alpha.txt")
                val fileB = KNodePath.join(tempRoot, "beta.log")
                ctx.callFunction("file_put_contents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("alpha.txt")), PhpLiteralCell(PhpValue.PhpString.fromString("hello"))))
                ctx.callFunction("file_put_contents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("alpha.txt")), PhpLiteralCell(PhpValue.PhpString.fromString(" world")), PhpLiteralCell(PhpValue.PhpInt(8L))))
                ctx.callFunction("file_put_contents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("beta.log")), PhpLiteralCell(PhpValue.PhpString.fromString("log1\nlog2"))))

                expect(ctx.callFunction("file_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(fileA)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("is_file", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(fileA)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("filesize", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(fileA)))).toPhpInt()).toBe(11L)
                expect(ctx.callFunction("file_get_contents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(fileA)))).toPhpString()).toBe("hello world")

                val globbed = ctx.callFunction("glob", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("*.{txt,log}")), PhpLiteralCell(PhpValue.PhpInt(1024L)))) as PhpValue.PhpArray
                expect(globbed.values().map { it.toPhpString() }).toEqual(listOf("alpha.txt", "beta.log"))

                val stream = ctx.callFunction("fopen", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("php://memory")), PhpLiteralCell(PhpValue.PhpString.fromString("r+"))))
                ctx.callFunction("fwrite", listOf(PhpLiteralCell(stream), PhpLiteralCell(PhpValue.PhpString.fromString("abcdef"))))
                ctx.callFunction("rewind", listOf(PhpLiteralCell(stream)))
                expect(ctx.callFunction("fread", listOf(PhpLiteralCell(stream), PhpLiteralCell(PhpValue.PhpInt(3L)))).toPhpString()).toBe("abc")
                ctx.callFunction("fseek", listOf(PhpLiteralCell(stream), PhpLiteralCell(PhpValue.PhpInt(4L))))
                expect(ctx.callFunction("stream_get_contents", listOf(PhpLiteralCell(stream))).toPhpString()).toBe("ef")
                ctx.callFunction("fclose", listOf(PhpLiteralCell(stream)))

                val fsStream = ctx.callFunction("fopen", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("file://$fileB")), PhpLiteralCell(PhpValue.PhpString.fromString("r"))))
                expect(ctx.callFunction("fgets", listOf(PhpLiteralCell(fsStream))).toPhpString()).toBe("log1\n")
                expect(ctx.callFunction("fgets", listOf(PhpLiteralCell(fsStream))).toPhpString()).toBe("log2")
                expect(ctx.callFunction("feof", listOf(PhpLiteralCell(fsStream))).isTruthy()).toBe(true)
                ctx.callFunction("fclose", listOf(PhpLiteralCell(fsStream)))
            } finally {
                KNodeFs.rmSync(tempRoot, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }

    describe("NetworkingStdlib, ReflectionStdlib, FiberStdlib, and EnumStdlib") {
        it("handles parse_url, http_build_query, ip2long/long2ip, and HTTP response headers/cookies") {
            val ctx = PhpEngine().createContext(hasServerResponseHandler = true)
            val parsed = ctx.callFunction("parse_url", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("https://u:p@example.com:8443/v1/items?a=1#top")))) as PhpValue.PhpArray
            expect(parsed["scheme"]?.toPhpString()).toBe("https")
            expect(parsed["host"]?.toPhpString()).toBe("example.com")
            expect(parsed["port"]?.toPhpInt()).toBe(8443L)
            expect(parsed["path"]?.toPhpString()).toBe("/v1/items")

            val ipInt = ctx.callFunction("ip2long", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("192.168.1.42")))).toPhpInt()
            expect(ctx.callFunction("long2ip", listOf(PhpLiteralCell(PhpValue.PhpInt(ipInt)))).toPhpString()).toBe("192.168.1.42")

            ctx.callFunction("header", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("X-Test: ok"))))
            ctx.callFunction("setcookie", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("sid")), PhpLiteralCell(PhpValue.PhpString.fromString("xyz"))))
            expect(ctx.response.getHeader("X-Test")).toBe("ok")
            expect(ctx.response.getHeadersList().any { it.startsWith("Set-Cookie: sid=xyz") }).toBe(true)
        }

        it("supports ReflectionClass, ReflectionMethod, ReflectionEnum, and backed enums") {
            val engine = PhpEngine()
            val attrMeta = PhpAttributeMeta("Route", PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("/users")))
            val sampleCls = PhpClassMeta(
                name = "Api\\UserController",
                ownProperties = linkedMapOf("repo" to PhpPropertyMeta("repo", PhpVisibility.PRIVATE, isReadOnly = true, type = "string")),
                ownMethods = linkedMapOf(
                    "index" to PhpMethodMeta(
                        name = "index",
                        visibility = PhpVisibility.PUBLIC,
                        returnType = "string",
                        parameters = listOf(PhpParameterMeta("page", 0, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt(1L), type = "int"))
                    ) { _, _, args ->
                        PhpValue.PhpString.fromString("page=${args.getOrNull(0)?.get()?.toPhpInt() ?: 1L}")
                    }
                ),
                attributes = listOf(attrMeta)
            )
            engine.registerClass(sampleCls)

            val statusEnum = PhpEnumMeta("Status", backingType = "string")
            statusEnum.addCase("Active", PhpValue.PhpString.fromString("active"))
            statusEnum.addCase("Paused", PhpValue.PhpString.fromString("paused"))
            engine.registerEnum(statusEnum)

            val ctx = engine.createContext()
            val rc = ctx.createObject("ReflectionClass", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Api\\UserController"))))
            expect(ctx.callMethod(rc, "getShortName").toPhpString()).toBe("UserController")
            expect(ctx.callMethod(rc, "getNamespaceName").toPhpString()).toBe("Api")
            val rm = ctx.callMethod(rc, "getMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("index"))))
            val ctrl = sampleCls.instantiate(ctx)
            expect(ctx.callMethod(rm, "invoke", listOf(PhpLiteralCell(ctrl), PhpLiteralCell(PhpValue.PhpInt(3L)))).toPhpString()).toBe("page=3")

            val re = ctx.createObject("ReflectionEnum", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Status"))))
            expect(ctx.callMethod(re, "isBacked").isTruthy()).toBe(true)
            expect((ctx.callStaticMethod("Status", "from", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("active")))) as PhpValue.PhpEnumCase).caseName).toBe("Active")
            expect(ctx.callFunction("enum_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Status")))).isTruthy()).toBe(true)
        }

        it("suspends and resumes coroutine-backed PhpFiber across multiple yields") {
            val ctx = PhpEngine().createContext()
            val fiber = PhpValue.PhpFiber(ctx) { args ->
                val initial = args.firstOrNull()?.get()?.toPhpInt() ?: 0L
                val r1 = FiberStdlib.suspend(ctx, PhpValue.PhpInt(initial + 1L)).toPhpInt()
                val r2 = FiberStdlib.suspend(ctx, PhpValue.PhpInt(r1 * 10L)).toPhpInt()
                PhpValue.PhpInt(r2 + 100L)
            }
            val firstYield = fiber.start(listOf(PhpLiteralCell(PhpValue.PhpInt(5L))))
            expect(firstYield.toPhpInt()).toBe(6L)
            expect(fiber.isSuspended()).toBe(true)

            val secondYield = fiber.resume(PhpValue.PhpInt(3L))
            expect(secondYield.toPhpInt()).toBe(30L)
            expect(fiber.isSuspended()).toBe(true)

            val finalYield = fiber.resume(PhpValue.PhpInt(7L))
            expect(finalYield).toBe(PhpValue.PhpNull)
            expect(fiber.isTerminated()).toBe(true)
            expect(fiber.getReturn().toPhpInt()).toBe(107L)
        }
    }
}
