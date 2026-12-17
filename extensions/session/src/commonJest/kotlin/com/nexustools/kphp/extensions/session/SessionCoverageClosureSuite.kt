package com.nexustools.kphp.extensions.session

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpInMemoryExtensionRegistrar
import com.nexustools.kphp.runtime.PhpArrayOffsetRef
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.Superglobals

@JestSuite
val sessionCoverageClosureSuite: JestSuiteNode = jestSuite("SessionCoverageClosureSuite") {
    describe("Session strict mode, ID validation, raw binary serialization, custom handlers, GC, and cookie params") {
        it("rejects invalid session IDs, enforces use_strict_mode, and preserves raw binary bytes, arrays, and objects") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_sess_cov_"))
            try {
                val engine = PhpEngine(extensions = listOf(SessionExtension()))
                val ctx = engine.createContext(
                    superglobals = Superglobals(cookie = mapOf("PHPSESSID" to "attacker_uninitialized_id_123")),
                    hasServerResponseHandler = true
                )
                val warnings = mutableListOf<Pair<Int, String>>()
                ctx.setErrorHandler(
                    PhpValue.PhpClosure { _, callArgs ->
                        warnings.add(callArgs[0].get().toPhpInt().toInt() to callArgs[1].get().toPhpString())
                        PhpValue.PhpBool.TRUE
                    }
                )

                // Inactive guards
                expect(ctx.callFunction("session_write_close")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("session_abort")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("session_reset")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("session_unset")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("session_destroy")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("session_regenerate_id")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("session_encode")).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("session_decode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a|i:1;"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("session_gc")).toBe(PhpValue.PhpBool.FALSE)

                // session_create_id & invalid session_id rejections
                expect(ctx.callFunction("session_create_id", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("p_")))).toPhpString().startsWith("p_")).toBe(true)
                expect(ctx.callFunction("session_id", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("../etc/passwd"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("session_id", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("bad\u0000id"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("session_id", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a".repeat(129)))))).toBe(PhpValue.PhpBool.FALSE)
                expect(warnings.any { it.first == PhpError.E_WARNING }).toBe(true)

                // Cookie params (array + positional)
                ctx.callFunction("session_set_cookie_params", listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf(
                    "lifetime" to PhpValue.PhpInt(3600L),
                    "path" to PhpValue.PhpString.fromString("/app"),
                    "domain" to PhpValue.PhpString.fromString("example.com"),
                    "secure" to PhpValue.PhpBool.TRUE,
                    "httponly" to PhpValue.PhpBool.TRUE,
                    "samesite" to PhpValue.PhpString.fromString("Strict")
                ))))
                val params1 = ctx.callFunction("session_get_cookie_params") as PhpValue.PhpArray
                expect(params1["lifetime"]?.toPhpInt()).toBe(3600L)
                expect(params1["samesite"]?.toPhpString()).toBe("Strict")

                ctx.callFunction("session_set_cookie_params", listOf(
                    PhpLiteralCell(PhpValue.PhpInt(600L)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("/")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("")),
                    PhpLiteralCell(PhpValue.PhpBool.FALSE),
                    PhpLiteralCell(PhpValue.PhpBool.TRUE)
                ))
                expect(ctx.callFunction("session_name", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("APPSESS")))).toPhpString()).toBe("PHPSESSID")

                // use_strict_mode = 1 rejects uninitialized SID from cookie and generates a fresh SID
                ctx.ini.set("session.use_strict_mode", "1")
                ctx.callFunction("session_save_path", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tempDir))))
                expect(ctx.callFunction("session_start", listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf(
                    "name" to PhpValue.PhpString.fromString("PHPSESSID"),
                    "save_path" to PhpValue.PhpString.fromString(tempDir)
                ))))).toBe(PhpValue.PhpBool.TRUE)
                val sid = ctx.callFunction("session_id").toPhpString()
                expect(sid == "attacker_uninitialized_id_123").toBe(false)
                expect(sid.length).toBe(32)

                // Duplicate session_start emits E_NOTICE and returns TRUE
                expect(ctx.callFunction("session_start")).toBe(PhpValue.PhpBool.TRUE)
                expect(warnings.any { it.first == PhpError.E_NOTICE }).toBe(true)

                // Store raw binary bytes, array, null, bool, double, stdClass object
                val rawBytes = byteArrayOf(0x00, 0x7F, 0x80.toByte(), 0xFF.toByte(), 0x10)
                val stdObj = ctx.createObject("stdclass").apply { writePropertyRaw("k", PhpValue.PhpString.fromString("v")) }
                PhpArrayOffsetRef(ctx, ctx.getVarRef("_SESSION"), PhpValue.PhpString.fromString("bin"))
                    .set(PhpValue.PhpString.fromBytes(rawBytes))
                PhpArrayOffsetRef(ctx, ctx.getVarRef("_SESSION"), PhpValue.PhpString.fromString("arr"))
                    .set(PhpValue.PhpArray.assocOf("x" to PhpValue.PhpInt(1L)))
                PhpArrayOffsetRef(ctx, ctx.getVarRef("_SESSION"), PhpValue.PhpString.fromString("obj"))
                    .set(stdObj)
                PhpArrayOffsetRef(ctx, ctx.getVarRef("_SESSION"), PhpValue.PhpString.fromString("nil"))
                    .set(PhpValue.PhpNull)
                PhpArrayOffsetRef(ctx, ctx.getVarRef("_SESSION"), PhpValue.PhpString.fromString("bad|key"))
                    .set(PhpValue.PhpInt(99L))

                expect(ctx.callFunction("session_commit")).toBe(PhpValue.PhpBool.TRUE)

                // Strict mode accepts existing session ID and restores exact raw binary bytes
                val ctx2 = engine.createContext(
                    superglobals = Superglobals(cookie = mapOf("PHPSESSID" to sid)),
                    hasServerResponseHandler = true
                )
                ctx2.ini.set("session.use_strict_mode", "1")
                expect(ctx2.callFunction("session_start", listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf(
                    "save_path" to PhpValue.PhpString.fromString(tempDir),
                    "use_strict_mode" to PhpValue.PhpBool.TRUE,
                    "cookie_lifetime" to PhpValue.PhpInt(60L),
                    "cookie_path" to PhpValue.PhpString.fromString("/"),
                    "cookie_domain" to PhpValue.PhpString.fromString(""),
                    "cookie_secure" to PhpValue.PhpBool.FALSE,
                    "cookie_httponly" to PhpValue.PhpBool.TRUE,
                    "cookie_samesite" to PhpValue.PhpString.fromString("Lax")
                ))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx2.callFunction("session_id").toPhpString()).toBe(sid)
                val sess2 = ctx2.getVar("_SESSION") as PhpValue.PhpArray
                val restoredBytes = (sess2["bin"] as PhpValue.PhpString).asBytes()
                expect(restoredBytes.contentEquals(rawBytes)).toBe(true)
                expect((sess2["arr"] as PhpValue.PhpArray)["x"]?.toPhpInt()).toBe(1L)

                // session_unset, session_reset, session_decode, session_abort, session_gc
                expect(ctx2.callFunction("session_unset")).toBe(PhpValue.PhpBool.TRUE)
                expect((ctx2.getVar("_SESSION") as PhpValue.PhpArray).size).toBe(0)
                expect(ctx2.callFunction("session_reset")).toBe(PhpValue.PhpBool.TRUE)
                expect((ctx2.getVar("_SESSION") as PhpValue.PhpArray).size > 0).toBe(true)
                expect(ctx2.callFunction("session_decode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("d|i:5;b|b:1;f|d:2.5;"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx2.callFunction("session_abort")).toBe(PhpValue.PhpBool.TRUE)

                // read_and_close + session_gc with negative maxlifetime to force cleanup
                val ctx3 = engine.createContext(hasServerResponseHandler = true)
                ctx3.callFunction("session_save_path", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tempDir))))
                ctx3.ini.set("session.gc_maxlifetime", "-60")
                ctx3.callFunction("session_start")
                expect(ctx3.callFunction("session_gc").toPhpInt() >= 1L).toBe(true)
                ctx3.callFunction("session_write_close")

                val ctx4 = engine.createContext(hasServerResponseHandler = true)
                ctx4.callFunction("session_save_path", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tempDir))))
                expect(ctx4.callFunction("session_start", listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf("read_and_close" to PhpValue.PhpBool.TRUE))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx4.callFunction("session_status").toPhpInt()).toBe(SessionExtension.PHP_SESSION_NONE.toLong())

                // FileSessionHandler invalid ID guards & PhpSessionSerializer malformed payloads
                val handler = FileSessionHandler(tempDir)
                expect(handler.exists("../bad")).toBe(false)
                expect(handler.readBytes("../bad").isEmpty()).toBe(true)
                expect(handler.read("missing")).toBe("")
                expect(handler.writeBytes("../bad", byteArrayOf(1))).toBe(false)
                expect(handler.write("direct_id", "k|i:1;")).toBe(false)
                expect(handler.write("direct-id", "k|i:1;")).toBe(true)
                expect(handler.read("direct-id")).toBe("k|i:1;")
                expect(handler.destroy("../bad")).toBe(false)
                expect(PhpSessionSerializer.encode(ctx, PhpValue.PhpArray.assocOf("a" to PhpValue.PhpInt(1L)))).toBe("a|i:1;")
                expect(PhpSessionSerializer.decode(ctx, "bad_no_pipe", PhpValue.PhpArray())).toBe(false)
                expect(PhpSessionSerializer.decode(ctx, "k|s:99:\"short\";", PhpValue.PhpArray())).toBe(false)
                expect(PhpSessionSerializer.decode(ctx, "k|a:1:{i:0;", PhpValue.PhpArray())).toBe(false)
                expect(PhpSessionSerializer.decode(ctx, "k|O:3:\"Foo\":1:{s:1:\"x\";", PhpValue.PhpArray())).toBe(false)

                ctx.close(); ctx2.close(); ctx3.close(); ctx4.close()
                engine.close()
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }

        it("supports custom SessionHandler object and 6-callback session_set_save_handler") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_sess_custom_"))
            try {
                val engine = PhpEngine(extensions = listOf(SessionExtension()))
                val ctx = engine.createContext(hasServerResponseHandler = true)

                // Invalid <6 args returns FALSE
                expect(ctx.callFunction("session_set_save_handler", listOf(PhpLiteralCell(PhpValue.PhpNull)))).toBe(PhpValue.PhpBool.FALSE)

                // Built-in SessionHandler object
                val shObj = ctx.createObject("SessionHandler")
                expect(ctx.callFunction("session_set_save_handler", listOf(PhpLiteralCell(shObj)))).toBe(PhpValue.PhpBool.TRUE)
                ctx.callFunction("session_save_path", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tempDir))))
                ctx.callFunction("session_start")
                PhpArrayOffsetRef(ctx, ctx.getVarRef("_SESSION"), PhpValue.PhpString.fromString("h"))
                    .set(PhpValue.PhpString.fromString("obj"))
                expect(ctx.callFunction("session_gc").toPhpInt() >= 0L).toBe(true)
                ctx.callFunction("session_destroy")

                // Procedural 6-callback handler
                val store = LinkedHashMap<String, ByteArray>()
                val calls = mutableListOf<String>()
                val ok6 = ctx.callFunction("session_set_save_handler", listOf(
                    PhpLiteralCell(PhpValue.PhpClosure { _, _ -> calls.add("open"); PhpValue.PhpBool.TRUE }),
                    PhpLiteralCell(PhpValue.PhpClosure { _, _ -> calls.add("close"); PhpValue.PhpBool.TRUE }),
                    PhpLiteralCell(PhpValue.PhpClosure { _, args ->
                        calls.add("read")
                        PhpValue.PhpString.fromBytes(store[args[0].get().toPhpString()] ?: ByteArray(0))
                    }),
                    PhpLiteralCell(PhpValue.PhpClosure { _, args ->
                        calls.add("write")
                        store[args[0].get().toPhpString()] = args[1].get().toPhpBytes()
                        PhpValue.PhpBool.TRUE
                    }),
                    PhpLiteralCell(PhpValue.PhpClosure { _, args ->
                        calls.add("destroy")
                        store.remove(args[0].get().toPhpString())
                        PhpValue.PhpBool.TRUE
                    }),
                    PhpLiteralCell(PhpValue.PhpClosure { _, _ -> calls.add("gc"); PhpValue.PhpInt(2L) })
                ))
                expect(ok6).toBe(PhpValue.PhpBool.TRUE)
                ctx.callFunction("session_start")
                PhpArrayOffsetRef(ctx, ctx.getVarRef("_SESSION"), PhpValue.PhpString.fromString("cb"))
                    .set(PhpValue.PhpInt(42L))
                expect(ctx.callFunction("session_gc").toPhpInt()).toBe(2L)
                ctx.callFunction("session_write_close")
                expect(calls).toContain("open")
                expect(calls).toContain("write")
                expect(calls).toContain("gc")
                expect(calls).toContain("close")

                ctx.close()
                engine.close()
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }

        it("registers cleanly in KphpInMemoryExtensionRegistrar") {
            val reg = KphpInMemoryExtensionRegistrar()
            SessionExtension().register(reg)
            expect(reg.invokeFunction("session_create_id", listOf(KphpAbiValue.Str("t_"))).asString().startsWith("t_")).toBe(true)
            reg.shutdown()
        }
    }
}
