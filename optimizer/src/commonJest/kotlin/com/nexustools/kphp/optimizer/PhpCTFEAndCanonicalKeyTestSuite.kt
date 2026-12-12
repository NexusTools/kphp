package com.nexustools.kphp.optimizer

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.kphp.optimizer.PhpCompileTimeValue.*
import com.nexustools.kphp.parser.PhpParser
import com.nexustools.kphp.parser.ast.*

@JestSuite
val phpCTFEAndCanonicalKeyTestSuite: JestSuiteNode = jestSuite("PhpCTFEAndCanonicalKeyTestSuite") {
    describe("Unified canonical lowercase keys and PHP 8 exact constant normalization") {
        it("normalizes symbol names with $$ separator and constants with lowercase namespace prefix only") {
            expect(PhpOptimizationContext.normalizeSymbolName("\\App\\Http\\Router")).toBe("app$$" + "http$$" + "router")
            expect(PhpOptimizationContext.normalizeSymbolName("StrLen")).toBe("strlen")
            expect(PhpOptimizationContext.normalizeConstantName("\\App\\Http\\MAX_RETRIES")).toBe("app$$" + "http$$" + "MAX_RETRIES")
            expect(PhpOptimizationContext.normalizeConstantName("\\MY_CONST")).toBe("MY_CONST")
            expect(PhpDeclaredSymbolCollector.qualifyLower("App\\Sub", "MyFunc")).toBe("app$$" + "sub$$" + "myfunc")
            expect(PhpDeclaredSymbolCollector.qualifyExact("App\\Sub", "API_Key")).toBe("app$$" + "sub$$" + "API_Key")
        }

        it("distinguishes PHP 8 case-sensitive constants while matching case-insensitive namespace prefixes") {
            val config = PhpEngineCompileConfig.default()
                .withConstant("App\\Config\\MODE", StrVal("prod"))
                .withConstant("App\\Config\\mode", StrVal("dev"))
            val code = """
                <?php
                namespace app\config;
                ${'$'}upper = MODE;
                ${'$'}lower = mode;
                ${'$'}defUpper = defined('APP\\CONFIG\\MODE');
                ${'$'}defMiss = defined('App\\Config\\Mode');
            """.trimIndent()
            val parsed = PhpParser(code, "const_case.php").parse()
            val optimized = PhpIntraFileOptimizer(config).optimize(parsed)
            val ns = optimized.statements[0] as PhpNamespaceStmt
            fun rhs(idx: Int) = ((ns.statements[idx] as PhpExpressionStmt).expression as PhpAssignExpr).value
            expect((rhs(0) as PhpStringLit).value).toBe("prod")
            expect((rhs(1) as PhpStringLit).value).toBe("dev")
            expect((rhs(2) as PhpBoolLit).value).toBe(true)
            expect(rhs(3)).toBeInstanceOf(PhpCallExpr::class)
        }

        it("folds Foo::CONST, self::CONST, isset(literal), and empty(literal)") {
            val code = """
                <?php
                namespace Demo;
                class Box {
                    public const SIZE = 64;
                    public function getSize(): int {
                        return self::SIZE;
                    }
                }
                ${'$'}a = Box::SIZE;
                ${'$'}b = isset(123, "ok");
                ${'$'}c = isset(123, null);
                ${'$'}d = empty("");
                ${'$'}e = empty("nonempty");
            """.trimIndent()
            val parsed = PhpParser(code, "class_const.php").parse()
            val optimized = PhpIntraFileOptimizer().optimize(parsed)
            val ns = optimized.statements[0] as PhpNamespaceStmt
            val cls = ns.statements[0] as PhpClassDecl
            val method = cls.members[1] as PhpMethodDecl
            expect(((method.body!![0] as PhpReturnStmt).expression as PhpIntLit).value).toBe(64L)

            fun rhs(idx: Int) = ((ns.statements[idx] as PhpExpressionStmt).expression as PhpAssignExpr).value
            expect((rhs(1) as PhpIntLit).value).toBe(64L)
            expect((rhs(2) as PhpBoolLit).value).toBe(true)
            expect((rhs(3) as PhpBoolLit).value).toBe(false)
            expect((rhs(4) as PhpBoolLit).value).toBe(true)
            expect((rhs(5) as PhpBoolLit).value).toBe(false)
        }
    }

    describe("Expanded PhpBuiltinOptFuns CTFE across strings, encoding/hash/json/pack, math/types/arrays/paths") {
        val optFuns = PhpBuiltinOptFuns.defaultOptFuns()
        val ctx = PhpOptimizationContext(
            config = PhpEngineCompileConfig.default()
                .withBuiltinTraits("Loggable")
                .withBuiltinEnums("Suit")
        )

        fun fold(name: String, vararg args: PhpCompileTimeValue): PhpCompileTimeValue {
            val fn = optFuns[name] ?: error("Missing optFun: $name")
            val res = fn.optimize(ctx, args.toList())
            return (res as? PhpOptResult.Value)?.value
                ?: error("Expected folded value for $name($args), got $res")
        }

        it("folds all string CTFE functions") {
            expect((fold("strlen", StrVal("héllo")) as IntVal).value).toBe(6L)
            expect((fold("strtolower", StrVal("HeLLo")) as StrVal).value).toBe("hello")
            expect((fold("strtoupper", StrVal("HeLLo")) as StrVal).value).toBe("HELLO")
            expect((fold("ucfirst", StrVal("hello")) as StrVal).value).toBe("Hello")
            expect((fold("lcfirst", StrVal("Hello")) as StrVal).value).toBe("hello")
            expect((fold("trim", StrVal("  hi \n")) as StrVal).value).toBe("hi")
            expect((fold("ltrim", StrVal("..hi..", ), StrVal(".")) as StrVal).value).toBe("hi..")
            expect((fold("rtrim", StrVal("..hi..", ), StrVal(".")) as StrVal).value).toBe("..hi")
            expect((fold("substr", StrVal("abcdef"), IntVal(1), IntVal(3)) as StrVal).value).toBe("bcd")
            expect((fold("strpos", StrVal("banana"), StrVal("na")) as IntVal).value).toBe(2L)
            expect((fold("stripos", StrVal("BaNaNa"), StrVal("NA")) as IntVal).value).toBe(2L)
            expect((fold("strrpos", StrVal("banana"), StrVal("na")) as IntVal).value).toBe(4L)
            expect((fold("str_contains", StrVal("hello world"), StrVal("wor")) as BoolVal).value).toBe(true)
            expect((fold("str_starts_with", StrVal("hello"), StrVal("he")) as BoolVal).value).toBe(true)
            expect((fold("str_ends_with", StrVal("hello"), StrVal("lo")) as BoolVal).value).toBe(true)
            expect((fold("str_replace", StrVal("a"), StrVal("o"), StrVal("banana")) as StrVal).value).toBe("bonono")
            expect((fold("str_repeat", StrVal("ab"), IntVal(3)) as StrVal).value).toBe("ababab")
            expect((fold("str_pad", StrVal("42"), IntVal(5), StrVal("0"), IntVal(0)) as StrVal).value).toBe("00042")
            expect((fold("strrev", StrVal("abc")) as StrVal).value).toBe("cba")
            expect((fold("implode", StrVal(","), ArrayVal(mapOf(IntKey(0) to StrVal("a"), IntKey(1) to StrVal("b")))) as StrVal).value).toBe("a,b")
            expect((fold("join", StrVal("-"), ArrayVal(mapOf(IntKey(0) to StrVal("x"), IntKey(1) to StrVal("y")))) as StrVal).value).toBe("x-y")
            val exploded = fold("explode", StrVal(","), StrVal("a,b,c")) as ArrayVal
            expect(exploded.entries.size).toBe(3)
            expect((exploded.entries[IntKey(1)] as StrVal).value).toBe("b")
            expect((fold("sprintf", StrVal("%s:%03d"), StrVal("id"), IntVal(7)) as StrVal).value).toBe("id:007")
            expect((fold("ord", StrVal("A")) as IntVal).value).toBe(65L)
            expect((fold("chr", IntVal(66)) as StrVal).value).toBe("B")
            expect((fold("bin2hex", StrVal("hi")) as StrVal).value).toBe("6869")
            expect((fold("hex2bin", StrVal("6869")) as StrVal).value).toBe("hi")
            expect((fold("substr_count", StrVal("ababab"), StrVal("ab")) as IntVal).value).toBe(3L)
        }

        it("folds encoding, crypto hash, json, http_build_query, and pack CTFE functions") {
            expect((fold("base64_encode", StrVal("hello")) as StrVal).value).toBe("aGVsbG8=")
            expect((fold("base64_decode", StrVal("aGVsbG8=")) as StrVal).value).toBe("hello")
            expect((fold("urlencode", StrVal("a b+c")) as StrVal).value).toBe("a+b%2Bc")
            expect((fold("rawurlencode", StrVal("a b~c")) as StrVal).value).toBe("a%20b~c")
            expect((fold("urldecode", StrVal("a+b%2Bc")) as StrVal).value).toBe("a b+c")
            expect((fold("rawurldecode", StrVal("a%20b+c")) as StrVal).value).toBe("a b+c")
            expect((fold("htmlspecialchars", StrVal("<a href=\"x\">'&")) as StrVal).value).toBe("&lt;a href=&quot;x&quot;&gt;&#039;&amp;")
            expect((fold("htmlentities", StrVal("<b>")) as StrVal).value).toBe("&lt;b&gt;")
            expect((fold("md5", StrVal("abc")) as StrVal).value).toBe("900150983cd24fb0d6963f7d28e17f72")
            expect((fold("sha1", StrVal("abc")) as StrVal).value).toBe("a9993e364706816aba3e25717850c26c9cd0d89d")
            expect((fold("crc32", StrVal("123456789")) as IntVal).value).toBe(0xcbf43926L)
            expect((fold("hash", StrVal("sha256"), StrVal("abc")) as StrVal).value).toBe(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            )
            expect((fold("hash_hmac", StrVal("sha256"), StrVal("what do ya want for nothing?"), StrVal("Jefe")) as StrVal).value).toBe(
                "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"
            )
            val jsonStr = fold("json_encode", ArrayVal(mapOf(StrKey("a") to IntVal(1), StrKey("b") to BoolVal(true)))) as StrVal
            expect(jsonStr.value).toBe("{\"a\":1,\"b\":true}")
            val decoded = fold("json_decode", StrVal("{\"x\":42}"), BoolVal(true)) as ArrayVal
            expect((decoded.entries[StrKey("x")] as IntVal).value).toBe(42L)
            val query = fold("http_build_query", ArrayVal(mapOf(StrKey("k") to StrVal("v 1"), StrKey("n") to IntVal(2)))) as StrVal
            expect(query.value).toBe("k=v+1&n=2")
            expect((fold("pack", StrVal("C3"), IntVal(65), IntVal(66), IntVal(67)) as StrVal).value).toBe("ABC")
        }

        it("folds math, types, arrays, paths, and trait/enum introspection CTFE functions") {
            expect((fold("abs", IntVal(-9)) as IntVal).value).toBe(9L)
            expect((fold("min", IntVal(5), IntVal(2), IntVal(8)) as IntVal).value).toBe(2L)
            expect((fold("max", IntVal(5), IntVal(2), IntVal(8)) as IntVal).value).toBe(8L)
            expect((fold("floor", FloatVal(3.9)) as FloatVal).value).toBe(3.0)
            expect((fold("ceil", FloatVal(3.1)) as FloatVal).value).toBe(4.0)
            expect((fold("round", FloatVal(3.456), IntVal(2)) as FloatVal).value).toBe(3.46)
            expect((fold("pow", IntVal(2), IntVal(10)) as IntVal).value).toBe(1024L)
            expect((fold("sqrt", IntVal(16)) as FloatVal).value).toBe(4.0)
            expect((fold("intdiv", IntVal(7), IntVal(2)) as IntVal).value).toBe(3L)
            expect((fold("fmod", FloatVal(5.7), FloatVal(1.3)) as FloatVal).value > 0.4).toBe(true)
            expect((fold("bindec", StrVal("10101")) as IntVal).value).toBe(21L)
            expect((fold("decbin", IntVal(21)) as StrVal).value).toBe("10101")
            expect((fold("dechex", IntVal(255)) as StrVal).value).toBe("ff")
            expect((fold("hexdec", StrVal("ff")) as IntVal).value).toBe(255L)

            expect((fold("is_integer", IntVal(1)) as BoolVal).value).toBe(true)
            expect((fold("is_double", FloatVal(1.5)) as BoolVal).value).toBe(true)
            expect((fold("intval", StrVal("42px")) as IntVal).value).toBe(42L)
            expect((fold("sizeof", ArrayVal(mapOf(IntKey(0) to IntVal(1), IntKey(1) to IntVal(2)))) as IntVal).value).toBe(2L)

            val arr = ArrayVal(mapOf(StrKey("a") to IntVal(10), StrKey("b") to IntVal(20)))
            val keys = fold("array_keys", arr) as ArrayVal
            expect((keys.entries[IntKey(0)] as StrVal).value).toBe("a")
            val vals = fold("array_values", arr) as ArrayVal
            expect((vals.entries[IntKey(1)] as IntVal).value).toBe(20L)
            val flipped = fold("array_flip", arr) as ArrayVal
            expect((flipped.entries[IntKey(10)] as StrVal).value).toBe("a")
            val merged = fold("array_merge", ArrayVal(mapOf(IntKey(0) to StrVal("x"))), ArrayVal(mapOf(IntKey(0) to StrVal("y")))) as ArrayVal
            expect(merged.entries.size).toBe(2)
            val rev = fold("array_reverse", ArrayVal(mapOf(IntKey(0) to StrVal("a"), IntKey(1) to StrVal("b")))) as ArrayVal
            expect((rev.entries[IntKey(0)] as StrVal).value).toBe("b")
            expect((fold("key_exists", StrKey("a").let { StrVal(it.value) }, arr) as BoolVal).value).toBe(true)

            expect((fold("pathinfo", StrVal("/srv/www/app.php"), IntVal(4)) as StrVal).value).toBe("php")
            val pAll = fold("pathinfo", StrVal("/srv/www/app.php")) as ArrayVal
            expect((pAll.entries[StrKey("filename")] as StrVal).value).toBe("app")

            expect((fold("trait_exists", StrVal("Loggable")) as BoolVal).value).toBe(true)
            expect((fold("enum_exists", StrVal("Suit")) as BoolVal).value).toBe(true)
        }
    }

    describe("Pluggable PhpAstOptimizationPass and namespaced Stage 2 tree-shaking") {
        it("runs registered PhpAstOptimizationPass instances in priority order and re-folds constants") {
            val pass = object : PhpAstOptimizationPass {
                override val id: String = "replace_magic_call"
                override val priority: Int = 10
                override fun optimize(program: PhpProgram, context: PhpOptimizationContext): PhpProgram {
                    val rewritten = program.statements.map { stmt ->
                        if (stmt is PhpExpressionStmt && stmt.expression is PhpAssignExpr) {
                            val assign = stmt.expression as PhpAssignExpr
                            if ((assign.value as? PhpCallExpr)?.callee is PhpNameExpr &&
                                ((assign.value as PhpCallExpr).callee as PhpNameExpr).name == "custom_const"
                            ) {
                                stmt.copy(expression = assign.copy(value = PhpIntLit(20, "20", assign.value.span)))
                            } else {
                                stmt
                            }
                        } else {
                            stmt
                        }
                    }
                    return program.copy(statements = rewritten)
                }
            }
            val cfg = PhpEngineCompileConfig.default().withAstPass(pass)
            val code = """
                <?php
                ${'$'}x = custom_const();
                ${'$'}y = strlen("abc");
            """.trimIndent()
            val opt = PhpIntraFileOptimizer(cfg).optimize(PhpParser(code, "pass.php").parse())
            val assignX = (opt.statements[0] as PhpExpressionStmt).expression as PhpAssignExpr
            expect((assignX.value as PhpIntLit).value).toBe(20L)
        }

        it("tree-shakes unused namespaced functions using canonical $$ symbol keys") {
            val files = mapOf(
                "/app/index.php" to """
                    <?php
                    namespace App\Core;
                    function used_fn(): int { return 1; }
                    function unused_fn(): int { return 2; }
                    echo used_fn();
                """.trimIndent()
            )
            val linked = PhpWholeProgramOptimizer().optimize("/app/index.php", PhpFileLoader.inMemory(files))
            expect(linked.report.treeShakenSymbols).toContain("app$$" + "core$$" + "unused_fn")
            expect(linked.report.treeShakenSymbols.contains("app$$" + "core$$" + "used_fn")).toBe(false)
        }
    }
}
