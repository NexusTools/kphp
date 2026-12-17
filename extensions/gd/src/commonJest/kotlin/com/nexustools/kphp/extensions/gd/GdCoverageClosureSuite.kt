package com.nexustools.kphp.extensions.gd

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
import com.nexustools.kphp.abi.KphpInMemoryExtensionRegistrar
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import com.nexustools.kphp.runtime.PhpVariableCell

@JestSuite
val gdCoverageClosureSuite: JestSuiteNode = jestSuite("GdCoverageClosureSuite") {
    describe("GD drawing primitives, filters, transforms, codecs, and file/string loaders") {
        it("covers all drawing primitives, fonts, copy/resample/resize/crop/rotate/flip, and all 12 IMG_FILTER_*") {
            val engine = PhpEngine(extensions = listOf(GdExtension()))
            val ctx = engine.createContext()

            // gd_info & imagetypes & invalid image dimensions
            val info = ctx.callFunction("gd_info") as PhpValue.PhpArray
            expect(info["PNG Support"]).toBe(PhpValue.PhpBool.TRUE)
            expect(ctx.callFunction("imagetypes").toPhpInt() > 0L).toBe(true)
            expect(ctx.callFunction("imagecreatetruecolor", listOf(PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(10L))))).toBe(PhpValue.PhpBool.FALSE)
            expect(ctx.callFunction("imagecreate", listOf(PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(10L))))).toBe(PhpValue.PhpBool.FALSE)

            // Palette image creation & color helpers
            val pal = ctx.callFunction("imagecreate", listOf(PhpLiteralCell(PhpValue.PhpInt(16L)), PhpLiteralCell(PhpValue.PhpInt(16L))))
            expect(ctx.callFunction("imageistruecolor", listOf(PhpLiteralCell(pal)))).toBe(PhpValue.PhpBool.FALSE)
            val bg = ctx.callFunction("imagecolorallocate", listOf(PhpLiteralCell(pal), PhpLiteralCell(PhpValue.PhpInt(10L)), PhpLiteralCell(PhpValue.PhpInt(20L)), PhpLiteralCell(PhpValue.PhpInt(30L)))).toPhpInt()
            val fg = ctx.callFunction("imagecolorallocatealpha", listOf(PhpLiteralCell(pal), PhpLiteralCell(PhpValue.PhpInt(200L)), PhpLiteralCell(PhpValue.PhpInt(50L)), PhpLiteralCell(PhpValue.PhpInt(50L)), PhpLiteralCell(PhpValue.PhpInt(20L)))).toPhpInt()
            expect(ctx.callFunction("imagecolorclosest", listOf(PhpLiteralCell(pal), PhpLiteralCell(PhpValue.PhpInt(11L)), PhpLiteralCell(PhpValue.PhpInt(21L)), PhpLiteralCell(PhpValue.PhpInt(31L)))).toPhpInt()).toBe(bg)
            expect(ctx.callFunction("imagecolorexact", listOf(PhpLiteralCell(pal), PhpLiteralCell(PhpValue.PhpInt(10L)), PhpLiteralCell(PhpValue.PhpInt(20L)), PhpLiteralCell(PhpValue.PhpInt(30L)))).toPhpInt()).toBe(bg)
            expect(ctx.callFunction("imagecolorexact", listOf(PhpLiteralCell(pal), PhpLiteralCell(PhpValue.PhpInt(99L)), PhpLiteralCell(PhpValue.PhpInt(99L)), PhpLiteralCell(PhpValue.PhpInt(99L)))).toPhpInt()).toBe(-1L)
            expect(ctx.callFunction("imagecolortransparent", listOf(PhpLiteralCell(pal), PhpLiteralCell(PhpValue.PhpInt(bg)))).toPhpInt()).toBe(bg)

            val rgba = ctx.callFunction("imagecolorsforindex", listOf(PhpLiteralCell(pal), PhpLiteralCell(PhpValue.PhpInt(fg)))) as PhpValue.PhpArray
            expect(rgba["red"]?.toPhpInt()).toBe(200L)
            expect(rgba["alpha"]?.toPhpInt()).toBe(20L)

            // Truecolor canvas for all drawing primitives
            val img = ctx.callFunction("imagecreatetruecolor", listOf(PhpLiteralCell(PhpValue.PhpInt(32L)), PhpLiteralCell(PhpValue.PhpInt(32L))))
            expect(ctx.callFunction("imageistruecolor", listOf(PhpLiteralCell(img)))).toBe(PhpValue.PhpBool.TRUE)
            ctx.callFunction("imagealphablending", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
            ctx.callFunction("imagesavealpha", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpBool.TRUE)))

            val white = ctx.callFunction("imagecolorallocate", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(255L)), PhpLiteralCell(PhpValue.PhpInt(255L)), PhpLiteralCell(PhpValue.PhpInt(255L))))
            val red = ctx.callFunction("imagecolorallocate", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(255L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L))))
            val blue = ctx.callFunction("imagecolorallocate", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(255L))))

            ctx.callFunction("imagefilledrectangle", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(31L)), PhpLiteralCell(PhpValue.PhpInt(31L)), PhpLiteralCell(white)))
            ctx.callFunction("imageline", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(31L)), PhpLiteralCell(PhpValue.PhpInt(31L)), PhpLiteralCell(red)))
            ctx.callFunction("imagerectangle", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpInt(12L)), PhpLiteralCell(PhpValue.PhpInt(12L)), PhpLiteralCell(blue)))
            ctx.callFunction("imageellipse", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(16L)), PhpLiteralCell(PhpValue.PhpInt(16L)), PhpLiteralCell(PhpValue.PhpInt(10L)), PhpLiteralCell(PhpValue.PhpInt(8L)), PhpLiteralCell(red)))
            ctx.callFunction("imagefilledellipse", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(20L)), PhpLiteralCell(PhpValue.PhpInt(20L)), PhpLiteralCell(PhpValue.PhpInt(6L)), PhpLiteralCell(PhpValue.PhpInt(6L)), PhpLiteralCell(blue)))
            ctx.callFunction("imagearc", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(16L)), PhpLiteralCell(PhpValue.PhpInt(16L)), PhpLiteralCell(PhpValue.PhpInt(14L)), PhpLiteralCell(PhpValue.PhpInt(14L)), PhpLiteralCell(PhpValue.PhpInt(300L)), PhpLiteralCell(PhpValue.PhpInt(60L)), PhpLiteralCell(red)))

            val triPts = PhpValue.PhpArray.listOf(
                PhpValue.PhpInt(4L), PhpValue.PhpInt(20L),
                PhpValue.PhpInt(14L), PhpValue.PhpInt(20L),
                PhpValue.PhpInt(9L), PhpValue.PhpInt(28L)
            )
            ctx.callFunction("imagepolygon", listOf(PhpLiteralCell(img), PhpLiteralCell(triPts), PhpLiteralCell(PhpValue.PhpInt(3L)), PhpLiteralCell(red)))
            ctx.callFunction("imagefilledpolygon", listOf(PhpLiteralCell(img), PhpLiteralCell(triPts), PhpLiteralCell(PhpValue.PhpInt(3L)), PhpLiteralCell(blue)))
            ctx.callFunction("imagefill", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(28L)), PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(red)))
            ctx.callFunction("imagefilltoborder", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(6L)), PhpLiteralCell(PhpValue.PhpInt(6L)), PhpLiteralCell(blue), PhpLiteralCell(red)))
            ctx.callFunction("imagesetpixel", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(1L)), PhpLiteralCell(PhpValue.PhpInt(1L)), PhpLiteralCell(blue)))
            expect(ctx.callFunction("imagecolorat", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(1L)), PhpLiteralCell(PhpValue.PhpInt(1L))))).toEqual(blue)
            expect(ctx.callFunction("imagecolorat", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(-1L)), PhpLiteralCell(PhpValue.PhpInt(0L))))).toBe(PhpValue.PhpBool.FALSE)

            // Fonts & text rendering
            for (font in 1..5) {
                expect(ctx.callFunction("imagefontwidth", listOf(PhpLiteralCell(PhpValue.PhpInt(font.toLong())))).toPhpInt() >= 5L).toBe(true)
                expect(ctx.callFunction("imagefontheight", listOf(PhpLiteralCell(PhpValue.PhpInt(font.toLong())))).toPhpInt() >= 8L).toBe(true)
            }
            ctx.callFunction("imagechar", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(4L)), PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpString.fromString("Z")), PhpLiteralCell(blue)))
            ctx.callFunction("imagestring", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpInt(1L)), PhpLiteralCell(PhpValue.PhpInt(10L)), PhpLiteralCell(PhpValue.PhpString.fromString("ABC09-_:!")), PhpLiteralCell(red)))
            ctx.callFunction("imagestringup", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(1L)), PhpLiteralCell(PhpValue.PhpInt(25L)), PhpLiteralCell(PhpValue.PhpInt(28L)), PhpLiteralCell(PhpValue.PhpString.fromString("HI")), PhpLiteralCell(blue)))

            // Copy, copymerge, copyresampled, copyresized, scale, crop, rotate, flip
            val dst = ctx.callFunction("imagecreatetruecolor", listOf(PhpLiteralCell(PhpValue.PhpInt(20L)), PhpLiteralCell(PhpValue.PhpInt(20L))))
            ctx.callFunction("imagecopy", listOf(PhpLiteralCell(dst), PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(10L)), PhpLiteralCell(PhpValue.PhpInt(10L))))
            ctx.callFunction("imagecopymerge", listOf(PhpLiteralCell(dst), PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(5L)), PhpLiteralCell(PhpValue.PhpInt(5L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(10L)), PhpLiteralCell(PhpValue.PhpInt(10L)), PhpLiteralCell(PhpValue.PhpInt(50L))))
            ctx.callFunction("imagecopyresampled", listOf(PhpLiteralCell(dst), PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(16L)), PhpLiteralCell(PhpValue.PhpInt(16L)), PhpLiteralCell(PhpValue.PhpInt(32L)), PhpLiteralCell(PhpValue.PhpInt(32L))))
            ctx.callFunction("imagecopyresized", listOf(PhpLiteralCell(dst), PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(8L)), PhpLiteralCell(PhpValue.PhpInt(8L)), PhpLiteralCell(PhpValue.PhpInt(16L)), PhpLiteralCell(PhpValue.PhpInt(16L))))

            val scaled = ctx.callFunction("imagescale", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(16L))))
            expect(ctx.callFunction("imagesx", listOf(PhpLiteralCell(scaled))).toPhpInt()).toBe(16L)
            val cropped = ctx.callFunction("imagecrop", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpArray.assocOf(
                "x" to PhpValue.PhpInt(2L), "y" to PhpValue.PhpInt(2L),
                "width" to PhpValue.PhpInt(12L), "height" to PhpValue.PhpInt(10L)
            ))))
            expect(ctx.callFunction("imagesy", listOf(PhpLiteralCell(cropped))).toPhpInt()).toBe(10L)
            val rotated = ctx.callFunction("imagerotate", listOf(PhpLiteralCell(cropped), PhpLiteralCell(PhpValue.PhpFloat(45.0)), PhpLiteralCell(white)))
            expect(ctx.callFunction("imagesx", listOf(PhpLiteralCell(rotated))).toPhpInt() >= 10L).toBe(true)

            expect(ctx.callFunction("imageflip", listOf(PhpLiteralCell(dst), PhpLiteralCell(PhpValue.PhpInt(GdDrawingOps.IMG_FLIP_HORIZONTAL.toLong()))))).toBe(PhpValue.PhpBool.TRUE)
            expect(ctx.callFunction("imageflip", listOf(PhpLiteralCell(dst), PhpLiteralCell(PhpValue.PhpInt(GdDrawingOps.IMG_FLIP_VERTICAL.toLong()))))).toBe(PhpValue.PhpBool.TRUE)
            expect(ctx.callFunction("imageflip", listOf(PhpLiteralCell(dst), PhpLiteralCell(PhpValue.PhpInt(GdDrawingOps.IMG_FLIP_BOTH.toLong()))))).toBe(PhpValue.PhpBool.TRUE)

            // All 12 IMG_FILTER_* + invalid filter
            for (f in listOf(
                GdDrawingOps.IMG_FILTER_NEGATE,
                GdDrawingOps.IMG_FILTER_GRAYSCALE,
                GdDrawingOps.IMG_FILTER_BRIGHTNESS,
                GdDrawingOps.IMG_FILTER_CONTRAST,
                GdDrawingOps.IMG_FILTER_COLORIZE,
                GdDrawingOps.IMG_FILTER_EDGEDETECT,
                GdDrawingOps.IMG_FILTER_EMBOSS,
                GdDrawingOps.IMG_FILTER_GAUSSIAN_BLUR,
                GdDrawingOps.IMG_FILTER_SELECTIVE_BLUR,
                GdDrawingOps.IMG_FILTER_MEAN_REMOVAL,
                GdDrawingOps.IMG_FILTER_SMOOTH,
                GdDrawingOps.IMG_FILTER_PIXELATE
            )) {
                expect(ctx.callFunction("imagefilter", listOf(
                    PhpLiteralCell(dst),
                    PhpLiteralCell(PhpValue.PhpInt(f.toLong())),
                    PhpLiteralCell(PhpValue.PhpInt(4L)),
                    PhpLiteralCell(PhpValue.PhpInt(10L)),
                    PhpLiteralCell(PhpValue.PhpInt(-5L)),
                    PhpLiteralCell(PhpValue.PhpInt(0L))
                ))).toBe(PhpValue.PhpBool.TRUE)
            }
            expect(ctx.callFunction("imagefilter", listOf(PhpLiteralCell(dst), PhpLiteralCell(PhpValue.PhpInt(999L))))).toBe(PhpValue.PhpBool.FALSE)

            ctx.callFunction("imagedestroy", listOf(PhpLiteralCell(dst)))
            expect(ctx.callFunction("imagesx", listOf(PhpLiteralCell(dst)))).toBe(PhpValue.PhpBool.FALSE)

            ctx.close()
            engine.close()
        }

        it("covers PNG/JPEG/GIF/BMP file roundtrips, imagecreatefromstring, getimagesize APP markers, and PNG filter types 0-4") {
            val tempDir = KNodeFs.mkdtempSync(KNodePath.join(KNodeOs.tmpdir(), "kphp_gd_cov_"))
            try {
                val engine = PhpEngine(extensions = listOf(GdExtension()))
                val ctx = engine.createContext()
                val warnings = mutableListOf<String>()
                ctx.setErrorHandler(
                    PhpValue.PhpClosure { _, callArgs ->
                        warnings.add(callArgs[1].get().toPhpString())
                        PhpValue.PhpBool.TRUE
                    }
                )

                val img = ctx.callFunction("imagecreatetruecolor", listOf(PhpLiteralCell(PhpValue.PhpInt(8L)), PhpLiteralCell(PhpValue.PhpInt(8L))))
                val c = ctx.callFunction("imagecolorallocate", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(12L)), PhpLiteralCell(PhpValue.PhpInt(180L)), PhpLiteralCell(PhpValue.PhpInt(90L))))
                ctx.callFunction("imagefilledrectangle", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(7L)), PhpLiteralCell(PhpValue.PhpInt(7L)), PhpLiteralCell(c)))

                val pngPath = KNodePath.join(tempDir, "out.png")
                val jpgPath = KNodePath.join(tempDir, "out.jpg")
                val gifPath = KNodePath.join(tempDir, "out.gif")
                val bmpPath = KNodePath.join(tempDir, "out.bmp")

                expect(ctx.callFunction("imagepng", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpString.fromString(pngPath))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("imagejpeg", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpString.fromString(jpgPath)), PhpLiteralCell(PhpValue.PhpInt(85L))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("imagegif", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpString.fromString(gifPath))))).toBe(PhpValue.PhpBool.TRUE)
                expect(ctx.callFunction("imagebmp", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpString.fromString(bmpPath))))).toBe(PhpValue.PhpBool.TRUE)

                // Echo to output buffer (no file path)
                expect(ctx.callFunction("imagepng", listOf(PhpLiteralCell(img)))).toBe(PhpValue.PhpBool.TRUE)
                val echoedBytes = ctx.outputBytes()
                expect(GdPngCodec.isPng(echoedBytes)).toBe(true)

                // imagecreatefrom* + getimagesize + getimagesizefromstring + JPEG APP markers
                for ((fn, path) in listOf(
                    "imagecreatefrompng" to pngPath,
                    "imagecreatefromjpeg" to jpgPath,
                    "imagecreatefromgif" to gifPath,
                    "imagecreatefrombmp" to bmpPath
                )) {
                    val loaded = ctx.callFunction(fn, listOf(PhpLiteralCell(PhpValue.PhpString.fromString(path))))
                    expect(ctx.callFunction("imagesx", listOf(PhpLiteralCell(loaded))).toPhpInt()).toBe(8L)
                    val szInfo = PhpVariableCell(PhpValue.PhpNull)
                    val sz = ctx.callFunction("getimagesize", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(path)), szInfo)) as PhpValue.PhpArray
                    expect(sz[0L]?.toPhpInt()).toBe(8L)
                }

                // Missing file warnings
                expect(ctx.callFunction("imagecreatefrompng", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$tempDir/missing.png"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("getimagesize", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("$tempDir/missing.png"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("getimagesizefromstring", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("not-an-image"))))).toBe(PhpValue.PhpBool.FALSE)
                expect(ctx.callFunction("imagecreatefromstring", listOf(PhpLiteralCell(PhpValue.PhpString.fromString("not-an-image"))))).toBe(PhpValue.PhpBool.FALSE)

                // imagecreatefromstring on PNG, JPEG, GIF, BMP
                for (path in listOf(pngPath, jpgPath, gifPath, bmpPath)) {
                    val raw = KNodeFs.readFileSync(path).toByteArray()
                    val fromStr = ctx.callFunction("imagecreatefromstring", listOf(PhpLiteralCell(PhpValue.PhpString.fromBytes(raw))))
                    expect(ctx.callFunction("imagesy", listOf(PhpLiteralCell(fromStr))).toPhpInt()).toBe(8L)
                    val strSz = ctx.callFunction("getimagesizefromstring", listOf(PhpLiteralCell(PhpValue.PhpString.fromBytes(raw)))) as PhpValue.PhpArray
                    expect(strSz[1L]?.toPhpInt()).toBe(8L)
                }

                // Synthetic PNG with colorType=3 (PLTE + tRNS) and filter types 1 (Sub), 2 (Up), 3 (Average), 4 (Paeth)
                fun u32be(v: Int): ByteArray = byteArrayOf(
                    ((v ushr 24) and 0xFF).toByte(),
                    ((v ushr 16) and 0xFF).toByte(),
                    ((v ushr 8) and 0xFF).toByte(),
                    (v and 0xFF).toByte()
                )
                fun chunk(type: String, payload: ByteArray): ByteArray {
                    val tb = type.encodeToByteArray()
                    return u32be(payload.size) + tb + payload + u32be(0)
                }
                val ihdr = u32be(2) + u32be(5) + byteArrayOf(8, 3, 0, 0, 0)
                val plte = byteArrayOf(10, 20, 30, 40, 50, 60)
                val trns = byteArrayOf(255.toByte(), 128.toByte())
                val rawScanlines = byteArrayOf(
                    0, 0, 1,
                    1, 1, 0,
                    2, 0, 1,
                    3, 1, 0,
                    4, 0, 1
                )
                val idat = GdZlibCodec.deflateZlib(rawScanlines)
                val synthPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
                    chunk("IHDR", ihdr) + chunk("PLTE", plte) + chunk("tRNS", trns) + chunk("IDAT", idat) + chunk("IEND", ByteArray(0))
                val decodedPlte = GdPngCodec.decode(synthPng)
                expect(decodedPlte.width).toBe(2)
                expect(decodedPlte.height).toBe(5)

                // Synthetic JPEG APP1 marker for getimagesizefromstring($bytes, $info)
                val jpgBytes = KNodeFs.readFileSync(jpgPath).toByteArray()
                val app1Marker = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0x00, 0x06, 'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte())
                val jpgWithApp1 = byteArrayOf(jpgBytes[0], jpgBytes[1]) + app1Marker + jpgBytes.copyOfRange(2, jpgBytes.size)
                val infoRef = PhpVariableCell(PhpValue.PhpNull)
                val szJpg = ctx.callFunction("getimagesizefromstring", listOf(PhpLiteralCell(PhpValue.PhpString.fromBytes(jpgWithApp1)), infoRef)) as PhpValue.PhpArray
                expect(szJpg[2L]?.toPhpInt()).toBe(GdExtension.IMAGETYPE_JPEG.toLong())
                expect((infoRef.get() as PhpValue.PhpArray)["APP1"]?.toPhpString()).toBe("Exif")

                ctx.close()
                engine.close()
            } finally {
                KNodeFs.rmSync(tempDir, KNodeFsRmOptions(recursive = true, force = true))
            }
        }

        it("registers cleanly in KphpInMemoryExtensionRegistrar") {
            val reg = KphpInMemoryExtensionRegistrar()
            GdExtension().register(reg)
            expect(reg.invokeFunction("imagefontwidth", listOf(KphpAbiValue.IntVal(2L))).asLong()).toBe(6L)
            reg.shutdown()
        }
    }
}
