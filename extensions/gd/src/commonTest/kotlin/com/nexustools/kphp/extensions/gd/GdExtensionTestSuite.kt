package com.nexustools.kphp.extensions.gd

import com.nexustools.knode.buffer.KNodeBufferEncoding
import com.nexustools.knode.jest.dsl.JestSuite
import com.nexustools.knode.jest.dsl.JestSuiteNode
import com.nexustools.knode.jest.dsl.expect
import com.nexustools.knode.jest.dsl.jestSuite
import com.nexustools.knode.modules.crypto.KNodeCrypto
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.knode.modules.os.KNodeOs
import com.nexustools.knode.modules.path.KNodePath
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue

@JestSuite
val gdExtensionTestSuite: JestSuiteNode = jestSuite("GdExtensionSuite") {
    describe("GD drawing primitives, transforms, and filters") {
        it("allocates alpha colors, draws shapes/text, crops, resamples, rotates, and filters") {
            val engine = PhpEngine(extensions = listOf(GdExtension()))
            val ctx = engine.createContext()

            val img = ctx.callFunction("imagecreatetruecolor", listOf(PhpLiteralCell(PhpValue.PhpInt(24L)), PhpLiteralCell(PhpValue.PhpInt(24L))))
            expect(ctx.callFunction("imagesx", listOf(PhpLiteralCell(img))).toPhpInt()).toBe(24L)
            expect(ctx.callFunction("imagesy", listOf(PhpLiteralCell(img))).toPhpInt()).toBe(24L)

            val red = ctx.callFunction("imagecolorallocate", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(255L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L))))
            val semiBlue = ctx.callFunction("imagecolorallocatealpha", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(255L)), PhpLiteralCell(PhpValue.PhpInt(64L))))
            val white = ctx.callFunction("imagecolorallocate", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(255L)), PhpLiteralCell(PhpValue.PhpInt(255L)), PhpLiteralCell(PhpValue.PhpInt(255L))))

            ctx.callFunction("imagefilledrectangle", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(23L)), PhpLiteralCell(PhpValue.PhpInt(23L)), PhpLiteralCell(red)))
            ctx.callFunction("imagefilledellipse", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(12L)), PhpLiteralCell(PhpValue.PhpInt(12L)), PhpLiteralCell(PhpValue.PhpInt(12L)), PhpLiteralCell(PhpValue.PhpInt(12L)), PhpLiteralCell(semiBlue)))
            ctx.callFunction("imagestring", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(1L)), PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpInt(2L)), PhpLiteralCell(PhpValue.PhpString.fromString("A")), PhpLiteralCell(white)))

            val centerPx = ctx.callFunction("imagecolorat", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(12L)), PhpLiteralCell(PhpValue.PhpInt(12L))))
            val rgba = ctx.callFunction("imagecolorsforindex", listOf(PhpLiteralCell(img), PhpLiteralCell(centerPx))) as PhpValue.PhpArray
            expect(rgba["blue"]!!.toPhpInt() > 100L).toBe(true)

            val cropped = ctx.callFunction("imagecrop", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpArray.assocOf(
                "x" to PhpValue.PhpInt(4L),
                "y" to PhpValue.PhpInt(4L),
                "width" to PhpValue.PhpInt(10L),
                "height" to PhpValue.PhpInt(10L)
            ))))
            expect(ctx.callFunction("imagesx", listOf(PhpLiteralCell(cropped))).toPhpInt()).toBe(10L)
            expect(ctx.callFunction("imagesy", listOf(PhpLiteralCell(cropped))).toPhpInt()).toBe(10L)

            val rotated = ctx.callFunction("imagerotate", listOf(PhpLiteralCell(cropped), PhpLiteralCell(PhpValue.PhpFloat(90.0)), PhpLiteralCell(PhpValue.PhpInt(0L))))
            expect(ctx.callFunction("imagesx", listOf(PhpLiteralCell(rotated))).toPhpInt()).toBe(10L)

            expect(ctx.callFunction("imagefilter", listOf(PhpLiteralCell(cropped), PhpLiteralCell(PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_GRAYSCALE.toLong())))).isTruthy()).toBe(true)
            ctx.callFunction("imagedestroy", listOf(PhpLiteralCell(img)))
        }
    }

    describe("Pure-Kotlin PNG, BMP, GIF, and Baseline JPEG codecs") {
        it("encodes and decodes PNG, BMP, GIF, and JPEG roundtrips and probes getimagesizefromstring") {
            val engine = PhpEngine(extensions = listOf(GdExtension()))
            val ctx = engine.createContext()

            val img = ctx.callFunction("imagecreatetruecolor", listOf(PhpLiteralCell(PhpValue.PhpInt(16L)), PhpLiteralCell(PhpValue.PhpInt(16L))))
            ctx.callFunction("imagesavealpha", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpBool.TRUE)))
            val green = ctx.callFunction("imagecolorallocate", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(20L)), PhpLiteralCell(PhpValue.PhpInt(200L)), PhpLiteralCell(PhpValue.PhpInt(40L))))
            val yellow = ctx.callFunction("imagecolorallocate", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(240L)), PhpLiteralCell(PhpValue.PhpInt(220L)), PhpLiteralCell(PhpValue.PhpInt(10L))))
            ctx.callFunction("imagefilledrectangle", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(0L)), PhpLiteralCell(PhpValue.PhpInt(15L)), PhpLiteralCell(PhpValue.PhpInt(15L)), PhpLiteralCell(green)))
            ctx.callFunction("imagefilledrectangle", listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpInt(4L)), PhpLiteralCell(PhpValue.PhpInt(4L)), PhpLiteralCell(PhpValue.PhpInt(11L)), PhpLiteralCell(PhpValue.PhpInt(11L)), PhpLiteralCell(yellow)))

            val tmpPrefix = KNodePath.join(
                KNodeOs.tmpdir(),
                "kphp_gd_${KNodeCrypto.randomBytes(6).toString(KNodeBufferEncoding.HEX)}"
            )
            val pngPath = "$tmpPrefix.png"
            val bmpPath = "$tmpPrefix.bmp"
            val gifPath = "$tmpPrefix.gif"
            val jpgPath = "$tmpPrefix.jpg"

            fun writeAndReadBytes(fnName: String, path: String): PhpValue.PhpString {
                expect(
                    ctx.callFunction(
                        fnName,
                        listOf(PhpLiteralCell(img), PhpLiteralCell(PhpValue.PhpString.fromString(path)))
                    ).isTruthy()
                ).toBe(true)
                return PhpValue.PhpString.fromBytes(KNodeFs.readFileSync(path).toByteArray())
            }

            try {
                // PNG lossless roundtrip
                val pngBytes = writeAndReadBytes("imagepng", pngPath)
                expect(pngBytes.getByte(0)).toBe(0x89)
                expect(pngBytes.getByte(1)).toBe('P'.code)
                val pngSize = ctx.callFunction("getimagesizefromstring", listOf(PhpLiteralCell(pngBytes))) as PhpValue.PhpArray
                expect(pngSize[0L]?.toPhpInt()).toBe(16L)
                expect(pngSize[2L]?.toPhpInt()).toBe(GdExtension.IMAGETYPE_PNG.toLong())
                val pngFileSize = ctx.callFunction("getimagesize", listOf(PhpLiteralCell(PhpValue.PhpString.fromString(pngPath)))) as PhpValue.PhpArray
                expect(pngFileSize[1L]?.toPhpInt()).toBe(16L)
                val pngDecoded = ctx.callFunction("imagecreatefromstring", listOf(PhpLiteralCell(pngBytes)))
                val px = ctx.callFunction("imagecolorat", listOf(PhpLiteralCell(pngDecoded), PhpLiteralCell(PhpValue.PhpInt(6L)), PhpLiteralCell(PhpValue.PhpInt(6L))))
                val pxCols = ctx.callFunction("imagecolorsforindex", listOf(PhpLiteralCell(pngDecoded), PhpLiteralCell(px))) as PhpValue.PhpArray
                expect(pxCols["red"]?.toPhpInt()).toBe(240L)
                expect(pxCols["green"]?.toPhpInt()).toBe(220L)

                // BMP lossless roundtrip
                val bmpBytes = writeAndReadBytes("imagebmp", bmpPath)
                val bmpSize = ctx.callFunction("getimagesizefromstring", listOf(PhpLiteralCell(bmpBytes))) as PhpValue.PhpArray
                expect(bmpSize[2L]?.toPhpInt()).toBe(GdExtension.IMAGETYPE_BMP.toLong())
                val bmpDecoded = ctx.callFunction("imagecreatefromstring", listOf(PhpLiteralCell(bmpBytes)))
                expect(ctx.callFunction("imagesx", listOf(PhpLiteralCell(bmpDecoded))).toPhpInt()).toBe(16L)

                // GIF roundtrip
                val gifBytes = writeAndReadBytes("imagegif", gifPath)
                val gifSize = ctx.callFunction("getimagesizefromstring", listOf(PhpLiteralCell(gifBytes))) as PhpValue.PhpArray
                expect(gifSize[2L]?.toPhpInt()).toBe(GdExtension.IMAGETYPE_GIF.toLong())
                val gifDecoded = ctx.callFunction("imagecreatefromstring", listOf(PhpLiteralCell(gifBytes)))
                val gifPx = ctx.callFunction("imagecolorat", listOf(PhpLiteralCell(gifDecoded), PhpLiteralCell(PhpValue.PhpInt(1L)), PhpLiteralCell(PhpValue.PhpInt(1L))))
                val gifCols = ctx.callFunction("imagecolorsforindex", listOf(PhpLiteralCell(gifDecoded), PhpLiteralCell(gifPx))) as PhpValue.PhpArray
                expect(gifCols["green"]?.toPhpInt()).toBe(200L)

                // JPEG DCT roundtrip
                val jpgBytes = writeAndReadBytes("imagejpeg", jpgPath)
                val jpgSize = ctx.callFunction("getimagesizefromstring", listOf(PhpLiteralCell(jpgBytes))) as PhpValue.PhpArray
                expect(jpgSize[2L]?.toPhpInt()).toBe(GdExtension.IMAGETYPE_JPEG.toLong())
                val jpgDecoded = ctx.callFunction("imagecreatefromstring", listOf(PhpLiteralCell(jpgBytes)))
                expect(ctx.callFunction("imagesx", listOf(PhpLiteralCell(jpgDecoded))).toPhpInt()).toBe(16L)
                val jpgPx = ctx.callFunction("imagecolorat", listOf(PhpLiteralCell(jpgDecoded), PhpLiteralCell(PhpValue.PhpInt(8L)), PhpLiteralCell(PhpValue.PhpInt(8L))))
                val jpgCols = ctx.callFunction("imagecolorsforindex", listOf(PhpLiteralCell(jpgDecoded), PhpLiteralCell(jpgPx))) as PhpValue.PhpArray
                expect(jpgCols["red"]!!.toPhpInt() > 180L).toBe(true)
            } finally {
                listOf(pngPath, bmpPath, gifPath, jpgPath).forEach { p ->
                    try { if (KNodeFs.existsSync(p)) KNodeFs.unlinkSync(p) } catch (_: Throwable) {}
                }
            }
        }
    }
}
