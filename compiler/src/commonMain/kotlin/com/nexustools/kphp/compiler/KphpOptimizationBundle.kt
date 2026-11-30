package com.nexustools.kphp.compiler

import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoOptimizationLevel
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicEvaluator
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.kphp.abi.KphpArtifactMaterializer
import com.nexustools.kphp.abi.KphpAstOptimizationPass
import com.nexustools.kphp.abi.KphpDefaultOptimizationRegistrar
import com.nexustools.kphp.abi.KphpExtensionRegistrar
import com.nexustools.kphp.abi.KphpOptimizationRegistrar
import com.nexustools.kphp.abi.KphpOptimizingExtension
import com.nexustools.kphp.optimizer.PhpAstOptFun
import com.nexustools.kphp.optimizer.PhpAstOptimizationPass
import com.nexustools.kphp.optimizer.PhpBuiltinOptFuns
import com.nexustools.kphp.optimizer.PhpDeclaredSymbolCollector
import com.nexustools.kphp.optimizer.PhpEngineCompileConfig
import com.nexustools.kphp.optimizer.PhpOptimizationContext
import com.nexustools.kphp.parser.ast.PhpProgram
import com.nexustools.kphp.runtime.PhpEngine
import com.nexustools.kphp.runtime.PhpIdentifiers

/**
 * Unified optimization bundle collected from [KphpCompilerOptions.optimizationRegistrar],
 * [KphpExtensionRegistrar.optimizationRegistrar], and loaded [KphpOptimizingExtension]s on
 * [PhpEngine], guaranteeing lowercase `$$` / PHP 8 exact-constant normalization and retaining
 * all [PhpBuiltinOptFuns.defaultOptFuns].
 */
