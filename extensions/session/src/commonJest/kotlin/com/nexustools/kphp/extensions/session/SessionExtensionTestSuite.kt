package com.nexustools.kphp.extensions.session

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.runtime.PhpArrayOffsetRef
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.Superglobals

@JestSuite
val sessionExtensionTestSuite: JestSuiteNode = jestSuite("SessionExtensionSuite") {
    describe("Session lifecycle, CSPRNG IDs, file save handler, serialization, and Set-Cookie") {
        it("persists \$_SESSION across requests via KNodeFs and emits Set-Cookie") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_sess_"))
            try {
                val engine = PhpEngine(extensions = listOf(SessionExtension()))
                val ctx1 = engine.createContext(hasServerResponseHandler = true)
                ctx1.callFunction("session_save_path", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tempDir))))
                expect(ctx1.callFunction("session_status").toPhpInt()).toBe(SessionExtension.PHP_SESSION_NONE.toLong())

                expect(ctx1.callFunction("session_start").isTruthy()).toBe(true)
                expect(ctx1.callFunction("session_status").toPhpInt()).toBe(SessionExtension.PHP_SESSION_ACTIVE.toLong())
                val sid = ctx1.callFunction("session_id").toPhpString()
                expect(sid.length).toBe(32)
                expect(ctx1.response.getHeadersList().any { it.startsWith("Set-Cookie: PHPSESSID=$sid") }).toBe(true)

                PhpArrayOffsetRef(ctx1, ctx1.getVarRef("_SESSION"), PhpValue.PhpString.fromString("user"))
                    .set(PhpValue.PhpString.fromString("ada"))
                PhpArrayOffsetRef(ctx1, ctx1.getVarRef("_SESSION"), PhpValue.PhpString.fromString("visits"))
                    .set(PhpValue.PhpInt(3L))

                val encoded = ctx1.callFunction("session_encode").toPhpString()
                expect(encoded).toContain("user|s:3:\"ada\";")
                expect(encoded).toContain("visits|i:3;")

                ctx1.callFunction("session_write_close")
                expect(ctx1.callFunction("session_status").toPhpInt()).toBe(SessionExtension.PHP_SESSION_NONE.toLong())

                // Second request resumes via cookie
                val ctx2 = engine.createContext(
                    superglobals = Superglobals(cookie = mapOf("PHPSESSID" to sid)),
                    hasServerResponseHandler = true
                )
                ctx2.callFunction("session_save_path", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tempDir))))
                ctx2.callFunction("session_start")
                expect(ctx2.callFunction("session_id").toPhpString()).toBe(sid)
                val sess2 = ctx2.getVar("_SESSION") as PhpValue.PhpArray
                expect(sess2["user"]?.toPhpString()).toBe("ada")
                expect(sess2["visits"]?.toPhpInt()).toBe(3L)

                ctx2.callFunction("session_regenerate_id", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE)))
                val sid2 = ctx2.callFunction("session_id").toPhpString()
                expect(sid2 == sid).toBe(false)
                expect(sid2.length).toBe(32)

                ctx2.callFunction("session_destroy")
                expect(ctx2.callFunction("session_status").toPhpInt()).toBe(SessionExtension.PHP_SESSION_NONE.toLong())
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }
}
