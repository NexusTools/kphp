package com.nexustools.kphp.extensions.gd

import com.nexustools.knode.buffer.KNodeBuffer
import com.nexustools.knode.modules.fs.KNodeFs
import com.nexustools.kphp.abi.KphpAbiValue
import com.nexustools.kphp.abi.KphpExtensionDescriptor
import com.nexustools.kphp.abi.KphpExtensionProvider
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.runtime.PhpClassMeta
import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpError
import com.nexustools.kphp.runtime.PhpExitSignal
import com.nexustools.kphp.runtime.PhpExtension
import com.nexustools.kphp.runtime.PhpFunction
import com.nexustools.kphp.runtime.PhpLiteralCell
import com.nexustools.kphp.runtime.PhpValue
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs

/**
 * PHP `gd` extension providing genuine RGBA pixel buffers, drawing primitives, resampling/crop/rotate,
 * filters, and pure-Kotlin PNG, BMP, GIF, and baseline JPEG encoders/decoders.
 */
class GdExtension : PhpExtension(), KphpExtensionProvider {
    override val name: String = "gd"

    override val descriptor: KphpExtensionDescriptor = KphpExtensionDescriptor(
        name = "gd",
        version = PhpEngine.VERSION,
        description = "Pure-Kotlin GD2 raster image manipulation and PNG/JPEG/GIF/BMP codecs"
    )

    companion object {
        const val IMG_GIF = 1
        const val IMG_JPG = 2
        const val IMG_JPEG = 2
        const val IMG_PNG = 4
        const val IMG_WBMP = 8
        const val IMG_XPM = 16
        const val IMG_WEBP = 32
        const val IMG_BMP = 64

        const val IMAGETYPE_GIF = 1
        const val IMAGETYPE_JPEG = 2
        const val IMAGETYPE_PNG = 3
        const val IMAGETYPE_BMP = 6
    }

    override fun register(registrar: KphpExtensionRegistrar) {
        registrar.registerExtensionMetadata(descriptor)
        val engine = registrar.runtimeEngineHandle as? PhpEngine
        if (engine != null) {
            engine.registerExtension(this)
            return
        }
        val initEngine = PhpEngine()
        try {
            onInit(initEngine)
        } finally {
            initEngine.close()
        }
        for ((k, v) in constants) {
            when (v) {
                PhpValue.PhpNull -> registrar.registerConstantNull(k)
                is PhpValue.PhpBool -> registrar.registerConstantBool(k, v.value)
                is PhpValue.PhpInt -> registrar.registerConstantInt(k, v.value)
                is PhpValue.PhpFloat -> registrar.registerConstantFloat(k, v.value)
                is PhpValue.PhpString -> {
                    val b = v.asBytes()
                    if (b.any { it == 0.toByte() } || !KphpAbiValue.isValidUtf8(b)) registrar.registerConstantBytes(k, b)
                    else registrar.registerConstantString(k, v.asUtf8String())
                }
                else -> registrar.registerConstantString(k, v.toPhpString())
            }
        }
        var fallbackEngine: PhpEngine? = null
        var fallbackCtx: PhpContext? = null
        registrar.registerShutdownHook {
            fallbackCtx?.close()
            fallbackCtx = null
            fallbackEngine?.close()
            fallbackEngine = null
        }
        for ((_, fn) in functions) {
            registrar.registerFunction(fn.name, fn.astOptimizer) { callCtx, abiArgs ->
                val activeCtx = (callCtx.runtimeContextHandle as? PhpContext) ?: run {
                    val eng = fallbackEngine ?: PhpEngine().also {
                        it.registerExtension(this)
                        fallbackEngine = it
                    }
                    fallbackCtx ?: eng.createContext().also { fallbackCtx = it }
                }
                val refs = abiArgs.map { arg ->
                    val pv = when (arg) {
                        KphpAbiValue.Null -> PhpValue.PhpNull
                        is KphpAbiValue.Bool -> PhpValue.PhpBool.of(arg.value)
                        is KphpAbiValue.IntVal -> PhpValue.PhpInt(arg.value)
                        is KphpAbiValue.FloatVal -> PhpValue.PhpFloat(arg.value)
                        is KphpAbiValue.Str -> PhpValue.PhpString.fromString(arg.value)
                        is KphpAbiValue.Bytes -> PhpValue.PhpString.fromBytes(arg.value)
                    }
                    PhpLiteralCell(pv)
                }
                when (val res = fn.invoke(activeCtx, refs)) {
                    PhpValue.PhpNull -> KphpAbiValue.Null
                    is PhpValue.PhpBool -> KphpAbiValue.Bool(res.value)
                    is PhpValue.PhpInt -> KphpAbiValue.IntVal(res.value)
                    is PhpValue.PhpFloat -> KphpAbiValue.FloatVal(res.value)
                    is PhpValue.PhpString -> {
                        val b = res.asBytes()
                        if (b.any { it == 0.toByte() } || !KphpAbiValue.isValidUtf8(b)) KphpAbiValue.Bytes(b) else KphpAbiValue.Str(res.asUtf8String())
                    }
                    else -> KphpAbiValue.Str(res.toPhpString(activeCtx))
                }
            }
        }
    }