class KphpOptimizationBundle(
    val level: DynamoOptimizationLevel,
    val irPasses: List<DynamoIrOptimizationPass>,
    val intrinsicRegistry: DynamoPureIntrinsicRegistry,
    val astOptFuns: Map<String, PhpAstOptFun>,
    val astPasses: List<PhpAstOptimizationPass>,
    val functionEffects: Map<String, DynamoFunctionEffects>,
    val artifactMaterializers: Map<String, KphpArtifactMaterializer>,
    val signature: String
) {
    fun buildCompileConfig(engine: PhpEngine): PhpEngineCompileConfig {
        val rawConfig = engine.toCompileConfig()
        val normalizedConstants = LinkedHashMap<String, com.nexustools.kphp.optimizer.PhpCompileTimeValue>()
        for ((k, v) in rawConfig.constants) {
            normalizedConstants[PhpIdentifiers.normalizeConstantName(k)] = v
        }
        val normalizedDefines = LinkedHashMap<String, Boolean>()
        for ((k, v) in rawConfig.defines) {
            normalizedDefines[PhpIdentifiers.normalizeConstantName(k)] = v
        }
        val mergedOptFuns = LinkedHashMap<String, PhpAstOptFun>(PhpBuiltinOptFuns.defaultOptFuns())
        for ((k, fn) in rawConfig.optFuns) {
            mergedOptFuns[PhpOptimizationContext.normalizeSymbolName(k)] = fn
        }
        for ((k, fn) in astOptFuns) {
            mergedOptFuns[PhpOptimizationContext.normalizeSymbolName(k)] = fn
        }
        val mergedAstPasses = (rawConfig.astPasses + astPasses)
            .distinctBy { it.id }
            .sortedWith(compareBy<PhpAstOptimizationPass>({ it.priority }, { it.id }))
        return PhpEngineCompileConfig(
            phpVersion = rawConfig.phpVersion,
            constants = normalizedConstants,
            defines = normalizedDefines,
            loadedExtensions = rawConfig.loadedExtensions.map { it.lowercase() }.toSet(),
            builtinClasses = rawConfig.builtinClasses.map { PhpOptimizationContext.normalizeSymbolName(it) }.toSet() +
                engine.classes.keys.map { PhpOptimizationContext.normalizeSymbolName(it) },
            builtinInterfaces = rawConfig.builtinInterfaces.map { PhpOptimizationContext.normalizeSymbolName(it) }.toSet() +
                engine.interfaces.keys.map { PhpOptimizationContext.normalizeSymbolName(it) },
            builtinTraits = rawConfig.builtinTraits.map { PhpOptimizationContext.normalizeSymbolName(it) }.toSet() +
                engine.traits.keys.map { PhpOptimizationContext.normalizeSymbolName(it) },
            builtinEnums = rawConfig.builtinEnums.map { PhpOptimizationContext.normalizeSymbolName(it) }.toSet() +
                engine.enums.keys.map { PhpOptimizationContext.normalizeSymbolName(it) },
            builtinFunctions = rawConfig.builtinFunctions.map { PhpOptimizationContext.normalizeSymbolName(it) }.toSet() +
                engine.functions.keys.map { PhpOptimizationContext.normalizeSymbolName(it) },
            optFuns = mergedOptFuns,
            astPasses = mergedAstPasses
        )
    }

    companion object {
        fun collect(
            engine: PhpEngine,
            options: KphpCompilerOptions,
            registrar: KphpExtensionRegistrar?
        ): KphpOptimizationBundle {
            val merged = KphpDefaultOptimizationRegistrar()
            registrar?.optimizationRegistrar?.let { absorb(merged, it) }
            options.optimizationRegistrar?.let { absorb(merged, it) }

            for (ext in engine.extensions.values) {
                if (ext is KphpOptimizingExtension) {
                    ext.registerOptimizations(merged)
                }
            }

            val adaptedAstPasses = merged.astPasses.map { abiPass -> adaptAstPass(abiPass) }
            val registry = merged.buildIntrinsicRegistry(DynamoPureIntrinsicRegistry.DEFAULT)
            val passIds = merged.irPasses.joinToString(",") { "${it.id}@${it.priority}" }
            val astPassIds = adaptedAstPasses.joinToString(",") { "${it.id}@${it.priority}" }
            val sig = buildString {
                append(options.optimizationLevel.name)
                append("|tier=").append(options.tier?.name ?: "DEFAULT")
                append("|s1=").append(options.optimizeStage1)
                append("|s2=").append(options.optimizeStage2)
                append("|strict=").append(options.strictTypesDefault)
                append("|ir=").append(passIds)
                append("|ast=").append(astPassIds)
                append("|optfuns=").append(merged.astOptFuns.keys.sorted().joinToString(","))
                append("|ext=").append(engine.getConfigurationSha1())
            }
            return KphpOptimizationBundle(
                level = options.optimizationLevel,
                irPasses = listOf(KphpStrictCoerceFoldPass()) + merged.irPasses,
                intrinsicRegistry = registry,
                astOptFuns = merged.astOptFuns,
                astPasses = adaptedAstPasses,
                functionEffects = merged.functionEffects,
                artifactMaterializers = merged.artifactMaterializers,
                signature = sig
            )
        }

        private fun absorb(target: KphpDefaultOptimizationRegistrar, source: KphpOptimizationRegistrar) {
            for (pass in source.irPasses) target.registerIrPass(pass)
            for (eval in source.pureIntrinsicEvaluators) target.registerPureIntrinsicEvaluator(eval)
            for ((name, eval) in source.namedPureIntrinsicEvaluators) {
                target.registerPureIntrinsicEvaluator(PhpDeclaredSymbolCollector.qualifyLower("", name), eval)
            }
            for ((name, fn) in source.astOptFuns) {
                target.registerAstOptFun(PhpDeclaredSymbolCollector.qualifyLower("", name), fn)
            }
            for (pass in source.astPasses) target.registerAstPass(pass)
            for ((name, eff) in source.functionEffects) {
                target.registerFunctionEffects(PhpDeclaredSymbolCollector.qualifyLower("", name), eff)
            }
            for ((kind, mat) in source.artifactMaterializers) {
                target.registerArtifactMaterializer(kind, mat)
            }
        }

        private fun adaptAstPass(abiPass: KphpAstOptimizationPass): PhpAstOptimizationPass =
            object : PhpAstOptimizationPass {
                override val id: String = abiPass.id
                override val priority: Int = abiPass.priority
                override fun optimize(program: PhpProgram, context: PhpOptimizationContext): PhpProgram =
                    abiPass.optimize(program, context)
            }
    }
}
