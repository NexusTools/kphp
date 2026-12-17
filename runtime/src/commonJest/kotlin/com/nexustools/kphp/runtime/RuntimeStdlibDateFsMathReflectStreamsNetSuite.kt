package com.nexustools.kphp.runtime

import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.model.KNodeFsRmOptions
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.optimizer.PhpCompileTimeValue
import com.nexustools.kphp.optimizer.PhpOptResult
import com.nexustools.kphp.optimizer.PhpOptimizationContext
import com.nexustools.kphp.runtime.stdlib.CoreStdlib
import com.nexustools.kphp.runtime.stdlib.EnumStdlib
import com.nexustools.kphp.runtime.stdlib.FiberStdlib
import com.nexustools.kphp.runtime.stdlib.FileSystemStdlib
import com.nexustools.kphp.runtime.stdlib.MathStdlib
import com.nexustools.kphp.runtime.stdlib.NetworkingStdlib
import com.nexustools.kphp.runtime.stdlib.ReflectionStdlib
import com.nexustools.kphp.runtime.stdlib.StreamsStdlib

@JestSuite
val runtimeStdlibDateFsMathReflectStreamsNetSuite: JestSuiteNode = jestSuite("RuntimeStdlibDateFsMathReflectStreamsNetSuite") {
    describe("DateTimeStdlib full coverage") {
        it("covers time, microtime, date/gmdate format tokens, mktime, strtotime formats, getdate, localtime, and timezones") {
            val ctx = PhpEngine().createContext()
            expect(ctx.callFunction("time").toPhpInt() > 1_000_000_000L).toBe(true)
            expect(ctx.callFunction("microtime", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE))).toPhpFloat() > 1_000_000_000.0).toBe(true)
            expect(ctx.callFunction("microtime", listOf(PhpLiteralCell(PhpValue.PhpBool.FALSE))).toPhpString().contains(" ")).toBe(true)

            expect(ctx.callFunction("date_default_timezone_get").toPhpString()).toBe("UTC")
            expect(ctx.callFunction("date_default_timezone_set", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Invalid/Zone")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("date_default_timezone_set", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("America/New_York")))).isTruthy()).toBe(true)
            expect((ctx.callFunction("timezone_identifiers_list", listOf(PhpLiteralCell(PhpValue.PhpInt.of(128L)))) as PhpValue.PhpArray).values().any { it.toPhpString() == "Europe/Berlin" }).toBe(true)

            val ts = ctx.callFunction("mktime", listOf(
                PhpLiteralCell(PhpValue.PhpInt.of(14)),
                PhpLiteralCell(PhpValue.PhpInt.of(5)),
                PhpLiteralCell(PhpValue.PhpInt.of(9)),
                PhpLiteralCell(PhpValue.PhpInt.of(13)), // rolls into next year Jan
                PhpLiteralCell(PhpValue.PhpInt.of(2)),
                PhpLiteralCell(PhpValue.PhpInt.of(24))
            )).toPhpInt()
            val fullFmt = ctx.callFunction("date", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("Y y m n F M d j D l N w z W t L S H G h g i s a A u v O P T Z U c r \\x")),
                PhpLiteralCell(PhpValue.PhpInt(ts))
            )).toPhpString()
            expect(fullFmt.startsWith("2025 25 01 1 January Jan 02 2")).toBe(true)
            expect(fullFmt.endsWith("x")).toBe(true)

            val gd = ctx.callFunction("getdate", listOf(PhpLiteralCell(PhpValue.PhpInt(ts)))) as PhpValue.PhpArray
            expect(gd["year"]?.toPhpInt()).toBe(2025L)
            expect(gd["month"]?.toPhpString()).toBe("January")
            val ltAssoc = ctx.callFunction("localtime", listOf(PhpLiteralCell(PhpValue.PhpInt(ts)), PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpArray
            expect(ltAssoc["tm_year"]?.toPhpInt()).toBe(125L)
            val ltIdx = ctx.callFunction("localtime", listOf(PhpLiteralCell(PhpValue.PhpInt(ts)), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpArray
            expect(ltIdx.size).toBe(9)

            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("now")))).toPhpInt() > 0L).toBe(true)
            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("@1700000000")))).toPhpInt()).toBe(1700000000L)
            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("2025-05-10T11:22:33.123456Z")), PhpLiteralCell(PhpValue.PhpInt(0L)))).toPhpInt() > 0L).toBe(true)
            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("2025/05/10 01:02:03")))).toPhpInt() > 0L).toBe(true)
            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Mon, 15 Aug 2005 15:52:01 +0000")))).toPhpInt() > 0L).toBe(true)
            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("today")), PhpLiteralCell(PhpValue.PhpInt(1700000000L)))).toPhpInt() > 0L).toBe(true)
            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("tomorrow")), PhpLiteralCell(PhpValue.PhpInt(1700000000L)))).toPhpInt() > 0L).toBe(true)
            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("yesterday")), PhpLiteralCell(PhpValue.PhpInt(1700000000L)))).toPhpInt() > 0L).toBe(true)
            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("next Monday")), PhpLiteralCell(PhpValue.PhpInt(1700000000L)))).toPhpInt() > 0L).toBe(true)
            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("last Friday")), PhpLiteralCell(PhpValue.PhpInt(1700000000L)))).toPhpInt() > 0L).toBe(true)
            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("+1 year -2 months +3 weeks -4 days +5 hours -6 minutes +7 seconds")), PhpLiteralCell(PhpValue.PhpInt(1700000000L)))).toPhpInt() > 0L).toBe(true)
            expect(ctx.callFunction("strtotime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("not-a-date")))).isTruthy()).toBe(false)
        }

        it("covers DateTime, DateTimeImmutable, DateTimeZone, DateInterval, and procedural date_* wrappers") {
            val ctx = PhpEngine().createContext()
            val tz = ctx.createObject("DateTimeZone", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Europe/Berlin"))))
            expect(ctx.callMethod(tz, "getName").toPhpString()).toBe("Europe/Berlin")
            expect(ctx.callMethod(tz, "getOffset").toPhpInt()).toBe(3600L)
            val badTz = try { ctx.createObject("DateTimeZone", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Bad/TZ")))); false } catch (_: PhpException) { true }
            expect(badTz).toBe(true)

            val iv = ctx.createObject("DateInterval", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("P1Y2M1W3DT4H5M6S"))))
            expect(ctx.callMethod(iv, "format", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("%Y-%M-%D %H:%I:%S %y-%m-%d %h:%i:%s %a %R%r%%")))).toPhpString())
                .toBe("01-02-10 04:05:06 1-2-10 4:5:6 0 +%")

            val dt = ctx.callFunction("date_create", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("2025-03-01 10:00:00")), PhpLiteralCell(tz))) as PhpValue.PhpObject
            expect(ctx.callFunction("date_format", listOf(PhpLiteralCell(dt), PhpLiteralCell(PhpValue.PhpString.fromString("Y-m-d")))).toPhpString()).toBe("2025-03-01")
            ctx.callFunction("date_modify", listOf(PhpLiteralCell(dt), PhpLiteralCell(PhpValue.PhpString.fromString("+1 day"))))
            expect(ctx.callFunction("date_format", listOf(PhpLiteralCell(dt), PhpLiteralCell(PhpValue.PhpString.fromString("Y-m-d")))).toPhpString()).toBe("2025-03-02")
            ctx.callMethod(dt, "add", listOf(PhpLiteralCell(iv)))
            ctx.callMethod(dt, "sub", listOf(PhpLiteralCell(iv)))
            expect(ctx.callFunction("date_format", listOf(PhpLiteralCell(dt), PhpLiteralCell(PhpValue.PhpString.fromString("Y-m-d")))).toPhpString()).toBe("2025-03-02")

            val tsBefore = ctx.callFunction("date_timestamp_get", listOf(PhpLiteralCell(dt))).toPhpInt()
            ctx.callFunction("date_timestamp_set", listOf(PhpLiteralCell(dt), PhpLiteralCell(PhpValue.PhpInt(tsBefore + 60L))))
            expect(ctx.callFunction("date_timestamp_get", listOf(PhpLiteralCell(dt))).toPhpInt()).toBe(tsBefore + 60L)
            expect((ctx.callMethod(dt, "getTimezone") as PhpValue.PhpObject).let { ctx.callMethod(it, "getName").toPhpString() }).toBe("Europe/Berlin")
            expect(ctx.callMethod(dt, "getOffset").toPhpInt()).toBe(3600L)
            ctx.callMethod(dt, "setTimezone", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("+02:00"))))
            expect(ctx.callMethod(dt, "getOffset").toPhpInt()).toBe(7200L)

            val dtImm = ctx.callStaticMethod("DateTimeImmutable", "createFromMutable", listOf(PhpLiteralCell(dt))) as PhpValue.PhpObject
            val dtImm2 = ctx.callMethod(dtImm, "add", listOf(PhpLiteralCell(iv))) as PhpValue.PhpObject
            expect(dtImm2 !== dtImm).toBe(true)
            val diffIv = ctx.callFunction("date_diff", listOf(PhpLiteralCell(dtImm2), PhpLiteralCell(dtImm), PhpLiteralCell(PhpValue.PhpBool.FALSE))) as PhpValue.PhpObject
            expect(diffIv.readPropertyRaw("invert")?.toPhpInt()).toBe(1L)

            val parsedImm = ctx.callFunction("date_create_immutable_from_format", listOf(
                PhpLiteralCell(PhpValue.PhpString.fromString("d/m/Y H:i:s")),
                PhpLiteralCell(PhpValue.PhpString.fromString("04/07/2025 08:09:10"))
            )) as PhpValue.PhpObject
            expect(ctx.callMethod(parsedImm, "format", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Y-m-d H:i:s")))).toPhpString()).toBe("2025-07-04 08:09:10")
            expect(ctx.callFunction("date_create", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("invalid-xyz")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("date_create_immutable", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("invalid-xyz")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("date_create_from_format", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Y-m-d")), PhpLiteralCell(PhpValue.PhpString.fromString("2025-01-02")))) is PhpValue.PhpObject).toBe(true)
        }
    }

    describe("FileSystemStdlib and StreamsStdlib full coverage + security guards") {
        it("enforces NUL rejection, open_basedir containment + symlink escape rejection, and canonicalRealpath") {
            val rootDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_fs_"))
            val sandboxDir = KNodePath.join(rootDir, "sandbox")
            val outsideDir = KNodePath.join(rootDir, "outside")
            KNodeFs.mkdirSync(sandboxDir)
            KNodeFs.mkdirSync(outsideDir)
            val insideFile = KNodePath.join(sandboxDir, "ok.txt")
            val outsideFile = KNodePath.join(outsideDir, "secret.txt")
            KNodeFs.writeTextFileSync(insideFile, "safe")
            KNodeFs.writeTextFileSync(outsideFile, "top-secret")

            try {
                val ctx = PhpEngine().createContext(cwd = sandboxDir)
                ctx.ini.set("open_basedir", sandboxDir)

                // NUL byte rejection
                val nulThrown = try {
                    ctx.callFunction("file_get_contents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ok\u0000.txt"))))
                    false
                } catch (_: PhpValueError) { true }
                expect(nulThrown).toBe(true)

                // Allowed inside open_basedir & non-existent trailing segment via canonicalRealpath
                expect(ctx.callFunction("file_get_contents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(insideFile)))).toPhpString()).toBe("safe")
                val newSub = KNodePath.join(sandboxDir, "sub/newfile.txt")
                expect(FileSystemStdlib.canonicalRealpath(newSub).endsWith("newfile.txt")).toBe(true)
                expect(ctx.callFunction("mkdir", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("sub")), PhpLiteralCell(PhpValue.PhpInt.of(0x1FFL)), PhpLiteralCell(PhpValue.PhpBool.TRUE))).isTruthy()).toBe(true)
                expect(ctx.callFunction("touch", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("sub/newfile.txt")))).isTruthy()).toBe(true)

                // Rejected outside open_basedir
                expect(ctx.callFunction("file_get_contents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(outsideFile)))).isTruthy()).toBe(false)
                expect(ctx.callFunction("realpath", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(outsideFile)))).isTruthy()).toBe(false)

                // In-sandbox symlink allowed; escaping symlink blocked by open_basedir
                if (KNodeOs.platform() != "win32") {
                    val insideLink = KNodePath.join(sandboxDir, "inside-link.txt")
                    KNodeFs.symlinkSync(insideFile, insideLink, null)
                    expect(ctx.callFunction("is_link", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(insideLink)))).isTruthy()).toBe(true)
                    expect(ctx.callFunction("filetype", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(insideLink)))).toPhpString()).toBe("link")

                    val escapeLink = KNodePath.join(sandboxDir, "escape.txt")
                    KNodeFs.symlinkSync(outsideFile, escapeLink, null)
                    expect(ctx.callFunction("is_link", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(escapeLink)))).isTruthy()).toBe(false)
                    expect(ctx.callFunction("file_get_contents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(escapeLink)))).isTruthy()).toBe(false)
                }
            } finally {
                KNodeFs.rmSync(rootDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }

        it("covers remaining FileSystemStdlib functions (file, stat, pathinfo, copy/rename/unlink/rmdir, scandir, opendir/readdir, tempnam, chdir)") {
            val tmpRoot = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_fs2_"))
            var createdTmp: String? = null
            try {
                val ctx = PhpEngine().createContext(cwd = tmpRoot)
                ctx.phpInputBytes = "raw-input".encodeToByteArray()
                expect(ctx.callFunction("file_get_contents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("php://input")))).toPhpString()).toBe("raw-input")

                val f1 = KNodePath.join(tmpRoot, "lines.txt")
                ctx.callFunction("file_put_contents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("a\n"), PhpValue.PhpString.fromString("\n"), PhpValue.PhpString.fromString("b\n")))))
                val lines = ctx.callFunction("file", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)), PhpLiteralCell(PhpValue.PhpInt.of((FileSystemStdlib.FILE_IGNORE_NEW_LINES or FileSystemStdlib.FILE_SKIP_EMPTY_LINES).toLong())))) as PhpValue.PhpArray
                expect(lines.values().map { it.toPhpString() }).toEqual(listOf("a", "b"))
                expect(ctx.callFunction("file_get_contents", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)), PhpLiteralCell(PhpValue.PhpBool.FALSE), PhpLiteralCell(PhpValue.PhpNull), PhpLiteralCell(PhpValue.PhpInt.of(2)), PhpLiteralCell(PhpValue.PhpInt.of(2)))).toPhpString()).toBe("\nb")

                expect(ctx.callFunction("is_dir", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tmpRoot)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("is_readable", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("is_writable", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("is_writeable", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("filemtime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))).toPhpInt() > 0L).toBe(true)
                expect(ctx.callFunction("fileatime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))).toPhpInt() > 0L).toBe(true)
                expect(ctx.callFunction("filectime", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))).toPhpInt() > 0L).toBe(true)
                expect(ctx.callFunction("fileperms", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))).toPhpInt() > 0L).toBe(true)
                expect(ctx.callFunction("fileowner", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))).toPhpInt() >= 0L).toBe(true)
                expect(ctx.callFunction("filegroup", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))).toPhpInt() >= 0L).toBe(true)
                expect(ctx.callFunction("filetype", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))).toPhpString()).toBe("file")
                expect((ctx.callFunction("stat", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))) as PhpValue.PhpArray)["size"]?.toPhpInt()!! > 0L).toBe(true)
                expect((ctx.callFunction("lstat", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)))) as PhpValue.PhpArray)["size"]?.toPhpInt()!! > 0L).toBe(true)

                expect(ctx.callFunction("basename", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/a/b/foo.php")), PhpLiteralCell(PhpValue.PhpString.fromString(".php")))).toPhpString()).toBe("foo")
                expect(ctx.callFunction("dirname", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/a/b/c.php")), PhpLiteralCell(PhpValue.PhpInt.of(2)))).toPhpString()).toBe("/a")
                expect(ctx.callFunction("pathinfo", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("C:\\dir\\doc.txt")), PhpLiteralCell(PhpValue.PhpInt.of(FileSystemStdlib.PATHINFO_EXTENSION.toLong())))).toPhpString()).toBe("txt")
                expect((ctx.callFunction("pathinfo", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("/a/b.txt")))) as PhpValue.PhpArray)["filename"]?.toPhpString()).toBe("b")

                val fCopy = KNodePath.join(tmpRoot, "copy.txt")
                val fMoved = KNodePath.join(tmpRoot, "moved.txt")
                expect(ctx.callFunction("copy", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(f1)), PhpLiteralCell(PhpValue.PhpString.fromString(fCopy)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("rename", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(fCopy)), PhpLiteralCell(PhpValue.PhpString.fromString(fMoved)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("chmod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(fMoved)), PhpLiteralCell(PhpValue.PhpInt.of(0x1A4L)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("touch", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(fMoved)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("unlink", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(fMoved)))).isTruthy()).toBe(true)

                val subDir = KNodePath.join(tmpRoot, "subd")
                expect(ctx.callFunction("mkdir", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(subDir)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("chdir", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(subDir)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("getcwd").toPhpString().endsWith("subd")).toBe(true)
                expect(ctx.callFunction("chdir", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tmpRoot)))).isTruthy()).toBe(true)
                expect(ctx.callFunction("rmdir", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(subDir)))).isTruthy()).toBe(true)

                expect(ctx.callFunction("sys_get_temp_dir").toPhpString().isNotEmpty()).toBe(true)
                createdTmp = ctx.callFunction("tempnam", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tmpRoot)), PhpLiteralCell(PhpValue.PhpString.fromString("pre_")))).toPhpString()
                expect(KNodeFs.existsSync(createdTmp)).toBe(true)

                expect((ctx.callFunction("scandir", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tmpRoot)), PhpLiteralCell(PhpValue.PhpInt.of(FileSystemStdlib.SCANDIR_SORT_DESCENDING.toLong())))) as PhpValue.PhpArray).size >= 3).toBe(true)
                expect((ctx.callFunction("glob", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("no_match_*")), PhpLiteralCell(PhpValue.PhpInt.of(FileSystemStdlib.GLOB_NOCHECK.toLong())))) as PhpValue.PhpArray)[0]?.toPhpString()).toBe("no_match_*")
                expect((ctx.callFunction("glob", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$tmpRoot/[l]*")), PhpLiteralCell(PhpValue.PhpInt.of(FileSystemStdlib.GLOB_NOSORT.toLong())))) as PhpValue.PhpArray).size >= 1).toBe(true)

                val dirHandle = ctx.callFunction("opendir", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(tmpRoot))))
                expect(ctx.callFunction("readdir", listOf(PhpLiteralCell(dirHandle))).toPhpString()).toBe(".")
                ctx.callFunction("rewinddir", listOf(PhpLiteralCell(dirHandle)))
                expect(ctx.callFunction("readdir", listOf(PhpLiteralCell(dirHandle))).toPhpString()).toBe(".")
                ctx.callFunction("closedir", listOf(PhpLiteralCell(dirHandle)))
            } finally {
                createdTmp?.let { if (KNodeFs.existsSync(it)) KNodeFs.unlinkSync(it) }
                KNodeFs.rmSync(tmpRoot, KNodeFsRmOptions(recursive = true, force = true))
            }
        }

        it("covers StreamsStdlib stream_get_wrappers, context, php:// wrappers, file modes, fstat, ftruncate, fgetc, ftell, and meta_data") {
            val tmpDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_str_"))
            try {
                val ctx = PhpEngine().createContext(cwd = tmpDir)
                val wrappers = ctx.callFunction("stream_get_wrappers") as PhpValue.PhpArray
                expect(wrappers.values().map { it.toPhpString() }).toEqual(listOf("php", "file"))

                val sCtx = ctx.callFunction("stream_context_create", listOf(PhpLiteralCell(PhpValue.PhpArray.assocOf("http" to PhpValue.PhpArray.assocOf("method" to PhpValue.PhpString.fromString("GET"))))))
                expect((ctx.callFunction("stream_context_get_options", listOf(PhpLiteralCell(sCtx))) as PhpValue.PhpArray).containsKey(PhpValue.PhpArray.StrKey("http"))).toBe(true)
                expect((ctx.callFunction("stream_context_get_options") as PhpValue.PhpArray).size).toBe(0)

                val outStream = ctx.callFunction("fopen", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("php://output")), PhpLiteralCell(PhpValue.PhpString.fromString("w"))))
                ctx.callFunction("fputs", listOf(PhpLiteralCell(outStream), PhpLiteralCell(PhpValue.PhpString.fromString("out!"))))
                expect(ctx.outputText).toBe("out!")
                ctx.callFunction("fclose", listOf(PhpLiteralCell(outStream)))

                val errStream = ctx.callFunction("fopen", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("php://stderr")), PhpLiteralCell(PhpValue.PhpString.fromString("w"))))
                ctx.callFunction("fwrite", listOf(PhpLiteralCell(errStream), PhpLiteralCell(PhpValue.PhpString.fromString("e"))))
                ctx.callFunction("fclose", listOf(PhpLiteralCell(errStream)))

                val tempStream = ctx.callFunction("fopen", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("php://temp/maxmemory:256")), PhpLiteralCell(PhpValue.PhpString.fromString("r+"))))
                ctx.callFunction("fwrite", listOf(PhpLiteralCell(tempStream), PhpLiteralCell(PhpValue.PhpString.fromString("hello"))))
                expect(ctx.callFunction("ftell", listOf(PhpLiteralCell(tempStream))).toPhpInt()).toBe(5L)
                ctx.callFunction("fseek", listOf(PhpLiteralCell(tempStream), PhpLiteralCell(PhpValue.PhpInt.of(-2)), PhpLiteralCell(PhpValue.PhpInt.of(StreamsStdlib.SEEK_END.toLong()))))
                expect(ctx.callFunction("fgetc", listOf(PhpLiteralCell(tempStream))).toPhpString()).toBe("l")
                expect(ctx.callFunction("fflush", listOf(PhpLiteralCell(tempStream))).isTruthy()).toBe(true)
                expect((ctx.callFunction("fstat", listOf(PhpLiteralCell(tempStream))) as PhpValue.PhpArray)["size"]?.toPhpInt()).toBe(5L)
                expect(ctx.callFunction("stream_is_local", listOf(PhpLiteralCell(tempStream))).isTruthy()).toBe(true)
                expect((ctx.callFunction("stream_get_meta_data", listOf(PhpLiteralCell(tempStream))) as PhpValue.PhpArray)["wrapper_type"]?.toPhpString()).toBe("PHP")
                ctx.callFunction("fclose", listOf(PhpLiteralCell(tempStream)))

                val fPath = KNodePath.join(tmpDir, "data.bin")
                val fsWrite = ctx.callFunction("fopen", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(fPath)), PhpLiteralCell(PhpValue.PhpString.fromString("w+"))))
                ctx.callFunction("fwrite", listOf(PhpLiteralCell(fsWrite), PhpLiteralCell(PhpValue.PhpString.fromString("123456"))))
                expect(ctx.callFunction("ftruncate", listOf(PhpLiteralCell(fsWrite), PhpLiteralCell(PhpValue.PhpInt.of(3)))).isTruthy()).toBe(true)
                expect((ctx.callFunction("fstat", listOf(PhpLiteralCell(fsWrite))) as PhpValue.PhpArray)["size"]?.toPhpInt()).toBe(3L)
                expect(ctx.callFunction("stream_get_contents", listOf(PhpLiteralCell(fsWrite), PhpLiteralCell(PhpValue.PhpInt.of(2)), PhpLiteralCell(PhpValue.PhpInt.of(1)))).toPhpString()).toBe("23")
                ctx.callFunction("fclose", listOf(PhpLiteralCell(fsWrite)))

                expect(ctx.callFunction("fopen", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("php://bogus")), PhpLiteralCell(PhpValue.PhpString.fromString("r")))).isTruthy()).toBe(false)
                expect(ctx.callFunction("fopen", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(fPath)), PhpLiteralCell(PhpValue.PhpString.fromString("bad")))).isTruthy()).toBe(false)
            } finally {
                KNodeFs.rmSync(tmpDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }
    }

    describe("ReflectionStdlib, MathStdlib, CoreStdlib, NetworkingStdlib, FiberStdlib, EnumStdlib, and ExecStdlib") {
        it("covers ReflectionClass, ReflectionMethod, ReflectionProperty, ReflectionParameter, ReflectionFunction, ReflectionAttribute, and ReflectionEnum") {
            val engine = PhpEngine()
            val attrCls = PhpClassMeta(
                name = "App\\Tag",
                ownProperties = linkedMapOf("label" to PhpPropertyMeta("label", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY)),
                ownMethods = linkedMapOf("__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, args ->
                    self?.writePropertyRaw("label", args.firstOrNull()?.get() ?: PhpValue.PhpString.EMPTY)
                    PhpValue.PhpNull
                })
            )
            val iface = PhpInterfaceMeta(
                name = "App\\Runnable",
                constants = linkedMapOf("IFACE_C" to PhpConstantMeta("IFACE_C", PhpValue.PhpInt.of(1))),
                methods = linkedMapOf("run" to PhpMethodMeta("run", PhpVisibility.PUBLIC, isAbstract = true, declaringClassName = "App\\Runnable"))
            )
            val attrMeta = PhpAttributeMeta("App\\Tag", PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("v1")))
            val targetCls = PhpClassMeta(
                name = "App\\Worker",
                interfaces = listOf(iface),
                isFinal = true,
                isReadOnly = true,
                ownConstants = linkedMapOf("MAX" to PhpConstantMeta("MAX", PhpValue.PhpInt.of(10))),
                ownProperties = linkedMapOf(
                    "shared" to PhpPropertyMeta("shared", PhpVisibility.PUBLIC, isStatic = true, defaultValue = PhpValue.PhpInt.of(5), type = "int", declaringClassName = "App\\Worker"),
                    "id" to PhpPropertyMeta("id", PhpVisibility.PROTECTED, isReadOnly = true, defaultValue = PhpValue.PhpInt.of(1), type = "?int", hasDefault = true, attributes = listOf(attrMeta), declaringClassName = "App\\Worker")
                ),
                ownMethods = linkedMapOf(
                    "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC, declaringClassName = "App\\Worker") { _, self, args ->
                        self?.writePropertyRaw("id", args.firstOrNull()?.get() ?: PhpValue.PhpInt.of(1))
                        PhpValue.PhpNull
                    },
                    "run" to PhpMethodMeta(
                        name = "run",
                        visibility = PhpVisibility.PUBLIC,
                        isFinal = true,
                        returnType = "?string",
                        parameters = listOf(
                            PhpParameterMeta("name", 0, type = "string", allowsNull = false, attributes = listOf(attrMeta)),
                            PhpParameterMeta("opt", 1, isOptional = true, hasDefault = true, defaultValue = PhpValue.PhpInt.of(9), byRef = true, isVariadic = false)
                        ),
                        attributes = listOf(attrMeta),
                        declaringClassName = "App\\Worker"
                    ) { _, _, args ->
                        PhpValue.PhpString.fromString("ran:${args[0].get().toPhpString()}")
                    }
                ),
                attributes = listOf(attrMeta)
            )
            val enumMeta = PhpEnumMeta("App\\Mode", backingType = "int").apply {
                addCase("FAST", PhpValue.PhpInt.of(1))
            }
            engine.registerInterface(iface)
            engine.registerClasses(listOf(attrCls, targetCls))
            engine.registerEnum(enumMeta)

            val ctx = engine.createContext()
            val modNames = ctx.callStaticMethod("Reflection", "getModifierNames", listOf(PhpLiteralCell(PhpValue.PhpInt.of((ReflectionStdlib.IS_PUBLIC or ReflectionStdlib.IS_FINAL or ReflectionStdlib.IS_READONLY).toLong())))) as PhpValue.PhpArray
            expect(modNames.values().map { it.toPhpString() }.contains("readonly")).toBe(true)

            val rc = ctx.createObject("ReflectionClass", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\Worker"))))
            expect(ctx.callMethod(rc, "inNamespace").isTruthy()).toBe(true)
            expect(ctx.callMethod(rc, "getParentClass")).toBe(PhpValue.PhpBool.FALSE)
            expect((ctx.callMethod(rc, "getInterfaces") as PhpValue.PhpArray).size).toBe(1)
            expect((ctx.callMethod(rc, "getInterfaceNames") as PhpValue.PhpArray)[0]?.toPhpString()).toBe("App\\Runnable")
            expect(ctx.callMethod(rc, "implementsInterface", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\Runnable")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(rc, "isFinal").isTruthy()).toBe(true)
            expect(ctx.callMethod(rc, "isReadOnly").isTruthy()).toBe(true)
            expect(ctx.callMethod(rc, "isInstantiable").isTruthy()).toBe(true)
            expect(ctx.callMethod(rc, "hasMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("run")))).isTruthy()).toBe(true)
            expect((ctx.callMethod(rc, "getMethods") as PhpValue.PhpArray).size).toBe(2)
            expect(ctx.callMethod(rc, "hasProperty", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("id")))).isTruthy()).toBe(true)
            expect((ctx.callMethod(rc, "getProperties") as PhpValue.PhpArray).size).toBe(2)
            expect(ctx.callMethod(rc, "hasConstant", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("MAX")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(rc, "getConstant", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("MAX")))).toPhpInt()).toBe(10L)
            expect((ctx.callMethod(rc, "getConstants") as PhpValue.PhpArray)["MAX"]?.toPhpInt()).toBe(10L)

            val attrs = ctx.callMethod(rc, "getAttributes") as PhpValue.PhpArray
            val attrInst = ctx.callMethod(attrs[0]!!, "newInstance") as PhpValue.PhpObject
            expect(attrInst.readPropertyRaw("label")?.toPhpString()).toBe("v1")
            expect(ctx.callMethod(attrs[0]!!, "getName").toPhpString()).toBe("App\\Tag")
            expect((ctx.callMethod(attrs[0]!!, "getArguments") as PhpValue.PhpArray)[0]?.toPhpString()).toBe("v1")

            val w1 = ctx.callMethod(rc, "newInstanceArgs", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(77))))) as PhpValue.PhpObject
            expect(w1.readPropertyRaw("id")?.toPhpInt()).toBe(77L)
            val w2 = ctx.callMethod(rc, "newInstanceWithoutConstructor") as PhpValue.PhpObject
            expect(w2.readPropertyRaw("id")?.toPhpInt()).toBe(1L)

            // ReflectionProperty (instance + static)
            val rp = ctx.callMethod(rc, "getProperty", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("id"))))
            expect(ctx.callMethod(rp, "isProtected").isTruthy()).toBe(true)
            expect(ctx.callMethod(rp, "isReadOnly").isTruthy()).toBe(true)
            expect(ctx.callMethod(rp, "hasType").isTruthy()).toBe(true)
            val rpType = ctx.callMethod(rp, "getType")
            expect(ctx.callMethod(rpType, "getName").toPhpString()).toBe("int")
            expect(ctx.callMethod(rpType, "allowsNull").isTruthy()).toBe(true)
            expect(ctx.callMethod(rpType, "isBuiltin").isTruthy()).toBe(true)
            expect(rpType.toPhpString(ctx)).toBe("?int")
            expect(ctx.callMethod(rp, "hasDefaultValue").isTruthy()).toBe(true)
            expect(ctx.callMethod(rp, "getDefaultValue").toPhpInt()).toBe(1L)
            ctx.callMethod(rp, "setAccessible", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE)))
            ctx.callMethod(rp, "setValue", listOf(PhpLiteralCell(w1), PhpLiteralCell(PhpValue.PhpInt.of(88))))
            expect(ctx.callMethod(rp, "getValue", listOf(PhpLiteralCell(w1))).toPhpInt()).toBe(88L)

            val rStatProp = ctx.createObject("ReflectionProperty", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\Worker")), PhpLiteralCell(PhpValue.PhpString.fromString("shared"))))
            ctx.callMethod(rStatProp, "setValue", listOf(PhpLiteralCell(PhpValue.PhpInt.of(55))))
            expect(ctx.callMethod(rStatProp, "getValue").toPhpInt()).toBe(55L)

            // ReflectionMethod + ReflectionParameter
            val rm = ctx.createObject("ReflectionMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\Worker::run"))))
            expect(ctx.callMethod(rm, "isFinal").isTruthy()).toBe(true)
            expect(ctx.callMethod(rm, "isConstructor").isTruthy()).toBe(false)
            expect(ctx.callMethod(rm, "getNumberOfParameters").toPhpInt()).toBe(2L)
            expect(ctx.callMethod(rm, "getNumberOfRequiredParameters").toPhpInt()).toBe(1L)
            expect(ctx.callMethod(rm, "hasReturnType").isTruthy()).toBe(true)
            expect(ctx.callMethod(ctx.callMethod(rm, "getReturnType"), "getName").toPhpString()).toBe("string")
            expect(ctx.callMethod(rm, "invokeArgs", listOf(PhpLiteralCell(w1), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("go"))))).toPhpString()).toBe("ran:go")
            val rParams = ctx.callMethod(rm, "getParameters") as PhpValue.PhpArray
            expect(ctx.callMethod(rParams[1]!!, "isOptional").isTruthy()).toBe(true)
            expect(ctx.callMethod(rParams[1]!!, "isDefaultValueAvailable").isTruthy()).toBe(true)
            expect(ctx.callMethod(rParams[1]!!, "getDefaultValue").toPhpInt()).toBe(9L)
            expect(ctx.callMethod(rParams[1]!!, "isPassedByReference").isTruthy()).toBe(true)

            // ReflectionFunction
            val closure = PhpValue.PhpClosure(
                name = "App\\myFn",
                parameters = listOf(PhpParameterMeta("x", 0, type = "int")),
                returnType = "int"
            ) { _, args -> PhpValue.PhpInt.of(args[0].get().toPhpInt() + 1L) }
            val rf = ctx.createObject("ReflectionFunction", listOf(PhpLiteralCell(closure)))
            expect(ctx.callMethod(rf, "isClosure").isTruthy()).toBe(true)
            expect(ctx.callMethod(rf, "getShortName").toPhpString()).toBe("myFn")
            expect(ctx.callMethod(rf, "getNamespaceName").toPhpString()).toBe("App")
            expect(ctx.callMethod(rf, "invoke", listOf(PhpLiteralCell(PhpValue.PhpInt.of(10)))).toPhpInt()).toBe(11L)
            expect(ctx.callMethod(rf, "invokeArgs", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(20))))).toPhpInt()).toBe(21L)

            // ReflectionEnum + ReflectionEnumBackedCase
            val re = ctx.createObject("ReflectionEnum", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\Mode"))))
            expect(ctx.callMethod(re, "hasCase", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("FAST")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(ctx.callMethod(re, "getBackingType"), "getName").toPhpString()).toBe("int")
            val rCase = ctx.callMethod(re, "getCase", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("FAST"))))
            expect(ctx.callMethod(rCase, "getBackingValue").toPhpInt()).toBe(1L)
            expect(ctx.callMethod(rCase, "getName").toPhpString()).toBe("FAST")
            expect((ctx.callMethod(re, "getCases") as PhpValue.PhpArray).size).toBe(1)
            val rUnit = ctx.createObject("ReflectionEnumUnitCase", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\Mode")), PhpLiteralCell(PhpValue.PhpString.fromString("FAST"))))
            expect(ctx.callMethod(ctx.callMethod(rUnit, "getEnum"), "getName").toPhpString()).toBe("App\\Mode")
        }

        it("covers MathStdlib, CoreStdlib, NetworkingStdlib, FiberStdlib, EnumStdlib, and ExecStdlib") {
            val engine = PhpEngine()
            val ctx = engine.createContext(hasServerResponseHandler = true)

            // MathStdlib
            expect(ctx.callFunction("abs", listOf(PhpLiteralCell(PhpValue.PhpInt.of(Long.MIN_VALUE)))) is PhpValue.PhpFloat).toBe(true)
            expect(ctx.callFunction("abs", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("-3.5")))).toPhpFloat()).toBe(3.5)
            expect(ctx.callFunction("floor", listOf(PhpLiteralCell(PhpValue.PhpFloat(2.9)))).toPhpFloat()).toBe(2.0)
            expect(ctx.callFunction("ceil", listOf(PhpLiteralCell(PhpValue.PhpFloat(2.1)))).toPhpFloat()).toBe(3.0)
            expect(ctx.callFunction("round", listOf(PhpLiteralCell(PhpValue.PhpFloat(2.5)), PhpLiteralCell(PhpValue.PhpInt.ZERO), PhpLiteralCell(PhpValue.PhpInt.of(MathStdlib.PHP_ROUND_HALF_DOWN.toLong())))).toPhpFloat()).toBe(2.0)
            expect(ctx.callFunction("round", listOf(PhpLiteralCell(PhpValue.PhpFloat(3.5)), PhpLiteralCell(PhpValue.PhpInt.ZERO), PhpLiteralCell(PhpValue.PhpInt.of(MathStdlib.PHP_ROUND_HALF_EVEN.toLong())))).toPhpFloat()).toBe(4.0)
            expect(ctx.callFunction("round", listOf(PhpLiteralCell(PhpValue.PhpFloat(2.5)), PhpLiteralCell(PhpValue.PhpInt.ZERO), PhpLiteralCell(PhpValue.PhpInt.of(MathStdlib.PHP_ROUND_HALF_ODD.toLong())))).toPhpFloat()).toBe(3.0)
            expect(ctx.callFunction("min", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(3), PhpValue.PhpInt.of(1))))).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("max", listOf(PhpLiteralCell(PhpValue.PhpInt.of(3)), PhpLiteralCell(PhpValue.PhpInt.of(9)))).toPhpInt()).toBe(9L)
            expect(ctx.callFunction("pow", listOf(PhpLiteralCell(PhpValue.PhpInt.of(2)), PhpLiteralCell(PhpValue.PhpInt.of(5)))).toPhpInt()).toBe(32L)
            expect(ctx.callFunction("sqrt", listOf(PhpLiteralCell(PhpValue.PhpInt.of(9)))).toPhpFloat()).toBe(3.0)
            expect(ctx.callFunction("exp", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(1.0)
            expect(ctx.callFunction("expm1", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("log", listOf(PhpLiteralCell(PhpValue.PhpInt.of(100)), PhpLiteralCell(PhpValue.PhpInt.of(10)))).toPhpFloat()).toBe(2.0)
            expect(ctx.callFunction("log10", listOf(PhpLiteralCell(PhpValue.PhpInt.of(100)))).toPhpFloat()).toBe(2.0)
            expect(ctx.callFunction("log1p", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("hypot", listOf(PhpLiteralCell(PhpValue.PhpInt.of(3)), PhpLiteralCell(PhpValue.PhpInt.of(4)))).toPhpFloat()).toBe(5.0)
            expect(ctx.callFunction("cos", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(1.0)
            expect(ctx.callFunction("sin", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("tan", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("asin", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("acos", listOf(PhpLiteralCell(PhpValue.PhpInt.ONE))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("atan", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("atan2", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO), PhpLiteralCell(PhpValue.PhpInt.ONE))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("sinh", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("cosh", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(1.0)
            expect(ctx.callFunction("tanh", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("deg2rad", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("rad2deg", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO))).toPhpFloat()).toBe(0.0)
            expect(ctx.callFunction("pi").toPhpFloat() > 3.14).toBe(true)
            expect(ctx.callFunction("rand", listOf(PhpLiteralCell(PhpValue.PhpInt.of(5)), PhpLiteralCell(PhpValue.PhpInt.of(5)))).toPhpInt()).toBe(5L)
            expect(ctx.callFunction("mt_rand", listOf(PhpLiteralCell(PhpValue.PhpInt.of(1)), PhpLiteralCell(PhpValue.PhpInt.of(10)))).toPhpInt() in 1L..10L).toBe(true)
            expect(ctx.callFunction("getrandmax").toPhpInt()).toBe(MathStdlib.MT_RAND_MAX)
            expect(ctx.callFunction("mt_getrandmax").toPhpInt()).toBe(MathStdlib.MT_RAND_MAX)
            expect(ctx.callFunction("random_int", listOf(PhpLiteralCell(PhpValue.PhpInt.ZERO), PhpLiteralCell(PhpValue.PhpInt.of(1L shl 40)))).toPhpInt() >= 0L).toBe(true)
            expect((ctx.callFunction("random_bytes", listOf(PhpLiteralCell(PhpValue.PhpInt.of(8)))) as PhpValue.PhpString).byteLength).toBe(8)
            expect(ctx.callFunction("base_convert", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ff")), PhpLiteralCell(PhpValue.PhpInt.of(16)), PhpLiteralCell(PhpValue.PhpInt.of(10)))).toPhpString()).toBe("255")
            expect(ctx.callFunction("decbin", listOf(PhpLiteralCell(PhpValue.PhpInt.of(5)))).toPhpString()).toBe("101")
            expect(ctx.callFunction("bindec", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("101")))).toPhpInt()).toBe(5L)
            expect(ctx.callFunction("dechex", listOf(PhpLiteralCell(PhpValue.PhpInt.of(255)))).toPhpString()).toBe("ff")
            expect(ctx.callFunction("hexdec", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("ff")))).toPhpInt()).toBe(255L)
            expect(ctx.callFunction("decoct", listOf(PhpLiteralCell(PhpValue.PhpInt.of(8)))).toPhpString()).toBe("10")
            expect(ctx.callFunction("octdec", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("10")))).toPhpInt()).toBe(8L)
            expect(ctx.callFunction("is_nan", listOf(PhpLiteralCell(PhpValue.PhpFloat(Double.NaN)))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_finite", listOf(PhpLiteralCell(PhpValue.PhpFloat(1.0)))).isTruthy()).toBe(true)
            expect(ctx.callFunction("is_infinite", listOf(PhpLiteralCell(PhpValue.PhpFloat(Double.POSITIVE_INFINITY)))).isTruthy()).toBe(true)
            expect(ctx.callFunction("intdiv", listOf(PhpLiteralCell(PhpValue.PhpInt.of(7)), PhpLiteralCell(PhpValue.PhpInt.of(2)))).toPhpInt()).toBe(3L)
            expect(ctx.callFunction("fmod", listOf(PhpLiteralCell(PhpValue.PhpFloat(5.5)), PhpLiteralCell(PhpValue.PhpFloat(2.0)))).toPhpFloat()).toBe(1.5)
            expect(ctx.callFunction("fdiv", listOf(PhpLiteralCell(PhpValue.PhpFloat(5.0)), PhpLiteralCell(PhpValue.PhpFloat(2.0)))).toPhpFloat()).toBe(2.5)

            // CoreStdlib
            expect(ctx.callFunction("call_user_func", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("strlen")), PhpLiteralCell(PhpValue.PhpString.fromString("abc")))).toPhpInt()).toBe(3L)
            expect(ctx.callFunction("call_user_func_array", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("strlen")), PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("abcd"))))).toPhpInt()).toBe(4L)
            expect(ctx.callFunction("define", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("CORE_C")), PhpLiteralCell(PhpValue.PhpInt.of(1)))).isTruthy()).toBe(true)
            expect(ctx.callFunction("defined", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("CORE_C")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("constant", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("CORE_C")))).toPhpInt()).toBe(1L)
            expect(ctx.callFunction("extension_loaded", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("core")))).isTruthy()).toBe(true)
            expect((ctx.callFunction("get_loaded_extensions") as PhpValue.PhpArray).size >= 5).toBe(true)
            expect(ctx.callFunction("phpversion").toPhpString()).toBe(PhpEngine.VERSION)
            expect(ctx.callFunction("function_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("strlen")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("class_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("stdClass")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("interface_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("Throwable")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("trait_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("MissingTrait")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("class_alias", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("stdClass")), PhpLiteralCell(PhpValue.PhpString.fromString("StdAlias")))).isTruthy()).toBe(true)
            expect((ctx.callFunction("get_defined_functions") as PhpValue.PhpArray).containsKey(PhpValue.PhpArray.StrKey("internal"))).toBe(true)
            expect((ctx.callFunction("get_declared_classes") as PhpValue.PhpArray).size > 0).toBe(true)
            expect((ctx.callFunction("get_declared_interfaces") as PhpValue.PhpArray).size > 0).toBe(true)
            expect((ctx.callFunction("get_declared_traits") as PhpValue.PhpArray).size >= 0).toBe(true)
            expect((ctx.callFunction("get_defined_constants", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpArray).containsKey(PhpValue.PhpArray.StrKey("Core"))).toBe(true)
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("127.0.0.1")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_IP.toLong())), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_FLAG_IPV4.toLong())))).toPhpString()).toBe("127.0.0.1")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("2001:db8::1")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_IP.toLong())), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_FLAG_IPV6.toLong())))).toPhpString()).toBe("2001:db8::1")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("https://example.com")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_URL.toLong())))).toPhpString()).toBe("https://example.com")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("true")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_BOOLEAN.toLong())))).isTruthy()).toBe(true)
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("<b>x</b>")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_SANITIZE_SPECIAL_CHARS.toLong())))).toPhpString()).toBe("&#60;b&#62;x&#60;/b&#62;")
            expect((ctx.callFunction("ini_get_all") as PhpValue.PhpArray).containsKey(PhpValue.PhpArray.StrKey("memory_limit"))).toBe(true)
            expect(ctx.callFunction("assert", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE))).isTruthy()).toBe(true)
            expect(ctx.callFunction("error_log", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("logged")))).isTruthy()).toBe(true)
            ctx.callFunction("debug_print_backtrace")

            // NetworkingStdlib
            expect(ctx.callFunction("gethostname").toPhpString().isNotEmpty()).toBe(true)
            expect(ctx.callFunction("gethostbyname", listOf(PhpLiteralCell(PhpValue.PhpString.EMPTY))).toPhpString()).toBe("")
            expect(ctx.callFunction("gethostbyname", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("nonexistent.invalid")))).toPhpString()).toBe("nonexistent.invalid")
            expect(ctx.callFunction("gethostbyaddr", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("not-an-ip")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("parse_url", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("http://[::1]:8080/p")), PhpLiteralCell(PhpValue.PhpInt.of(NetworkingStdlib.PHP_URL_PORT.toLong())))).toPhpInt()).toBe(8080L)
            expect(ctx.callFunction("urlencode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a b")))).toPhpString()).toBe("a+b")
            expect(ctx.callFunction("rawurlencode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a b~")))).toPhpString()).toBe("a%20b~")
            expect(ctx.callFunction("urldecode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a+b%20c")))).toPhpString()).toBe("a b c")
            expect(ctx.callFunction("rawurldecode", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a+b%20c")))).toPhpString()).toBe("a+b c")
            expect(ctx.callFunction("http_build_query", listOf(
                PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("v"))),
                PhpLiteralCell(PhpValue.PhpString.fromString("p_")),
                PhpLiteralCell(PhpValue.PhpString.fromString("&")),
                PhpLiteralCell(PhpValue.PhpInt.of(NetworkingStdlib.PHP_QUERY_RFC3986.toLong()))
            )).toPhpString()).toBe("p_0=v")

            ctx.callFunction("header", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("HTTP/1.1 201 Created"))))
            expect(ctx.callFunction("http_response_code").toPhpInt()).toBe(201L)
            ctx.callFunction("header_remove", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("X-None"))))
            expect((ctx.callFunction("headers_list") as PhpValue.PhpArray).size).toBe(0)
            val sentFile = PhpVariableCell()
            val sentLine = PhpVariableCell()
            expect(ctx.callFunction("headers_sent", listOf(sentFile, sentLine)).isTruthy()).toBe(false)
            ctx.callFunction("setrawcookie", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("rc")), PhpLiteralCell(PhpValue.PhpString.fromString("123"))))

            // FiberStdlib PHP class methods including throw() and getCurrent()
            val fObj = ctx.createObject("Fiber", listOf(PhpLiteralCell(PhpValue.PhpClosure { _, _ ->
                expect(ctx.callStaticMethod("Fiber", "getCurrent") !== PhpValue.PhpNull).toBe(true)
                PhpValue.PhpInt.of(99)
            })))
            expect(ctx.callMethod(fObj, "isStarted").isTruthy()).toBe(false)
            expect(ctx.callMethod(fObj, "isRunning").isTruthy()).toBe(false)
            expect(ctx.callMethod(fObj, "isSuspended").isTruthy()).toBe(false)
            ctx.callMethod(fObj, "start")
            expect(ctx.callMethod(fObj, "isTerminated").isTruthy()).toBe(true)
            expect(ctx.callMethod(fObj, "getReturn").toPhpInt()).toBe(99L)

            val suspFiber = PhpValue.PhpFiber(ctx) { _ ->
                try {
                    FiberStdlib.suspend(ctx, PhpValue.PhpString.fromString("wait"))
                } catch (e: Throwable) {
                    PhpValue.PhpString.fromString("caught:${e.message}")
                }
            }
            val suspWrapper = PhpValue.PhpObject(ctx.resolveClass("Fiber"), ctx, suspFiber)
            expect(ctx.callMethod(suspWrapper, "start").toPhpString()).toBe("wait")
            val phpEx = ctx.createObject("Exception", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("abort"))))
            expect(ctx.callMethod(suspWrapper, "throw", listOf(PhpLiteralCell(phpEx))).toPhpNullOrString()).toBe(null)
            expect(ctx.callMethod(suspWrapper, "getReturn").toPhpString()).toBe("caught:abort")

            // EnumStdlib + ExecStdlib quoting
            val em = PhpEnumMeta("App\\Dir", backingType = "string").apply { addCase("UP", PhpValue.PhpString.fromString("up")) }
            expect(EnumStdlib.from(em, PhpValue.PhpString.fromString("up")).caseName).toBe("UP")
            expect(EnumStdlib.tryFrom(em, PhpValue.PhpString.fromString("nope"))).toBeNull()
            expect(EnumStdlib.cases(em).size).toBe(1)

            expect(ctx.callFunction("escapeshellarg", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a'b")))).toPhpString().isNotEmpty()).toBe(true)
            expect(ctx.callFunction("escapeshellcmd", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("echo a;b")))).toPhpString()).toBe("echo a\\;b")
        }

        it("covers remaining ReflectionStdlib branches for ReflectionClass, Interface, Enum, Method, Property, Parameter, Function, and Attribute") {
            val engine = PhpEngine()
            val attrCls = PhpClassMeta(
                name = "App\\RAttr",
                ownProperties = mapOf("tag" to PhpPropertyMeta("tag", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpString.EMPTY)),
                ownMethods = mapOf(
                    "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, args ->
                        self?.writePropertyRaw("tag", args.getOrNull(0)?.get() ?: PhpValue.PhpString.EMPTY)
                        PhpValue.PhpNull
                    }
                )
            )
            val parentIface = PhpInterfaceMeta(
                name = "App\\BaseIface",
                constants = mapOf("IC" to PhpConstantMeta("IC", PhpValue.PhpInt.of(7))),
                methods = mapOf("baseMethod" to PhpMethodMeta("baseMethod", PhpVisibility.PUBLIC, isAbstract = true))
            )
            val subIface = PhpInterfaceMeta(
                name = "App\\SubIface",
                parentInterfaces = listOf(parentIface),
                attributes = listOf(PhpAttributeMeta("App\\RAttr", PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("iface")))),
                constants = mapOf("SC" to PhpConstantMeta("SC", PhpValue.PhpInt.of(8))),
                methods = mapOf(
                    "subMethod" to PhpMethodMeta(
                        "subMethod",
                        PhpVisibility.PUBLIC,
                        isAbstract = true,
                        parameters = listOf(PhpParameterMeta("p", 0, type = "int"))
                    )
                )
            )
            val parentCls = PhpClassMeta(
                name = "App\\ParentRefCls",
                ownProperties = mapOf("pubProp" to PhpPropertyMeta("pubProp", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt.of(10)))
            )
            val childCls = PhpClassMeta(
                name = "App\\ChildRefCls",
                parentClass = parentCls,
                interfaces = listOf(subIface),
                ownConstants = mapOf("CC" to PhpConstantMeta("CC", PhpValue.PhpInt.of(99))),
                ownProperties = mapOf(
                    "privProp" to PhpPropertyMeta(
                        "privProp",
                        PhpVisibility.PRIVATE,
                        defaultValue = PhpValue.PhpInt.of(2),
                        attributes = listOf(PhpAttributeMeta("App\\RAttr"))
                    )
                ),
                ownMethods = mapOf(
                    "__construct" to PhpMethodMeta("__construct", PhpVisibility.PUBLIC) { _, self, args ->
                        self?.writePropertyRaw("pubProp", args.getOrNull(0)?.get() ?: PhpValue.PhpInt.of(10))
                        PhpValue.PhpNull
                    },
                    "__destruct" to PhpMethodMeta("__destruct", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpNull },
                    "statFn" to PhpMethodMeta(
                        "statFn",
                        PhpVisibility.PROTECTED,
                        isStatic = true,
                        parameters = listOf(
                            PhpParameterMeta("a", 0, type = "string", allowsNull = true, attributes = listOf(PhpAttributeMeta("App\\RAttr"))),
                            PhpParameterMeta("rest", 1, isVariadic = true, isOptional = true)
                        ),
                        attributes = listOf(PhpAttributeMeta("App\\RAttr"))
                    ) { _, _, args -> args[0].get() },
                    "privFn" to PhpMethodMeta("privFn", PhpVisibility.PRIVATE) { _, _, _ -> PhpValue.PhpNull }
                )
            )
            val enumMeta = PhpEnumMeta(
                name = "App\\RefEnum",
                backingType = "string",
                interfaces = listOf(parentIface),
                attributes = listOf(PhpAttributeMeta("App\\RAttr", PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("enum"))))
            ).apply {
                addCase("ALPHA", PhpValue.PhpString.fromString("alpha"))
                constants["EC"] = PhpConstantMeta("EC", PhpValue.PhpInt.of(5))
                methods["label"] = PhpMethodMeta(
                    "label",
                    PhpVisibility.PUBLIC,
                    parameters = listOf(PhpParameterMeta("prefix", 0, type = "string"))
                ) { _, _, args -> args[0].get() }
            }
            val regFn = PhpFunction(
                name = "App\\myRegFn",
                parameters = listOf(PhpParameterMeta("x", 0, type = "int"), PhpParameterMeta("y", 1, hasDefault = true, defaultValue = PhpValue.PhpInt.of(4))),
                returnType = "int",
                attributes = listOf(PhpAttributeMeta("App\\RAttr"))
            ) { _, args ->
                PhpValue.PhpInt.of(args[0].get().toPhpInt() + (args.getOrNull(1)?.get()?.toPhpInt() ?: 4L))
            }

            engine.registerInterface(parentIface)
            engine.registerInterface(subIface)
            engine.registerClasses(listOf(attrCls, parentCls, childCls))
            engine.registerEnum(enumMeta)
            engine.registerFunction(regFn)
            val ctx = engine.createContext()

            // ReflectionClass on Child, Interface, Enum, and error cases
            expect(try { ctx.createObject("ReflectionClass", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\NoClass")))); false } catch (_: PhpException) { true }).toBe(true)
            val rcChild = ctx.createObject("ReflectionClass", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\ChildRefCls"))))
            expect(ctx.callMethod(ctx.callMethod(rcChild, "getParentClass"), "getName").toPhpString()).toBe("App\\ParentRefCls")
            expect(ctx.callMethod(rcChild, "isSubclassOf", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\ParentRefCls")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(rcChild, "newInstance", listOf(PhpLiteralCell(PhpValue.PhpInt.of(33)))).let { (it as PhpValue.PhpObject).readPropertyRaw("pubProp")?.toPhpInt() }).toBe(33L)
            expect(try { ctx.callMethod(rcChild, "getMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("missing")))); false } catch (_: PhpException) { true }).toBe(true)
            expect(try { ctx.callMethod(rcChild, "getProperty", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("missing")))); false } catch (_: PhpException) { true }).toBe(true)

            val rcIface = ctx.createObject("ReflectionClass", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\SubIface"))))
            expect(ctx.callMethod(rcIface, "isInterface").isTruthy()).toBe(true)
            expect(ctx.callMethod(rcIface, "isAbstract").isTruthy()).toBe(true)
            expect((ctx.callMethod(rcIface, "getInterfaces") as PhpValue.PhpArray).size).toBe(1)
            expect((ctx.callMethod(rcIface, "getInterfaceNames") as PhpValue.PhpArray)[0]?.toPhpString()).toBe("App\\BaseIface")
            expect(ctx.callMethod(rcIface, "implementsInterface", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\BaseIface")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(rcIface, "isSubclassOf", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\BaseIface")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(rcIface, "hasMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("subMethod")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(ctx.callMethod(rcIface, "getMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("subMethod")))), "isAbstract").isTruthy()).toBe(true)
            expect((ctx.callMethod(rcIface, "getMethods") as PhpValue.PhpArray).size >= 1).toBe(true)
            expect(ctx.callMethod(rcIface, "hasConstant", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SC")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(rcIface, "getConstant", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("SC")))).toPhpInt()).toBe(8L)
            expect((ctx.callMethod(rcIface, "getConstants") as PhpValue.PhpArray)["SC"]?.toPhpInt()).toBe(8L)
            expect((ctx.callMethod(rcIface, "getAttributes", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\RAttr")))) as PhpValue.PhpArray).size).toBe(1)
            expect((ctx.callMethod(rcIface, "getAttributes", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\Other")))) as PhpValue.PhpArray).size).toBe(0)
            expect(try { ctx.callMethod(rcIface, "getProperty", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("x")))); false } catch (_: PhpException) { true }).toBe(true)
            expect(try { ctx.callMethod(rcIface, "newInstance"); false } catch (_: PhpException) { true }).toBe(true)
            expect(try { ctx.callMethod(rcIface, "newInstanceArgs"); false } catch (_: PhpException) { true }).toBe(true)
            expect(try { ctx.callMethod(rcIface, "newInstanceWithoutConstructor"); false } catch (_: PhpException) { true }).toBe(true)

            val rcEnum = ctx.createObject("ReflectionClass", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\RefEnum"))))
            expect(ctx.callMethod(rcEnum, "isEnum").isTruthy()).toBe(true)
            expect((ctx.callMethod(rcEnum, "getInterfaces") as PhpValue.PhpArray).size).toBe(1)
            expect((ctx.callMethod(rcEnum, "getInterfaceNames") as PhpValue.PhpArray).size).toBe(1)
            expect(ctx.callMethod(rcEnum, "implementsInterface", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\BaseIface")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(rcEnum, "isSubclassOf", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\BaseIface")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(rcEnum, "hasMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("label")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(ctx.callMethod(rcEnum, "getMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("label")))), "getName").toPhpString()).toBe("label")
            expect((ctx.callMethod(rcEnum, "getMethods") as PhpValue.PhpArray).size >= 1).toBe(true)
            expect(ctx.callMethod(rcEnum, "hasConstant", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("EC")))).isTruthy()).toBe(true)
            expect(ctx.callMethod(rcEnum, "getConstant", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("EC")))).toPhpInt()).toBe(5L)
            expect((ctx.callMethod(rcEnum, "getConstants") as PhpValue.PhpArray)["EC"]?.toPhpInt()).toBe(5L)
            expect((ctx.callMethod(rcEnum, "getAttributes") as PhpValue.PhpArray).size).toBe(1)

            // Uninitialized ReflectionAttribute throws on newInstance
            val uninitAttr = PhpValue.PhpObject(ctx.resolveClass("ReflectionAttribute"), ctx)
            expect(try { ctx.callMethod(uninitAttr, "newInstance"); false } catch (_: PhpException) { true }).toBe(true)

            // ReflectionProperty remaining methods + error paths
            val rpPriv = ctx.callMethod(rcChild, "getProperty", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("privProp"))))
            expect(ctx.callMethod(rpPriv, "getName").toPhpString()).toBe("privProp")
            expect(ctx.callMethod(ctx.callMethod(rpPriv, "getDeclaringClass"), "getName").toPhpString()).toBe("App\\ChildRefCls")
            expect(ctx.callMethod(rpPriv, "isPublic").isTruthy()).toBe(false)
            expect(ctx.callMethod(rpPriv, "isPrivate").isTruthy()).toBe(true)
            expect(ctx.callMethod(rpPriv, "isStatic").isTruthy()).toBe(false)
            expect((ctx.callMethod(rpPriv, "getAttributes") as PhpValue.PhpArray).size).toBe(1)
            expect(try { ctx.createObject("ReflectionProperty", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\SubIface")), PhpLiteralCell(PhpValue.PhpString.fromString("x")))); false } catch (_: PhpException) { true }).toBe(true)
            expect(try { ctx.createObject("ReflectionProperty", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\ChildRefCls")), PhpLiteralCell(PhpValue.PhpString.fromString("nope")))); false } catch (_: PhpException) { true }).toBe(true)

            // ReflectionMethod 2-arg ctor, interface/enum ctors, visibility/destructor/static invoke
            val rmStat = ctx.createObject("ReflectionMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\ChildRefCls")), PhpLiteralCell(PhpValue.PhpString.fromString("statFn"))))
            expect(ctx.callMethod(rmStat, "getName").toPhpString()).toBe("statFn")
            expect(ctx.callMethod(ctx.callMethod(rmStat, "getDeclaringClass"), "getName").toPhpString()).toBe("App\\ChildRefCls")
            expect(ctx.callMethod(rmStat, "isPublic").isTruthy()).toBe(false)
            expect(ctx.callMethod(rmStat, "isProtected").isTruthy()).toBe(true)
            expect(ctx.callMethod(rmStat, "isStatic").isTruthy()).toBe(true)
            ctx.callMethod(rmStat, "setAccessible", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE)))
            expect((ctx.callMethod(rmStat, "getAttributes") as PhpValue.PhpArray).size).toBe(1)
            expect(ctx.callMethod(rmStat, "invoke", listOf(PhpLiteralCell(PhpValue.PhpNull), PhpLiteralCell(PhpValue.PhpString.fromString("ok")))).toPhpString()).toBe("ok")

            val rmPriv = ctx.createObject("ReflectionMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\ChildRefCls::privFn"))))
            expect(ctx.callMethod(rmPriv, "isPrivate").isTruthy()).toBe(true)
            val rmDest = ctx.createObject("ReflectionMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\ChildRefCls::__destruct"))))
            expect(ctx.callMethod(rmDest, "isDestructor").isTruthy()).toBe(true)
            val rmIface = ctx.createObject("ReflectionMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\SubIface::subMethod"))))
            expect(ctx.callMethod(rmIface, "isAbstract").isTruthy()).toBe(true)
            val rmEnum = ctx.createObject("ReflectionMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\RefEnum::label"))))
            expect(ctx.callMethod(rmEnum, "getName").toPhpString()).toBe("label")
            expect(try { ctx.createObject("ReflectionMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\NoClass::m")))); false } catch (_: PhpException) { true }).toBe(true)
            expect(try { ctx.createObject("ReflectionMethod", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\ChildRefCls::noMethod")))); false } catch (_: PhpException) { true }).toBe(true)

            // ReflectionParameter ctors (index, name, function string, Class::method, array targets, error) + methods
            val rp0 = ctx.createObject("ReflectionParameter", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\ChildRefCls::statFn")), PhpLiteralCell(PhpValue.PhpString.fromString("a"))))
            expect(ctx.callMethod(rp0, "getPosition").toPhpInt()).toBe(0L)
            expect(ctx.callMethod(rp0, "allowsNull").isTruthy()).toBe(true)
            expect(ctx.callMethod(rp0, "hasType").isTruthy()).toBe(true)
            expect(ctx.callMethod(ctx.callMethod(rp0, "getType"), "getName").toPhpString()).toBe("string")
            expect((ctx.callMethod(rp0, "getAttributes") as PhpValue.PhpArray).size).toBe(1)
            val rp1 = ctx.createObject("ReflectionParameter", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("App\\ChildRefCls"), PhpValue.PhpString.fromString("statFn"))), PhpLiteralCell(PhpValue.PhpInt.of(1))))
            expect(ctx.callMethod(rp1, "isVariadic").isTruthy()).toBe(true)
            val rpFn = ctx.createObject("ReflectionParameter", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\myRegFn")), PhpLiteralCell(PhpValue.PhpInt.of(0))))
            expect(ctx.callMethod(rpFn, "getName").toPhpString()).toBe("x")
            val rpIface = ctx.createObject("ReflectionParameter", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpString.fromString("App\\SubIface"), PhpValue.PhpString.fromString("subMethod"))), PhpLiteralCell(PhpValue.PhpInt.of(0))))
            expect(ctx.callMethod(rpIface, "getName").toPhpString()).toBe("p")
            val rpEnum = ctx.createObject("ReflectionParameter", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(enumMeta.getCase("ALPHA")!!, PhpValue.PhpString.fromString("label"))), PhpLiteralCell(PhpValue.PhpInt.of(0))))
            expect(ctx.callMethod(rpEnum, "getName").toPhpString()).toBe("prefix")
            expect(try { ctx.createObject("ReflectionParameter", listOf(PhpLiteralCell(PhpValue.PhpInt.ONE), PhpLiteralCell(PhpValue.PhpInt.ZERO))); false } catch (_: PhpException) { true }).toBe(true)
            expect(try { ctx.createObject("ReflectionParameter", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.ONE, PhpValue.PhpString.fromString("m"))), PhpLiteralCell(PhpValue.PhpInt.ZERO))); false } catch (_: PhpException) { true }).toBe(true)

            // ReflectionFunction on registered PhpFunction + missing function + uninitialized
            val rfReg = ctx.createObject("ReflectionFunction", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\myRegFn"))))
            expect(ctx.callMethod(rfReg, "getName").toPhpString()).toBe("App\\myRegFn")
            expect(ctx.callMethod(rfReg, "getShortName").toPhpString()).toBe("myRegFn")
            expect(ctx.callMethod(rfReg, "getNamespaceName").toPhpString()).toBe("App")
            expect(ctx.callMethod(rfReg, "inNamespace").isTruthy()).toBe(true)
            expect(ctx.callMethod(rfReg, "getNumberOfParameters").toPhpInt()).toBe(2L)
            expect(ctx.callMethod(rfReg, "getNumberOfRequiredParameters").toPhpInt()).toBe(1L)
            expect((ctx.callMethod(rfReg, "getParameters") as PhpValue.PhpArray).size).toBe(2)
            expect(ctx.callMethod(rfReg, "hasReturnType").isTruthy()).toBe(true)
            expect(ctx.callMethod(ctx.callMethod(rfReg, "getReturnType"), "getName").toPhpString()).toBe("int")
            expect(ctx.callMethod(rfReg, "invoke", listOf(PhpLiteralCell(PhpValue.PhpInt.of(10)))).toPhpInt()).toBe(14L)
            expect(ctx.callMethod(rfReg, "invokeArgs", listOf(PhpLiteralCell(PhpValue.PhpArray.listOf(PhpValue.PhpInt.of(5), PhpValue.PhpInt.of(6))))).toPhpInt()).toBe(11L)
            expect((ctx.callMethod(rfReg, "getAttributes") as PhpValue.PhpArray).size).toBe(1)
            expect(try { ctx.createObject("ReflectionFunction", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("no_such_reg_fn")))); false } catch (_: PhpException) { true }).toBe(true)
            val uninitRf = PhpValue.PhpObject(ctx.resolveClass("ReflectionFunction"), ctx)
            expect(ctx.callMethod(uninitRf, "getName").toPhpString()).toBe("")
            expect(ctx.callMethod(uninitRf, "getShortName").toPhpString()).toBe("")
            expect(ctx.callMethod(uninitRf, "getNamespaceName").toPhpString()).toBe("")
            expect(ctx.callMethod(uninitRf, "inNamespace").isTruthy()).toBe(false)
            expect(ctx.callMethod(uninitRf, "getNumberOfParameters").toPhpInt()).toBe(0L)
            expect(ctx.callMethod(uninitRf, "getNumberOfRequiredParameters").toPhpInt()).toBe(0L)
            expect((ctx.callMethod(uninitRf, "getParameters") as PhpValue.PhpArray).size).toBe(0)
            expect(ctx.callMethod(uninitRf, "hasReturnType").isTruthy()).toBe(false)
            expect(ctx.callMethod(uninitRf, "getReturnType")).toBe(PhpValue.PhpNull)
            expect(ctx.callMethod(uninitRf, "invoke")).toBe(PhpValue.PhpNull)
            expect(ctx.callMethod(uninitRf, "invokeArgs")).toBe(PhpValue.PhpNull)

            // ReflectionEnumUnitCase::getValue() and missing enum errors
            val rCase = ctx.createObject("ReflectionEnumUnitCase", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\RefEnum")), PhpLiteralCell(PhpValue.PhpString.fromString("ALPHA"))))
            expect(ctx.callMethod(rCase, "getValue")).toBe(enumMeta.getCase("ALPHA")!!)
            expect(try { ctx.createObject("ReflectionEnumUnitCase", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\NoEnum")), PhpLiteralCell(PhpValue.PhpString.fromString("A")))); false } catch (_: PhpException) { true }).toBe(true)
            expect(try { ctx.createObject("ReflectionEnum", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\NoEnum")))); false } catch (_: PhpException) { true }).toBe(true)
        }

        it("covers remaining CoreStdlib branches: exit/die, func_get_args/arg, constant, extensions, exists/alias, ini, assert, filter_var, and astOptimizers") {
            val engine = PhpEngine()
            val customExt = object : PhpExtension() {
                override val name: String = "myext"
                override val version: String = "2.1.0"
                override fun onInit(engine: PhpEngine) = Unit
            }
            engine.registerExtension(customExt)
            val extEnum = PhpEnumMeta("App\\CoreEnum").apply { addCase("K") }
            val extIface = PhpInterfaceMeta("App\\CoreIface", methods = mapOf("ping" to PhpMethodMeta("ping", PhpVisibility.PUBLIC)))
            val extCls = PhpClassMeta(
                name = "App\\CoreCls",
                ownConstants = mapOf("VAL" to PhpConstantMeta("VAL", PhpValue.PhpInt.of(77))),
                ownProperties = mapOf("prop" to PhpPropertyMeta("prop", PhpVisibility.PUBLIC, defaultValue = PhpValue.PhpInt.of(1))),
                ownMethods = mapOf("ping" to PhpMethodMeta("ping", PhpVisibility.PUBLIC) { _, _, _ -> PhpValue.PhpInt.of(1) })
            )
            engine.registerEnum(extEnum)
            engine.registerInterface(extIface)
            engine.registerClass(extCls)
            engine.registerClassResolver { c, name ->
                when (name) {
                    "App\\AutoCls" -> PhpClassMeta("App\\AutoCls").also { c.classes[it.registryName] = it }
                    "App\\AutoIface" -> PhpInterfaceMeta("App\\AutoIface").also { c.interfaces[it.registryName] = it }
                    "App\\AutoTrait" -> PhpTraitMeta("App\\AutoTrait").also { c.traits[it.registryName] = it }
                }
            }
            val ctx = engine.createContext()

            // exit / die
            val exitErr = try {
                ctx.callFunction("exit", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("bye"))))
                null
            } catch (e: PhpExitSignal) { e }
            expect(exitErr != null).toBe(true)
            expect(ctx.outputText).toBe("bye")
            expect(try { ctx.callFunction("die", listOf(PhpLiteralCell(PhpValue.PhpInt.of(2)))); false } catch (e: PhpExitSignal) { e.exitCode == 2 }).toBe(true)

            // call_user_func_array with non-array
            expect(ctx.callFunction("call_user_func_array", listOf(PhpLiteralCell(PhpValue.PhpClosure { _, args -> PhpValue.PhpInt.of(args.size.toLong()) }), PhpLiteralCell(PhpValue.PhpInt.ONE))).toPhpInt()).toBe(0L)

            // func_get_args, func_get_arg, debug_print_backtrace with active frame
            val callerMeta = PhpFrameMetadata("caller_fn", originalFunctionName = "caller_fn", filePath = "app.php")
            ctx.pushLightweightFrame(callerMeta, line = 10, args = arrayOf(PhpValue.PhpString.fromString("a0"), PhpValue.PhpInt.of(42)))
            val gotArgs = ctx.callFunction("func_get_args") as PhpValue.PhpArray
            expect(gotArgs.size).toBe(2)
            expect(ctx.callFunction("func_get_arg", listOf(PhpLiteralCell(PhpValue.PhpInt.of(1)))).toPhpInt()).toBe(42L)
            expect(ctx.callFunction("func_get_arg", listOf(PhpLiteralCell(PhpValue.PhpInt.of(9))))).toBe(PhpValue.PhpBool.FALSE)
            expect(try { ctx.callFunction("func_get_arg", listOf(PhpLiteralCell(PhpValue.PhpInt.of(-1)))); false } catch (_: PhpValueError) { true }).toBe(true)
            ctx.callFunction("debug_print_backtrace")
            ctx.popLightweightFrame()
            val framesArr = CoreStdlib.framesToPhpArray(listOf(PhpStackFrame("f.php", 5, "fn", "Cls", "->", listOf(PhpValue.PhpInt.ONE), ctx.createObject("stdClass"))))
            expect(framesArr.size).toBe(1)

            // constant(), get_loaded_extensions, phpversion(ext)
            expect(ctx.callFunction("constant", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\CoreCls::VAL")))).toPhpInt()).toBe(77L)
            expect(ctx.callFunction("constant", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("NO_SUCH_CONST"))))).toBe(PhpValue.PhpNull)
            expect((ctx.callFunction("get_loaded_extensions") as PhpValue.PhpArray).values().any { it.toPhpString() == "myext" }).toBe(true)
            expect(ctx.callFunction("phpversion", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("myext")))).toPhpString()).toBe("2.1.0")
            expect(ctx.callFunction("phpversion", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("core")))).toPhpString()).toBe(PhpEngine.VERSION)
            expect(ctx.callFunction("phpversion", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("missing_ext"))))).toBe(PhpValue.PhpBool.FALSE)

            // class_exists (enum, autoload, no-autoload), interface_exists, trait_exists, method_exists, property_exists, class_alias, get_declared_classes, get_defined_constants(true)
            expect(ctx.callFunction("class_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\CoreEnum")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("class_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\AutoCls")), PhpLiteralCell(PhpValue.PhpBool.FALSE))).isTruthy()).toBe(false)
            expect(ctx.callFunction("class_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\AutoCls")), PhpLiteralCell(PhpValue.PhpBool.TRUE))).isTruthy()).toBe(true)
            expect(ctx.callFunction("interface_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\AutoIface")), PhpLiteralCell(PhpValue.PhpBool.TRUE))).isTruthy()).toBe(true)
            expect(ctx.callFunction("trait_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\AutoTrait")), PhpLiteralCell(PhpValue.PhpBool.TRUE))).isTruthy()).toBe(true)

            val coreObj = ctx.createObject("App\\CoreCls")
            val fiberObj = PhpValue.PhpFiber(ctx) { _ -> PhpValue.PhpNull }
            expect(ctx.callFunction("method_exists", listOf(PhpLiteralCell(coreObj), PhpLiteralCell(PhpValue.PhpString.fromString("ping")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("method_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\CoreCls")), PhpLiteralCell(PhpValue.PhpString.fromString("ping")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("method_exists", listOf(PhpLiteralCell(fiberObj), PhpLiteralCell(PhpValue.PhpString.fromString("start")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("method_exists", listOf(PhpLiteralCell(PhpValue.PhpInt.ONE), PhpLiteralCell(PhpValue.PhpString.fromString("ping")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("method_exists", listOf(PhpLiteralCell(coreObj), PhpLiteralCell(PhpValue.PhpString.EMPTY))).isTruthy()).toBe(false)

            expect(ctx.callFunction("property_exists", listOf(PhpLiteralCell(coreObj), PhpLiteralCell(PhpValue.PhpString.fromString("\$prop")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("property_exists", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\CoreCls")), PhpLiteralCell(PhpValue.PhpString.fromString("prop")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("property_exists", listOf(PhpLiteralCell(PhpValue.PhpInt.ONE), PhpLiteralCell(PhpValue.PhpString.fromString("prop")))).isTruthy()).toBe(false)
            expect(ctx.callFunction("property_exists", listOf(PhpLiteralCell(coreObj), PhpLiteralCell(PhpValue.PhpString.EMPTY))).isTruthy()).toBe(false)

            expect(ctx.callFunction("class_alias", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\CoreIface")), PhpLiteralCell(PhpValue.PhpString.fromString("App\\IfaceAlias")))).isTruthy()).toBe(true)
            expect(ctx.callFunction("class_alias", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("App\\Missing")), PhpLiteralCell(PhpValue.PhpString.fromString("App\\NoAlias")), PhpLiteralCell(PhpValue.PhpBool.FALSE))).isTruthy()).toBe(false)
            expect((ctx.callFunction("get_declared_classes") as PhpValue.PhpArray).values().any { it.toPhpString() == "App\\CoreEnum" }).toBe(true)
            ctx.defineConstant("REQ_USER_CONST", PhpValue.PhpInt.of(123))
            expect((ctx.callFunction("get_defined_constants", listOf(PhpLiteralCell(PhpValue.PhpBool.TRUE))) as PhpValue.PhpArray).containsKey(PhpValue.PhpArray.StrKey("user"))).toBe(true)
            expect(ctx.callFunction("is_callable", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("strlen")))).isTruthy()).toBe(true)

            // ini_set error_reporting, ini_restore, register_shutdown_function, assert failure variants
            ctx.callFunction("ini_set", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("error_reporting")), PhpLiteralCell(PhpValue.PhpString.fromString("2"))))
            expect(ctx.errorReportingLevel).toBe(2)
            ctx.callFunction("ini_restore", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("error_reporting"))))
            expect(ctx.callFunction("register_shutdown_function")).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("register_shutdown_function", listOf(PhpLiteralCell(PhpValue.PhpClosure { _, _ -> PhpValue.PhpNull }), PhpLiteralCell(PhpValue.PhpInt.ONE)))).toBe(PhpValue.PhpBool.TRUE)

            expect(try { ctx.callFunction("assert", listOf(PhpLiteralCell(PhpValue.PhpBool.FALSE))); false } catch (_: PhpFatalError) { true }).toBe(true)
            expect(try { ctx.callFunction("assert", listOf(PhpLiteralCell(PhpValue.PhpBool.FALSE), PhpLiteralCell(PhpValue.PhpString.fromString("custom fail")))); false } catch (e: PhpFatalError) { e.message?.contains("custom fail") == true }).toBe(true)
            val errObj = ctx.createObject("Exception", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("obj fail"))))
            expect(try { ctx.callFunction("assert", listOf(PhpLiteralCell(PhpValue.PhpBool.FALSE), PhpLiteralCell(errObj))); false } catch (e: PhpFatalError) { e.message == "obj fail" }).toBe(true)

            // filter_var remaining cases
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpNull), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_BOOLEAN.toLong()))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpArray()), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_INT.toLong())))).isTruthy()).toBe(false)
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("42")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_INT.toLong())))).toPhpInt()).toBe(42L)
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("bad")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_INT.toLong())))).isTruthy()).toBe(false)
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("3.25")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_FLOAT.toLong())))).toPhpFloat()).toBe(3.25)
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("NaN")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_FLOAT.toLong())))).isTruthy()).toBe(false)
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("off")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_BOOLEAN.toLong())))).isTruthy()).toBe(false)
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("maybe")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_BOOLEAN.toLong())))).isTruthy()).toBe(false)
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("u@example.com")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_EMAIL.toLong())))).toPhpString()).toBe("u@example.com")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("1bad://host")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_URL.toLong())))).isTruthy()).toBe(false)
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("10.0.0.1")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_VALIDATE_IP.toLong())), PhpLiteralCell(PhpValue.PhpArray.assocOf("flags" to PhpValue.PhpInt.ZERO)))).toPhpString()).toBe("10.0.0.1")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("u(x)@a.b")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_SANITIZE_EMAIL.toLong())))).toPhpString()).toBe("ux@a.b")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a+12-b")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_SANITIZE_NUMBER_INT.toLong())))).toPhpString()).toBe("+12-")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("x1.2e3y")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_SANITIZE_NUMBER_FLOAT.toLong())))).toPhpString()).toBe("1.2e3")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("&\"'")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_SANITIZE_SPECIAL_CHARS.toLong())))).toPhpString()).toBe("&#38;&#34;&#39;")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("a b")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_SANITIZE_ENCODED.toLong())))).toPhpString()).toBe("a%20b")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("https://a.b/<x>")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_SANITIZE_URL.toLong())))).toPhpString()).toBe("https://a.b/x")
            expect(ctx.callFunction("filter_var", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("raw")), PhpLiteralCell(PhpValue.PhpInt.of(CoreStdlib.FILTER_UNSAFE_RAW.toLong())))).toPhpString()).toBe("raw")

            // CoreStdlib astOptimizers
            val optCtx = PhpOptimizationContext(engine.toCompileConfig())
            expect(ctx.functions["defined"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.StrVal("PHP_VERSION")))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(true)))
            expect(ctx.functions["extension_loaded"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.StrVal("core")))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(true)))
            expect(ctx.functions["function_exists"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.StrVal("strlen")))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(true)))
            expect(ctx.functions["class_exists"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.StrVal("stdClass")))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(true)))
            expect(ctx.functions["interface_exists"]?.astOptimizer?.optimize(optCtx, listOf(PhpCompileTimeValue.StrVal("Throwable")))).toEqual(PhpOptResult.Value(PhpCompileTimeValue.BoolVal(true)))
        }
    }
}

private fun PhpValue.toPhpNullOrString(): String? = if (this is PhpValue.PhpNull) null else this.toPhpString()
