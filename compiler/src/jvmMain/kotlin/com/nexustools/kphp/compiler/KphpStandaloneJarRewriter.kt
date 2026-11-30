package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoBasicBlock
import com.nexustools.jitdynamo.ir.DynamoClassDecl
import com.nexustools.jitdynamo.ir.DynamoConstantPool
import com.nexustools.jitdynamo.ir.DynamoConstructorDecl
import com.nexustools.jitdynamo.ir.DynamoEnumDecl
import com.nexustools.jitdynamo.ir.DynamoFunctionDecl
import com.nexustools.jitdynamo.ir.DynamoInstruction
import com.nexustools.jitdynamo.ir.DynamoMethodDecl
import com.nexustools.jitdynamo.ir.DynamoModule
import com.nexustools.jitdynamo.ir.DynamoNamespaceDecl
import com.nexustools.jitdynamo.ir.DynamoOpcode
import com.nexustools.jitdynamo.ir.DynamoType

/**
 * Rewrites `CONST_BYTES`, `LOAD_PRECOMPILED_OBJECT`, `LOAD_FORMAT_TEMPLATE`, and
 * `LOAD_PRECOMPILED_REGEX` instructions inside a [DynamoModule] into portable `CONST_STR`
 * plus [KphpIntrinsicOp] hook calls so standalone emitted JAR bundles run cleanly via
 * `URLClassLoader` without requiring `JvmHooksContext.getModuleContext(callerClass)`.
 */
object KphpStandaloneJarRewriter {
    fun needsRewrite(module: DynamoModule): Boolean =
        module.allFunctions().any { fnHasPoolOpcodes(it) }

    fun rewrite(module: DynamoModule): DynamoModule {
        if (!needsRewrite(module)) return module
        return module.copy(
            topLevelInit = module.topLevelInit?.let(::rewriteFunction),
            functions = module.functions.map(::rewriteFunction),
            classes = module.classes.map(::rewriteClass),
            enums = module.enums.map(::rewriteEnum),
            namespaces = module.namespaces.map(::rewriteNamespace)
        )
    }

    private fun fnHasPoolOpcodes(fn: DynamoFunctionDecl): Boolean {
        for (block in fn.blocks) {
            for (ins in block.instructions) {
                when (ins.opcode) {
                    DynamoOpcode.CONST_BYTES,
                    DynamoOpcode.LOAD_PRECOMPILED_OBJECT,
                    DynamoOpcode.LOAD_FORMAT_TEMPLATE,
                    DynamoOpcode.LOAD_PRECOMPILED_REGEX -> return true
                    else -> Unit
                }
            }
        }
        return fn.nestedFunctions.any(::fnHasPoolOpcodes)
    }

    private fun rewriteNamespace(ns: DynamoNamespaceDecl): DynamoNamespaceDecl = ns.copy(
        namespaces = ns.namespaces.map(::rewriteNamespace),
        classes = ns.classes.map(::rewriteClass),
        enums = ns.enums.map(::rewriteEnum),
        functions = ns.functions.map(::rewriteFunction)
    )

    private fun rewriteClass(cls: DynamoClassDecl): DynamoClassDecl = cls.copy(
        constructors = cls.constructors.map { it.copy(function = rewriteFunction(it.function)) },
        methods = cls.methods.map { rewriteMethod(it) },
        staticMethods = cls.staticMethods.map { rewriteMethod(it) },
        nestedClasses = cls.nestedClasses.map(::rewriteClass)
    )

    private fun rewriteEnum(en: DynamoEnumDecl): DynamoEnumDecl = en.copy(
        methods = en.methods.map(::rewriteMethod),
        staticMethods = en.staticMethods.map(::rewriteMethod)
    )

    private fun rewriteMethod(m: DynamoMethodDecl): DynamoMethodDecl =
        m.copy(function = rewriteFunction(m.function))