    override fun onInit(engine: PhpEngine) {
        registerConstant("IMG_GIF", PhpValue.PhpInt(IMG_GIF.toLong()))
        registerConstant("IMG_JPG", PhpValue.PhpInt(IMG_JPG.toLong()))
        registerConstant("IMG_JPEG", PhpValue.PhpInt(IMG_JPEG.toLong()))
        registerConstant("IMG_PNG", PhpValue.PhpInt(IMG_PNG.toLong()))
        registerConstant("IMG_WBMP", PhpValue.PhpInt(IMG_WBMP.toLong()))
        registerConstant("IMG_XPM", PhpValue.PhpInt(IMG_XPM.toLong()))
        registerConstant("IMG_WEBP", PhpValue.PhpInt(IMG_WEBP.toLong()))
        registerConstant("IMG_BMP", PhpValue.PhpInt(IMG_BMP.toLong()))

        registerConstant("IMAGETYPE_GIF", PhpValue.PhpInt(IMAGETYPE_GIF.toLong()))
        registerConstant("IMAGETYPE_JPEG", PhpValue.PhpInt(IMAGETYPE_JPEG.toLong()))
        registerConstant("IMAGETYPE_PNG", PhpValue.PhpInt(IMAGETYPE_PNG.toLong()))
        registerConstant("IMAGETYPE_BMP", PhpValue.PhpInt(IMAGETYPE_BMP.toLong()))

        registerConstant("IMG_FILTER_NEGATE", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_NEGATE.toLong()))
        registerConstant("IMG_FILTER_GRAYSCALE", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_GRAYSCALE.toLong()))
        registerConstant("IMG_FILTER_BRIGHTNESS", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_BRIGHTNESS.toLong()))
        registerConstant("IMG_FILTER_CONTRAST", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_CONTRAST.toLong()))
        registerConstant("IMG_FILTER_COLORIZE", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_COLORIZE.toLong()))
        registerConstant("IMG_FILTER_EDGEDETECT", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_EDGEDETECT.toLong()))
        registerConstant("IMG_FILTER_EMBOSS", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_EMBOSS.toLong()))
        registerConstant("IMG_FILTER_GAUSSIAN_BLUR", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_GAUSSIAN_BLUR.toLong()))
        registerConstant("IMG_FILTER_SELECTIVE_BLUR", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_SELECTIVE_BLUR.toLong()))
        registerConstant("IMG_FILTER_MEAN_REMOVAL", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_MEAN_REMOVAL.toLong()))
        registerConstant("IMG_FILTER_SMOOTH", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_SMOOTH.toLong()))
        registerConstant("IMG_FILTER_PIXELATE", PhpValue.PhpInt(GdDrawingOps.IMG_FILTER_PIXELATE.toLong()))

        registerConstant("IMG_FLIP_HORIZONTAL", PhpValue.PhpInt(GdDrawingOps.IMG_FLIP_HORIZONTAL.toLong()))
        registerConstant("IMG_FLIP_VERTICAL", PhpValue.PhpInt(GdDrawingOps.IMG_FLIP_VERTICAL.toLong()))
        registerConstant("IMG_FLIP_BOTH", PhpValue.PhpInt(GdDrawingOps.IMG_FLIP_BOTH.toLong()))

        val gdImageMeta = PhpClassMeta("GdImage")
        registerClass(gdImageMeta)

        fun wrapBuffer(ctx: PhpContext, buf: GdImageBuffer): PhpValue.PhpObject =
            PhpValue.PhpObject(gdImageMeta, ctx, buf)

        fun unwrapBuffer(arg: PhpValue?): GdImageBuffer? {
            val buf = (arg as? PhpValue.PhpObject)?.nativeData as? GdImageBuffer ?: return null
            return if (buf.destroyed) null else buf
        }

        registerFunction("gd_info", PhpFunction("gd_info") { _, _ ->
            PhpValue.PhpArray.assocOf(
                "GD Version" to PhpValue.PhpString.fromString("2.3.3-kphp"),
                "FreeType Support" to PhpValue.PhpBool.FALSE,
                "GIF Read Support" to PhpValue.PhpBool.TRUE,
                "GIF Create Support" to PhpValue.PhpBool.TRUE,
                "JPEG Support" to PhpValue.PhpBool.TRUE,
                "PNG Support" to PhpValue.PhpBool.TRUE,
                "BMP Support" to PhpValue.PhpBool.TRUE,
                "WebP Support" to PhpValue.PhpBool.FALSE
            )
        })

        registerFunction("imagetypes", PhpFunction("imagetypes") { _, _ ->
            PhpValue.PhpInt((IMG_GIF or IMG_JPG or IMG_PNG or IMG_BMP).toLong())
        })

        registerFunction("imagecreatetruecolor", PhpFunction("imagecreatetruecolor") { ctx, args ->
            val w = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
            val h = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            if (w <= 0 || h <= 0) return@PhpFunction PhpValue.PhpBool.FALSE
            wrapBuffer(ctx, GdImageBuffer(w, h, isTrueColor = true))
        })

        registerFunction("imagecreate", PhpFunction("imagecreate") { ctx, args ->
            val w = args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 0
            val h = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            if (w <= 0 || h <= 0) return@PhpFunction PhpValue.PhpBool.FALSE
            wrapBuffer(ctx, GdImageBuffer(w, h, isTrueColor = false))
        })

        registerFunction("imagedestroy", PhpFunction("imagedestroy") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            buf.destroyed = true
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagesx", PhpFunction("imagesx") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpInt(buf.width.toLong())
        })

        registerFunction("imagesy", PhpFunction("imagesy") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpInt(buf.height.toLong())
        })

        registerFunction("imageistruecolor", PhpFunction("imageistruecolor") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpBool.of(buf.isTrueColor)
        })

        registerFunction("imagecolorallocate", PhpFunction("imagecolorallocate") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val r = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val g = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val b = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
            val c = GdImageBuffer.packGdColor(r, g, b, 0)
            if (!buf.isTrueColor && buf.palette.isEmpty()) {
                buf.pixels.fill(c)
            }
            buf.palette.add(c)
            PhpValue.PhpInt(c.toLong())
        })

        registerFunction("imagecolorallocatealpha", PhpFunction("imagecolorallocatealpha") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val r = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val g = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val b = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
            val a = args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0
            val c = GdImageBuffer.packGdColor(r, g, b, a)
            buf.palette.add(c)
            PhpValue.PhpInt(c.toLong())
        })

        registerFunction("imagecolorclosest", PhpFunction("imagecolorclosest") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val r = (args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0).coerceIn(0, 255)
            val g = (args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0).coerceIn(0, 255)
            val b = (args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0).coerceIn(0, 255)
            if (buf.palette.isEmpty()) return@PhpFunction PhpValue.PhpInt(GdImageBuffer.packGdColor(r, g, b, 0).toLong())
            var best = buf.palette[0]
            var bestDist = Int.MAX_VALUE
            for (c in buf.palette) {
                val dr = r - ((c ushr 16) and 0xFF)
                val dg = g - ((c ushr 8) and 0xFF)
                val db = b - (c and 0xFF)
                val d = dr * dr + dg * dg + db * db
                if (d < bestDist) { bestDist = d; best = c }
            }
            PhpValue.PhpInt(best.toLong())
        })

        registerFunction("imagecolorexact", PhpFunction("imagecolorexact") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpInt(-1L)
            val r = (args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0).coerceIn(0, 255)
            val g = (args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0).coerceIn(0, 255)
            val b = (args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0).coerceIn(0, 255)
            val target = GdImageBuffer.packGdColor(r, g, b, 0)
            if (target in buf.palette) PhpValue.PhpInt(target.toLong()) else PhpValue.PhpInt(-1L)
        })

        registerFunction("imagecolortransparent", PhpFunction("imagecolortransparent") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpInt(-1L)
            val colArg = args.getOrNull(1)?.get()
            if (colArg != null && colArg !is PhpValue.PhpNull) {
                buf.transparentColor = colArg.toPhpInt().toInt()
            }
            PhpValue.PhpInt(buf.transparentColor.toLong())
        })

        registerFunction("imagealphablending", PhpFunction("imagealphablending") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            buf.alphaBlending = args.getOrNull(1)?.get()?.isTruthy() == true
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagesavealpha", PhpFunction("imagesavealpha") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            buf.saveAlpha = args.getOrNull(1)?.get()?.isTruthy() == true
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagesetpixel", PhpFunction("imagesetpixel") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val x = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val y = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val color = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
            buf.drawPixel(x, y, color)
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagecolorat", PhpFunction("imagecolorat") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val x = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            val y = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            if (!buf.inBounds(x, y)) return@PhpFunction PhpValue.PhpBool.FALSE
            PhpValue.PhpInt(buf.getRawPixel(x, y).toLong())
        })

        registerFunction("imagecolorsforindex", PhpFunction("imagecolorsforindex") { _, args ->
            val c = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0
            PhpValue.PhpArray.assocOf(
                "red" to PhpValue.PhpInt(((c ushr 16) and 0xFF).toLong()),
                "green" to PhpValue.PhpInt(((c ushr 8) and 0xFF).toLong()),
                "blue" to PhpValue.PhpInt((c and 0xFF).toLong()),
                "alpha" to PhpValue.PhpInt(((c ushr 24) and 0x7F).toLong())
            )
        })

        registerFunction("imageline", PhpFunction("imageline") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.drawLine(
                buf,
                args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagerectangle", PhpFunction("imagerectangle") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.drawRect(
                buf,
                args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagefilledrectangle", PhpFunction("imagefilledrectangle") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.fillRect(
                buf,
                args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imageellipse", PhpFunction("imageellipse") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.drawEllipse(
                buf,
                args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagefilledellipse", PhpFunction("imagefilledellipse") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.fillEllipse(
                buf,
                args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagearc", PhpFunction("imagearc") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.drawArc(
                buf,
                args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(6)?.get()?.toPhpInt()?.toInt() ?: 360,
                args.getOrNull(7)?.get()?.toPhpInt()?.toInt() ?: 0
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagepolygon", PhpFunction("imagepolygon") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val ptsArr = args.getOrNull(1)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val color = (args.getOrNull(3)?.get() ?: args.getOrNull(2)?.get())?.toPhpInt()?.toInt() ?: 0
            GdDrawingOps.drawPolygon(buf, parsePolygonPoints(ptsArr), color)
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagefilledpolygon", PhpFunction("imagefilledpolygon") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val ptsArr = args.getOrNull(1)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val color = (args.getOrNull(3)?.get() ?: args.getOrNull(2)?.get())?.toPhpInt()?.toInt() ?: 0
            GdDrawingOps.fillPolygon(buf, parsePolygonPoints(ptsArr), color)
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagefill", PhpFunction("imagefill") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.floodFill(
                buf,
                args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagefilltoborder", PhpFunction("imagefilltoborder") { _, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.floodFillToBorder(
                buf,
                args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagefontwidth", PhpFunction("imagefontwidth") { _, args ->
            PhpValue.PhpInt(GdDrawingOps.fontWidth(args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 1).toLong())
        })

        registerFunction("imagefontheight", PhpFunction("imagefontheight") { _, args ->
            PhpValue.PhpInt(GdDrawingOps.fontHeight(args.getOrNull(0)?.get()?.toPhpInt()?.toInt() ?: 1).toLong())
        })

        registerFunction("imagechar", PhpFunction("imagechar") { ctx, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val font = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 1
            val x = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val y = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
            val ch = args.getOrNull(4)?.get()?.toPhpString(ctx)?.firstOrNull() ?: ' '
            val color = args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0
            GdDrawingOps.drawChar(buf, font, x, y, ch, color)
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagestring", PhpFunction("imagestring") { ctx, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val font = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 1
            val x = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val y = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
            val str = args.getOrNull(4)?.get()?.toPhpString(ctx) ?: ""
            val color = args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0
            GdDrawingOps.drawString(buf, font, x, y, str, color)
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagestringup", PhpFunction("imagestringup") { ctx, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val font = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: 1
            val x = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val y = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
            val str = args.getOrNull(4)?.get()?.toPhpString(ctx) ?: ""
            val color = args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0
            GdDrawingOps.drawStringUp(buf, font, x, y, str, color)
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagecopy", PhpFunction("imagecopy") { _, args ->
            val dst = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val src = unwrapBuffer(args.getOrNull(1)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.copy(
                dst, src,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(6)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(7)?.get()?.toPhpInt()?.toInt() ?: 0
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagecopymerge", PhpFunction("imagecopymerge") { _, args ->
            val dst = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val src = unwrapBuffer(args.getOrNull(1)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.copyMerge(
                dst, src,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(6)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(7)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(8)?.get()?.toPhpInt()?.toInt() ?: 100
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagecopyresampled", PhpFunction("imagecopyresampled") { _, args ->
            val dst = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val src = unwrapBuffer(args.getOrNull(1)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.copyResampled(
                dst, src,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(6)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(7)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(8)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(9)?.get()?.toPhpInt()?.toInt() ?: 0
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagecopyresized", PhpFunction("imagecopyresized") { _, args ->
            val dst = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val src = unwrapBuffer(args.getOrNull(1)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            GdDrawingOps.copyResized(
                dst, src,
                args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(6)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(7)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(8)?.get()?.toPhpInt()?.toInt() ?: 0,
                args.getOrNull(9)?.get()?.toPhpInt()?.toInt() ?: 0
            )
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagescale", PhpFunction("imagescale") { ctx, args ->
            val src = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val newW = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val rawH = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: -1
            val newH = if (rawH < 0) ((newW.toDouble() * src.height) / src.width).toInt().coerceAtLeast(1) else rawH
            val dst = GdImageBuffer(newW, newH, isTrueColor = true)
            dst.saveAlpha = src.saveAlpha
            GdDrawingOps.copyResampled(dst, src, 0, 0, 0, 0, newW, newH, src.width, src.height)
            wrapBuffer(ctx, dst)
        })

        registerFunction("imagecrop", PhpFunction("imagecrop") { ctx, args ->
            val src = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val rect = args.getOrNull(1)?.get() as? PhpValue.PhpArray ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val x = rect["x"]?.toPhpInt()?.toInt() ?: 0
            val y = rect["y"]?.toPhpInt()?.toInt() ?: 0
            val w = rect["width"]?.toPhpInt()?.toInt() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val h = rect["height"]?.toPhpInt()?.toInt() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            if (w <= 0 || h <= 0) return@PhpFunction PhpValue.PhpBool.FALSE
            wrapBuffer(ctx, GdDrawingOps.crop(src, x, y, w, h))
        })

        registerFunction("imagerotate", PhpFunction("imagerotate") { ctx, args ->
            val src = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val angle = args.getOrNull(1)?.get()?.toPhpFloat() ?: 0.0
            val bg = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            wrapBuffer(ctx, GdDrawingOps.rotate(src, angle, bg))
        })

        registerFunction("imageflip", PhpFunction("imageflip") { _, args ->
            val src = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val mode = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: GdDrawingOps.IMG_FLIP_HORIZONTAL
            GdDrawingOps.flip(src, mode)
            PhpValue.PhpBool.TRUE
        })

        registerFunction("imagefilter", PhpFunction("imagefilter") { _, args ->
            val src = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val filter = args.getOrNull(1)?.get()?.toPhpInt()?.toInt() ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val a1 = args.getOrNull(2)?.get()?.toPhpInt()?.toInt() ?: 0
            val a2 = args.getOrNull(3)?.get()?.toPhpInt()?.toInt() ?: 0
            val a3 = args.getOrNull(4)?.get()?.toPhpInt()?.toInt() ?: 0
            val a4 = args.getOrNull(5)?.get()?.toPhpInt()?.toInt() ?: 0
            PhpValue.PhpBool.of(GdDrawingOps.applyFilter(src, filter, a1, a2, a3, a4))
        })

        registerFunction("imagepng", PhpFunction("imagepng") { ctx, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            emitImageBytes(ctx, args.getOrNull(1)?.get(), GdPngCodec.encode(buf))
        })

        registerFunction("imagejpeg", PhpFunction("imagejpeg") { ctx, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val quality = args.getOrNull(2)?.get()?.takeIf { it !is PhpValue.PhpNull }?.toPhpInt()?.toInt() ?: 75
            emitImageBytes(ctx, args.getOrNull(1)?.get(), GdJpegCodec.encode(buf, quality))
        })

        registerFunction("imagegif", PhpFunction("imagegif") { ctx, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            emitImageBytes(ctx, args.getOrNull(1)?.get(), GdGifCodec.encode(buf))
        })

        registerFunction("imagebmp", PhpFunction("imagebmp") { ctx, args ->
            val buf = unwrapBuffer(args.getOrNull(0)?.get()) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            emitImageBytes(ctx, args.getOrNull(1)?.get(), GdBmpCodec.encode(buf))
        })

        registerFunction("imagecreatefrompng", PhpFunction("imagecreatefrompng") { ctx, args ->
            loadImageFromFile(ctx, args.getOrNull(0)?.get()?.toPhpString(ctx) ?: "") { GdPngCodec.decode(it) }?.let { wrapBuffer(ctx, it) }
                ?: PhpValue.PhpBool.FALSE
        })

        registerFunction("imagecreatefromjpeg", PhpFunction("imagecreatefromjpeg") { ctx, args ->
            loadImageFromFile(ctx, args.getOrNull(0)?.get()?.toPhpString(ctx) ?: "") { GdJpegCodec.decode(it) }?.let { wrapBuffer(ctx, it) }
                ?: PhpValue.PhpBool.FALSE
        })

        registerFunction("imagecreatefromgif", PhpFunction("imagecreatefromgif") { ctx, args ->
            loadImageFromFile(ctx, args.getOrNull(0)?.get()?.toPhpString(ctx) ?: "") { GdGifCodec.decode(it) }?.let { wrapBuffer(ctx, it) }
                ?: PhpValue.PhpBool.FALSE
        })

        registerFunction("imagecreatefrombmp", PhpFunction("imagecreatefrombmp") { ctx, args ->
            loadImageFromFile(ctx, args.getOrNull(0)?.get()?.toPhpString(ctx) ?: "") { GdBmpCodec.decode(it) }?.let { wrapBuffer(ctx, it) }
                ?: PhpValue.PhpBool.FALSE
        })

        registerFunction("imagecreatefromstring", PhpFunction("imagecreatefromstring") { ctx, args ->
            val bytes = (args.getOrNull(0)?.get() ?: return@PhpFunction PhpValue.PhpBool.FALSE).toPhpBytes()
            val decoded = try {
                when {
                    GdPngCodec.isPng(bytes) -> GdPngCodec.decode(bytes)
                    GdJpegCodec.isJpeg(bytes) -> GdJpegCodec.decode(bytes)
                    GdGifCodec.isGif(bytes) -> GdGifCodec.decode(bytes)
                    GdBmpCodec.isBmp(bytes) -> GdBmpCodec.decode(bytes)
                    else -> null
                }
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                null
            }
            if (decoded != null) wrapBuffer(ctx, decoded) else PhpValue.PhpBool.FALSE
        })

        registerFunction("getimagesize", PhpFunction("getimagesize") { ctx, args ->
            val rawPath = args.getOrNull(0)?.get()?.toPhpString(ctx) ?: return@PhpFunction PhpValue.PhpBool.FALSE
            val bytes = try {
                KNodeFs.readFileSync(ctx.resolveFilePath(rawPath)).toByteArray()
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                return@PhpFunction PhpValue.PhpBool.FALSE
            }
            probeImageSizeArray(bytes, args.getOrNull(1))
        })

        registerFunction("getimagesizefromstring", PhpFunction("getimagesizefromstring") { _, args ->
            val bytes = (args.getOrNull(0)?.get() ?: return@PhpFunction PhpValue.PhpBool.FALSE).toPhpBytes()
            probeImageSizeArray(bytes, args.getOrNull(1))
        })
    }

    private fun parsePolygonPoints(arr: PhpValue.PhpArray): List<Pair<Int, Int>> {
        val vals = arr.values()
        val pts = mutableListOf<Pair<Int, Int>>()
        var i = 0
        while (i + 1 < vals.size) {
            pts.add(vals[i].toPhpInt().toInt() to vals[i + 1].toPhpInt().toInt())
            i += 2
        }
        return pts
    }

    private fun emitImageBytes(ctx: PhpContext, fileArg: PhpValue?, bytes: ByteArray): PhpValue.PhpBool {
        if (fileArg != null && fileArg !is PhpValue.PhpNull) {
            val target = ctx.resolveFilePath(fileArg.toPhpString(ctx))
            return try {
                KNodeFs.writeFileSync(target, KNodeBuffer.wrap(bytes), 0b110100100)
                PhpValue.PhpBool.TRUE
            } catch (t: Throwable) {
                if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
                ctx.triggerError("GD image write failed: ${t.message}", PhpError.E_WARNING)
                PhpValue.PhpBool.FALSE
            }
        }
        ctx.echo(PhpValue.PhpString.fromBytes(bytes))
        return PhpValue.PhpBool.TRUE
    }

    private fun loadImageFromFile(ctx: PhpContext, rawPath: String, decoder: (ByteArray) -> GdImageBuffer): GdImageBuffer? {
        return try {
            val bytes = KNodeFs.readFileSync(ctx.resolveFilePath(rawPath)).toByteArray()
            decoder(bytes)
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error || t is PhpExitSignal) throw t
            ctx.triggerError("Failed to open image '$rawPath': ${t.message}", PhpError.E_WARNING)
            null
        }
    }

    private fun probeImageSizeArray(bytes: ByteArray, infoRef: com.nexustools.kphp.runtime.PhpReference?): PhpValue {
        val detected: Triple<Int, Int, Pair<Int, String>>? = when {
            GdPngCodec.isPng(bytes) -> GdPngCodec.probeSize(bytes)?.let { Triple(it.first, it.second, IMAGETYPE_PNG to "image/png") }
            GdJpegCodec.isJpeg(bytes) -> GdJpegCodec.probeSize(bytes)?.let { Triple(it.first, it.second, IMAGETYPE_JPEG to "image/jpeg") }
            GdGifCodec.isGif(bytes) -> GdGifCodec.probeSize(bytes)?.let { Triple(it.first, it.second, IMAGETYPE_GIF to "image/gif") }
            GdBmpCodec.isBmp(bytes) -> GdBmpCodec.probeSize(bytes)?.let { Triple(it.first, it.second, IMAGETYPE_BMP to "image/bmp") }
            else -> null
        }
        if (detected == null) return PhpValue.PhpBool.FALSE
        val (w, h, typeInfo) = detected
        val (imgType, mime) = typeInfo
        infoRef?.let { ref ->
            val infoArr = PhpValue.PhpArray()
            if (imgType == IMAGETYPE_JPEG) {
                for ((markerKey, payload) in GdJpegCodec.probeAppMarkers(bytes)) {
                    infoArr[markerKey] = PhpValue.PhpString.fromBytes(payload)
                }
            }
            ref.set(infoArr)
        }
        return PhpValue.PhpArray().apply {
            set(0L, PhpValue.PhpInt(w.toLong()))
            set(1L, PhpValue.PhpInt(h.toLong()))
            set(2L, PhpValue.PhpInt(imgType.toLong()))
            set(3L, PhpValue.PhpString.fromString("width=\"$w\" height=\"$h\""))
            set("bits", PhpValue.PhpInt(8L))
            set("channels", PhpValue.PhpInt(if (imgType == IMAGETYPE_JPEG) 3L else 4L))
            set("mime", PhpValue.PhpString.fromString(mime))
        }
    }
}
