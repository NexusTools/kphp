package com.nexustools.kphp.extensions.hash

import com.nexustools.jitdynamo.ir.DynamoIrBuilder
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoParamDecl
import com.nexustools.jitdynamo.ir.DynamoType
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationPipeline
import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpDefaultOptimizationRegistrar
import com.nexustools.kphp.abi.KphpInMemoryExtensionRegistrar
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpEngineCompileConfig
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.optimizer.PhpOptimizationContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val hashCoverageClosureSuite: JestSuiteNode = jestSuite("HashCoverageClosureSuite") {
    describe("Legacy digests, file hashes, HMAC, PBKDF2, HKDF, incremental contexts, and crypt") {
        it("computes md2, md4, crc32b, adler32, raw digests, and file-based hash functions including missing-file warnings") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_hash_cov_"))
            val samplePath = KNodePath.join(tempDir, "sample.bin")
            val missingPath = KNodePath.join(tempDir, "does_not_exist.bin")
            try {
                KNodeFs.writeFileSync(samplePath, KNodeBuffer.from("abc"))

                val engine = PhpEngine(extensions = listOf(HashExtension()))
                val ctx = engine.createContext()
                val warnings = mutableListOf<String>()
                ctx.setErrorHandler(
                    PhpValue.PhpClosure { _, callArgs ->
                        warnings.add(callArgs[1].get().toPhpString())
                        PhpValue.PhpBool.TRUE
                    }
                )

                // Legacy digests + normalized algo names
                expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("md2")), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString())
                    .toBe("da853b0d3f88d99b30283a69e6ded6bb")
                expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("md4")), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString())
                    .toBe("a448017aaf21d8525fc10ae87aa6729d")
                expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("crc32b")), PhpLiteralCell(PhpValue.PhpString.fromString("123456789")))).toPhpString())
                    .toBe("cbf43926")
                expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("adler32")), PhpLiteralCell(PhpValue.PhpString.fromString("Wikipedia")))).toPhpString())
                    .toBe("11e60398")
                expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SHA-1")), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString())
                    .toBe("a9993e364706816aba3e25717850c26c9cd0d89d")
                expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SHA-224")), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString().length)
                    .toBe(56)
                expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SHA-384")), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString().length)
                    .toBe(96)
                expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SHA-512")), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString().length)
                    .toBe(128)
                expect(ctx.callFunction("hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("no_such_algo")), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))))
                    .toBe(PhpValue.PhpBool.FALSE)

                // Raw binary output
                val rawMd5 = ctx.callFunction("md5", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")), PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpString
                expect(rawMd5.asBytes().size).toBe(16)
                val rawSha1 = ctx.callFunction("sha1", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abc")), PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpString
                expect(rawSha1.asBytes().size).toBe(20)

                // File hashes + planned file hashes + missing file warnings
                expect(ctx.callFunction("md5_file", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(samplePath)))).toPhpString())
                    .toBe("900150983cd24fb0d6963f7d28e17f72")
                expect(ctx.callFunction("md5_file", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(missingPath)))))
                    .toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("sha1_file", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(samplePath)))).toPhpString())
                    .toBe("a9993e364706816aba3e25717850c26c9cd0d89d")
                expect(ctx.callFunction("sha1_file", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(missingPath)))))
                    .toBe(PhpValue.PhpBool.FALSE)

                expect(ctx.callFunction("hash_file", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("sha256")), PhpLiteralCell(PhpValue.PhpString.fromString(samplePath)))).toPhpString())
                    .toBe("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
                expect(ctx.callFunction("hash_file", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("sha256")), PhpLiteralCell(PhpValue.PhpString.fromString(missingPath)))))
                    .toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("hash_file", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("unknown")), PhpLiteralCell(PhpValue.PhpString.fromString(samplePath)))))
                    .toBe(PhpValue.PhpBool.FALSE)

                expect(ctx.callFunction("hash_hmac_file", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("sha256")),
                    PhpLiteralCell(PhpValue.PhpString.fromString(samplePath)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("secret"))
                )).toPhpString().length).toBe(64)
                expect(ctx.callFunction("hash_hmac_file", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("sha256")),
                    PhpLiteralCell(PhpValue.PhpString.fromString(missingPath)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("secret"))
                ))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("hash_hmac_file", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("no_algo")),
                    PhpLiteralCell(PhpValue.PhpString.fromString(samplePath)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("secret"))
                ))).toBe(PhpValue.PhpBool.FALSE)

                // Planned entrypoints with Array, Serialized String, String, and Null plans
                val arrayPlan = PhpValue.PhpArray.assocOf("algo" to PhpValue.PhpString.fromString("sha256"))
                val serializedPlan = PhpValue.PhpString.fromString("HashAlgoPlan(normalizedAlgo=sha256, digestLengthBytes=32, isSupported=true)")
                val badSerialized = PhpValue.PhpString.fromString("HashAlgoPlan(ignored=1)")

                expect(ctx.callFunction("__kphp_hash_planned", listOf(PhpLiteralCell(arrayPlan), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString())
                    .toBe("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
                expect(ctx.callFunction("__kphp_hash_planned", listOf(PhpLiteralCell(serializedPlan), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpString())
                    .toBe("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
                expect(ctx.callFunction("__kphp_hash_planned", listOf(PhpLiteralCell(badSerialized), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))))
                    .toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("__kphp_hash_planned", listOf(PhpLiteralCell(PhpValue.PhpNull), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))))
                    .toBe(PhpValue.PhpBool.FALSE)

                expect(ctx.callFunction("__kphp_hash_file_planned", listOf(PhpLiteralCell(arrayPlan), PhpLiteralCell(PhpValue.PhpString.fromString(samplePath)))).toPhpString())
                    .toBe("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
                expect(ctx.callFunction("__kphp_hash_file_planned", listOf(PhpLiteralCell(arrayPlan), PhpLiteralCell(PhpValue.PhpString.fromString(missingPath)))))
                    .toBe(PhpValue.PhpBool.FALSE)

                expect(ctx.callFunction("__kphp_hash_hmac_planned", listOf(
                    PhpLiteralCell(serializedPlan),
                    PhpLiteralCell(PhpValue.PhpString.fromString("abc")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("k"))
                )).toPhpString().length).toBe(64)
                expect(ctx.callFunction("__kphp_hash_hmac_file_planned", listOf(
                    PhpLiteralCell(arrayPlan),
                    PhpLiteralCell(PhpValue.PhpString.fromString(samplePath)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("k"))
                )).toPhpString().length).toBe(64)
                expect(ctx.callFunction("__kphp_hash_hmac_file_planned", listOf(
                    PhpLiteralCell(arrayPlan),
                    PhpLiteralCell(PhpValue.PhpString.fromString(missingPath)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("k"))
                ))).toBe(PhpValue.PhpBool.FALSE)

                // PBKDF2 & HKDF (including planned, raw, zero-length default, invalid iterations/algo)
                val pbkdfRaw = ctx.callFunction("hash_pbkdf2", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("sha256")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("pass")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("salt")),
                    PhpLiteralCell(PhpValue.PhpInt(10L)),
                    PhpLiteralCell(PhpValue.PhpInt(16L)),
                    PhpLiteralCell(PhpValue.PhpBool.TRUE)
                )) as PhpValue.PhpString
                expect(pbkdfRaw.asBytes().size).toBe(16)
                expect(ctx.callFunction("hash_pbkdf2", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("sha256")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("pass")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("salt")),
                    PhpLiteralCell(PhpValue.PhpInt(0L))
                ))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("__kphp_hash_pbkdf2_planned", listOf(
                    PhpLiteralCell(arrayPlan),
                    PhpLiteralCell(PhpValue.PhpString.fromString("pass")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("salt")),
                    PhpLiteralCell(PhpValue.PhpInt(5L)),
                    PhpLiteralCell(PhpValue.PhpInt(0L)),
                    PhpLiteralCell(PhpValue.PhpBool.FALSE)
                )).toPhpString().length).toBe(64)
                expect(ctx.callFunction("__kphp_hash_pbkdf2_planned", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("bad_algo")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("pass")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("salt")),
                    PhpLiteralCell(PhpValue.PhpInt(5L))
                ))).toBe(PhpValue.PhpBool.FALSE)

                expect((ctx.callFunction("__kphp_hash_hkdf_planned", listOf(
                    PhpLiteralCell(arrayPlan),
                    PhpLiteralCell(PhpValue.PhpString.fromString("secret")),
                    PhpLiteralCell(PhpValue.PhpInt(0L)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("info")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("salt"))
                )) as PhpValue.PhpString).asBytes().size).toBe(32)
                expect(ctx.callFunction("hash_hkdf", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("bad_algo")),
                    PhpLiteralCell(PhpValue.PhpString.fromString("secret")),
                    PhpLiteralCell(PhpValue.PhpInt(16L))
                ))).toBe(PhpValue.PhpBool.FALSE)

                // hash_algos / hash_hmac_algos / password_algos / hash_equals mismatch
                expect((ctx.callFunction("hash_algos") as PhpValue.PhpArray).size > 5).toBe(true)
                expect((ctx.callFunction("hash_hmac_algos") as PhpValue.PhpArray).size > 3).toBe(true)
                expect((ctx.callFunction("password_algos") as PhpValue.PhpArray).size).toBe(1)
                expect(ctx.callFunction("hash_equals", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ab")), PhpLiteralCell(PhpValue.PhpString.fromString("abc"))))).toBe(PhpValue.PhpBool.FALSE)

                // Incremental hash HMAC, copy, planned init, invalid object error paths
                val hmacCtx = ctx.callFunction("hash_init", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("sha256")),
                    PhpLiteralCell(PhpValue.PhpInt(1L)),
                    PhpLiteralCell(PhpValue.PhpString.fromString("key"))
                ))
                expect(ctx.callFunction("hash_update", listOf(PhpLiteralCell(hmacCtx), PhpLiteralCell(PhpValue.PhpString.fromString("data"))))).toBe(PhpValue.PhpBool.TRUE)
                val copied = ctx.callFunction("hash_copy", listOf(PhpLiteralCell(hmacCtx)))
                expect(ctx.callFunction("hash_final", listOf(PhpLiteralCell(hmacCtx))).toPhpString())
                    .toBe(ctx.callFunction("hash_final", listOf(PhpLiteralCell(copied))).toPhpString())
                expect(ctx.callFunction("hash_init", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("bad_algo"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("__kphp_hash_init_planned", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("bad_algo"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("hash_update", listOf(PhpLiteralCell(PhpValue.PhpNull), PhpLiteralCell(PhpValue.PhpString.fromString("x"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("hash_final", listOf(PhpLiteralCell(PhpValue.PhpNull)))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("hash_copy", listOf(PhpLiteralCell(PhpValue.PhpNull)))).toBe(PhpValue.PhpBool.FALSE)

                // password_hash / needs_rehash / get_info / crypt variants
                expect(ctx.callFunction("password_hash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("pw")), PhpLiteralCell(PhpValue.PhpString.fromString("argon99"))))).toBe(PhpValue.PhpBool.FALSE)
                val customSaltHash = ctx.callFunction("password_hash", listOf(
                    PhpLiteralCell(PhpValue.PhpString.fromString("pw")),
                    PhpLiteralCell(PhpValue.PhpNull),
                    PhpLiteralCell(PhpValue.PhpArray.assocOf(
                        "cost" to PhpValue.PhpInt(4L),
                        "salt" to PhpValue.PhpString.fromString("abcdefghijklmnopqrstuv")
                    ))
                )).toPhpString()
                expect(customSaltHash.startsWith("\$2y\$04\$")).toBe(true)
                expect(ctx.callFunction("password_needs_rehash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(customSaltHash)), PhpLiteralCell(PhpValue.PhpString.fromString("argon2i"))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("password_needs_rehash", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("not-a-hash"))))).toBe(PhpValue.PhpBool.TRUE)
                val unknownInfo = ctx.callFunction("password_get_info", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("not-a-hash")))) as PhpValue.PhpArray
                expect(unknownInfo["algoName"]?.toPhpString()).toBe("unknown")

                expect(ctx.callFunction("crypt", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("secret")), PhpLiteralCell(PhpValue.PhpString.fromString("\$1\$rasmusle\$")))).toPhpString().startsWith("\$1\$")).toBe(true)
                expect(ctx.callFunction("crypt", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("secret")), PhpLiteralCell(PhpValue.PhpString.fromString("\$5\$rounds\$")))).toPhpString().startsWith("\$5\$")).toBe(true)
                expect(ctx.callFunction("crypt", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("secret")), PhpLiteralCell(PhpValue.PhpString.fromString("\$6\$rounds\$")))).toPhpString().startsWith("\$6\$")).toBe(true)
                expect(ctx.callFunction("crypt", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("secret")), PhpLiteralCell(PhpValue.PhpString.fromString("ab")))).toPhpString().startsWith("ab")).toBe(true)
                expect(ctx.callFunction("crypt", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("secret")), PhpLiteralCell(PhpValue.PhpString.fromString("\$2y\$01\$bad")))).toPhpString()).toBe("*0")
                expect(warnings.isNotEmpty()).toBe(true)

                ctx.close()
                engine.close()
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }

    describe("HashExtension standalone ABI registration and HashIrOptimizationPass edge cases") {
        it("registers into KphpInMemoryExtensionRegistrar and invokes bridged functions and shutdown hooks") {
            val reg = KphpInMemoryExtensionRegistrar()
            val ext = HashExtension()
            ext.register(reg)
            expect(reg.constants["PASSWORD_BCRYPT_DEFAULT_COST"]).toEqual(KphpAbiValue.IntVal(BcryptCodec.DEFAULT_COST.toLong()))
            val out = reg.invokeFunction("md5", listOf(KphpAbiValue.Str("abc")))
            expect(out.asString()).toBe("900150983cd24fb0d6963f7d28e17f72")
            val rawOut = reg.invokeFunction("md5", listOf(KphpAbiValue.Str("abc"), KphpAbiValue.Bool(true)))
            expect(rawOut is KphpAbiValue.Bytes).toBe(true)
            reg.shutdown()
        }

        it("covers HashIrOptimizationPass raw folds, planned rewrites for file/pbkdf2/hkdf, and scalar AST/intrinsic edges") {
            val ext = HashExtension()
            val optReg = KphpDefaultOptimizationRegistrar()
            ext.registerOptimizations(optReg)

            // Pure evaluators with raw = true and non-string args
            val evalMd5Raw = optReg.evaluatePureIntrinsic("md5", listOf(123L, true))
            expect(evalMd5Raw is DynamoConstantEvalResult.Value).toBe(true)
            val evalHashRaw = optReg.evaluatePureIntrinsic("hash", listOf("SHA-256", true, 1L))
            expect(evalHashRaw is DynamoConstantEvalResult.Value).toBe(true)
            val evalHmacRaw = optReg.evaluatePureIntrinsic("hash_hmac", listOf("SHA-256", "a", "k", "1"))
            expect(evalHmacRaw is DynamoConstantEvalResult.Value).toBe(true)
            expect(optReg.evaluatePureIntrinsic("hash", listOf("bad_algo", "a"))).toEqual(DynamoConstantEvalResult.Leave)

            // AST optimizers with non-string scalars & raw=true Leave
            val astCtx = PhpOptimizationContext(PhpEngineCompileConfig.default())
            val md5Ast = optReg.astOptFuns["md5"]!!
            expect(md5Ast.optimize(astCtx, listOf(PhpCompileTimeValue.IntVal(42L))) is PhpOptResult.Value).toBe(true)
            expect(md5Ast.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("abc"), PhpCompileTimeValue.BoolVal(true)))).toBe(PhpOptResult.Leave)
            val crcAst = optReg.astOptFuns["crc32"]!!
            expect(crcAst.optimize(astCtx, listOf(PhpCompileTimeValue.NullVal)) is PhpOptResult.Value).toBe(true)
            val hashAst = optReg.astOptFuns["hash"]!!
            expect(hashAst.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("sha256"), PhpCompileTimeValue.BoolVal(true))) is PhpOptResult.Value).toBe(true)
            val hmacAst = optReg.astOptFuns["hash_hmac"]!!
            expect(hmacAst.optimize(astCtx, listOf(PhpCompileTimeValue.StrVal("sha256"), PhpCompileTimeValue.FloatVal(1.5), PhpCompileTimeValue.IntVal(9L))) is PhpOptResult.Value).toBe(true)

            // IR optimization pass: raw md5/sha1/hash/hash_hmac + dynamic hash_file/hash_hmac_file/hash_pbkdf2/hash_hkdf
            val b = DynamoIrBuilder("hash_ir_cov", params = listOf(DynamoParamDecl("dyn", DynamoType.Dynamic)), returnType = DynamoType.Dynamic)
            b.createBlock("entry")
            val pDyn = b.allocReg(DynamoType.Dynamic)
            b.loadParam(pDyn, 0)
            val sAbc = b.allocReg(DynamoType.Str); b.constStr(sAbc, "abc")
            val sAlgo = b.allocReg(DynamoType.Str); b.constStr(sAlgo, "SHA-256")
            val sBadAlgo = b.allocReg(DynamoType.Str); b.constStr(sBadAlgo, "nope_algo")
            val bTrue = b.allocReg(DynamoType.Bool); b.constBool(bTrue, true)
            val iIter = b.allocReg(DynamoType.I64); b.constI64(iIter, 100L)

            val r1 = b.allocReg(DynamoType.Dynamic); b.callDirect(r1, "md5", intArrayOf(sAbc, bTrue))
            val r2 = b.allocReg(DynamoType.Dynamic); b.callDirect(r2, "hash", intArrayOf(sAlgo, sAbc, bTrue))
            val r3 = b.allocReg(DynamoType.Dynamic); b.callDirect(r3, "hash_hmac", intArrayOf(sAlgo, sAbc, sAbc, bTrue))
            val r4 = b.allocReg(DynamoType.Dynamic); b.callDirect(r4, "hash_file", intArrayOf(sAlgo, pDyn))
            val r5 = b.allocReg(DynamoType.Dynamic); b.callDirect(r5, "hash_hmac_file", intArrayOf(sAlgo, pDyn, sAbc))
            val r6 = b.allocReg(DynamoType.Dynamic); b.callDirect(r6, "hash_pbkdf2", intArrayOf(sAlgo, pDyn, sAbc, iIter))
            val r7 = b.allocReg(DynamoType.Dynamic); b.callDirect(r7, "hash_hkdf", intArrayOf(sAlgo, pDyn))
            val r8 = b.allocReg(DynamoType.Dynamic); b.callDirect(r8, "hash", intArrayOf(sBadAlgo, pDyn))
            val r9 = b.allocReg(DynamoType.Dynamic); b.callDirect(r9, "hash_file", intArrayOf(pDyn, pDyn))
            val rOut = b.allocReg(DynamoType.Dynamic)
            b.newArray(rOut, intArrayOf(r1, r2, r3, r4, r5, r6, r7, r8, r9))
            b.ret(rOut)

            val mod = DynamoModule("hash_cov_mod", functions = listOf(b.build()), exports = listOf("hash_ir_cov"))
            val optimized = DynamoOptimizationPipeline(
                level = DynamoOptimizationLevel.O3,
                intrinsicRegistry = optReg.buildIntrinsicRegistry(),
                customPasses = optReg.irPasses
            ).optimizeModule(mod)
            val fn = optimized.functions.first()
            val callees = fn.blocks.flatMap { it.instructions }
                .filter { it.opcode == DynamoOpcode.CALL_DIRECT }
                .mapNotNull { fn.constantPool.symbols.getOrNull(it.symbolIndex) }
            expect(callees.contains("__kphp_hash_file_planned")).toBe(true)
            expect(callees.contains("__kphp_hash_hmac_file_planned")).toBe(true)
            expect(callees.contains("__kphp_hash_pbkdf2_planned")).toBe(true)
            expect(callees.contains("__kphp_hash_hkdf_planned")).toBe(true)
        }
    }
}