    private fun rewriteFunction(fn: DynamoFunctionDecl): DynamoFunctionDecl {
        val nestedRewritten = fn.nestedFunctions.map(::rewriteFunction)
        if (!fnHasPoolOpcodes(fn.copy(nestedFunctions = emptyList()))) {
            return if (nestedRewritten == fn.nestedFunctions) fn else fn.copy(nestedFunctions = nestedRewritten)
        }

        val ints = fn.constantPool.ints.toMutableList()
        val strings = fn.constantPool.strings.toMutableList()
        val symbols = fn.constantPool.symbols.toMutableList()
        val intMap = LinkedHashMap<Long, Int>().apply {
            for (i in ints.indices) put(ints[i], i)
        }
        val strMap = LinkedHashMap<String, Int>().apply {
            for (i in strings.indices) put(strings[i], i)
        }
        val symMap = LinkedHashMap<String, Int>().apply {
            for (i in symbols.indices) put(symbols[i], i)
        }
        val regTypes = fn.registerTypes.toMutableList()

        fun allocReg(type: DynamoType): Int {
            val id = regTypes.size
            regTypes.add(type)
            return id
        }

        fun internInt(v: Long): Int = intMap.getOrPut(v) {
            ints.add(v)
            ints.size - 1
        }

        fun internStr(s: String): Int = strMap.getOrPut(s) {
            strings.add(s)
            strings.size - 1
        }

        fun internSym(s: String): Int = symMap.getOrPut(s) {
            symbols.add(s)
            symbols.size - 1
        }

        fun emitHookCall(out: MutableList<DynamoInstruction>, dst: Int, op: KphpIntrinsicOp, argStr: String, line: Int) {
            val opReg = allocReg(DynamoType.I64)
            out.add(DynamoInstruction(opcode = DynamoOpcode.CONST_I64, dst = opReg, constIndex = internInt(op.code.toLong()), line = line))
            val strReg = allocReg(DynamoType.Str)
            out.add(DynamoInstruction(opcode = DynamoOpcode.CONST_STR, dst = strReg, constIndex = internStr(argStr), line = line))
            out.add(
                DynamoInstruction(
                    opcode = DynamoOpcode.CALL_DIRECT,
                    dst = dst,
                    symbolIndex = internSym(KphpIntrinsicOp.CODE_SYMBOL),
                    argRegs = intArrayOf(opReg, strReg),
                    line = line
                )
            )
        }

        val newBlocks = fn.blocks.map { block ->
            val rewrittenIns = ArrayList<DynamoInstruction>(block.instructions.size)
            for (ins in block.instructions) {
                when (ins.opcode) {
                    DynamoOpcode.CONST_BYTES -> {
                        val bytes = fn.constantPool.byteBlobs[ins.constIndex]
                        val encoded = KphpStandaloneArtifactCodec.encodeBytesLatin1(bytes)
                        emitHookCall(rewrittenIns, ins.dst, KphpIntrinsicOp.JAR_DECODE_BYTES, encoded, ins.line)
                    }
                    DynamoOpcode.LOAD_PRECOMPILED_OBJECT -> {
                        val desc = fn.constantPool.precompiledArtifacts[ins.constIndex]
                        val encoded = KphpStandaloneArtifactCodec.encodeArtifact(desc)
                        emitHookCall(rewrittenIns, ins.dst, KphpIntrinsicOp.JAR_ARTIFACT, encoded, ins.line)
                    }
                    DynamoOpcode.LOAD_FORMAT_TEMPLATE -> {
                        val tpl = fn.constantPool.formatTemplates[ins.constIndex]
                        val encoded = KphpStandaloneArtifactCodec.encodeFormatTemplate(tpl)
                        emitHookCall(rewrittenIns, ins.dst, KphpIntrinsicOp.JAR_FORMAT_TEMPLATE, encoded, ins.line)
                    }
                    DynamoOpcode.LOAD_PRECOMPILED_REGEX -> {
                        val rx = fn.constantPool.regexDescriptors[ins.constIndex]
                        val encoded = KphpStandaloneArtifactCodec.encodeRegex(rx)
                        emitHookCall(rewrittenIns, ins.dst, KphpIntrinsicOp.JAR_REGEX, encoded, ins.line)
                    }
                    else -> rewrittenIns.add(ins)
                }
            }
            block.copy(instructions = rewrittenIns)
        }

        val newPool = DynamoConstantPool(
            ints = ints.toLongArray(),
            doubles = fn.constantPool.doubles,
            strings = strings.toTypedArray(),
            symbols = symbols.toTypedArray(),
            byteBlobs = fn.constantPool.byteBlobs,
            regexDescriptors = fn.constantPool.regexDescriptors,
            formatTemplates = fn.constantPool.formatTemplates,
            precompiledArtifacts = fn.constantPool.precompiledArtifacts
        )
        return fn.copy(
            blocks = newBlocks,
            registerCount = regTypes.size,
            registerTypes = regTypes,
            constantPool = newPool,
            nestedFunctions = nestedRewritten
        )
    }
}
