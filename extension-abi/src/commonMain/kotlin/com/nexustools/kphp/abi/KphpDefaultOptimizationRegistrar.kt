package com.nexustools.kphp.abi

import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicEvaluator
import com.nexustools.kphp.optimizer.PhpAstOptFun

/**
 * Default concrete [KphpOptimizationRegistrar] implementation collecting IR passes,
 * pure intrinsic evaluators, AST optimization functions/passes, function effects, and
 * precompiled artifact materializers while enforcing the lowercase symbol contract.
 */
class KphpDefaultOptimizationRegistrar : KphpOptimizationRegistrar {
    private val irPassesById = LinkedHashMap<String, DynamoIrOptimizationPass>()
    private val globalPureEvaluators = ArrayList<DynamoPureIntrinsicEvaluator>()
    private val namedPureEvaluatorsMap = LinkedHashMap<String, DynamoPureIntrinsicEvaluator>()
    private val astOptFunsMap = LinkedHashMap<String, PhpAstOptFun>()
    private val astPassesById = LinkedHashMap<String, KphpAstOptimizationPass>()
    private val functionEffectsMap = LinkedHashMap<String, DynamoFunctionEffects>()
    private val materializersMap = LinkedHashMap<String, KphpArtifactMaterializer>()

    override val irPasses: List<DynamoIrOptimizationPass>
        get() = irPassesById.values.sortedWith(
            compareBy<DynamoIrOptimizationPass>({ it.phase.ordinal }, { it.priority }, { it.id })
        )

    override val pureIntrinsicEvaluators: List<DynamoPureIntrinsicEvaluator>
        get() = globalPureEvaluators.toList()

    override val namedPureIntrinsicEvaluators: Map<String, DynamoPureIntrinsicEvaluator>
        get() = namedPureEvaluatorsMap.toMap()

    override val astOptFuns: Map<String, PhpAstOptFun>
        get() = astOptFunsMap.toMap()

    override val astPasses: List<KphpAstOptimizationPass>
        get() = astPassesById.values.sortedWith(
            compareBy<KphpAstOptimizationPass>({ it.priority }, { it.id })
        )

    override val functionEffects: Map<String, DynamoFunctionEffects>
        get() = functionEffectsMap.toMap()

    override val artifactMaterializers: Map<String, KphpArtifactMaterializer>
        get() = materializersMap.toMap()

    override fun registerIrPass(pass: DynamoIrOptimizationPass) {
        irPassesById[pass.id] = pass
    }

    override fun registerPureIntrinsicEvaluator(evaluator: DynamoPureIntrinsicEvaluator) {
        globalPureEvaluators.add(evaluator)
    }

    override fun registerPureIntrinsicEvaluator(
        canonicalName: String,
        evaluator: DynamoPureIntrinsicEvaluator
    ) {
        KphpLowercaseContractValidator.validateFunctionKey(canonicalName, "pureIntrinsicEvaluator")
        namedPureEvaluatorsMap[canonicalName] = evaluator
    }

    override fun registerAstOptFun(canonicalName: String, optFun: PhpAstOptFun) {
        KphpLowercaseContractValidator.validateFunctionKey(canonicalName, "astOptFun")
        astOptFunsMap[canonicalName] = optFun
    }

    override fun registerAstPass(pass: KphpAstOptimizationPass) {
        astPassesById[pass.id] = pass
    }

    override fun registerFunctionEffects(canonicalName: String, effects: DynamoFunctionEffects) {
        KphpLowercaseContractValidator.validateFunctionKey(canonicalName, "functionEffects")
        functionEffectsMap[canonicalName] = effects
    }

    override fun registerArtifactMaterializer(kind: String, materializer: KphpArtifactMaterializer) {
        require(kind.isNotBlank()) { "Artifact materializer kind must not be blank" }
        materializersMap[kind] = materializer
    }
}
