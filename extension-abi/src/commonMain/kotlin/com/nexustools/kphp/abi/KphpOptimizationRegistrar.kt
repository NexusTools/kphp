package com.nexustools.kphp.abi

import com.nexustools.jitdynamo.ir.DynamoFunctionEffects
import com.nexustools.jitdynamo.ir.DynamoPrecompiledArtifactDescriptor
import com.nexustools.jitdynamo.ir.opt.DynamoConstantEvalResult
import com.nexustools.jitdynamo.ir.opt.DynamoIrOptimizationPass
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicEvaluator
import com.nexustools.jitdynamo.ir.opt.DynamoPureIntrinsicRegistry
import com.nexustools.kphp.optimizer.PhpAstOptFun
import com.nexustools.kphp.optimizer.PhpOptimizationContext
import com.nexustools.kphp.parser.ast.PhpProgram

/**
 * Extensible optimization registrar allowing built-in and consumer KPHP extensions to
 * participate in both PHP AST optimization and `jitdynamo` IR optimization pipelines.
 */
interface KphpOptimizationRegistrar {
    val irPasses: List<DynamoIrOptimizationPass>

    val pureIntrinsicEvaluators: List<DynamoPureIntrinsicEvaluator>

    val namedPureIntrinsicEvaluators: Map<String, DynamoPureIntrinsicEvaluator>
        get() = emptyMap()

    val astOptFuns: Map<String, PhpAstOptFun>

    val astPasses: List<KphpAstOptimizationPass>

    val functionEffects: Map<String, DynamoFunctionEffects>

    val artifactMaterializers: Map<String, KphpArtifactMaterializer>

    fun registerIrPass(pass: DynamoIrOptimizationPass)

    fun registerPureIntrinsicEvaluator(evaluator: DynamoPureIntrinsicEvaluator)

    fun registerPureIntrinsicEvaluator(canonicalName: String, evaluator: DynamoPureIntrinsicEvaluator) {
        registerPureIntrinsicEvaluator { functionName, args ->
            if (functionName == canonicalName) {
                evaluator.evaluate(functionName, args)
            } else {
                DynamoConstantEvalResult.Leave
            }
        }
    }

    fun registerAstOptFun(canonicalName: String, optFun: PhpAstOptFun)

    fun registerAstPass(pass: KphpAstOptimizationPass)

    fun registerFunctionEffects(canonicalName: String, effects: DynamoFunctionEffects)

    fun registerArtifactMaterializer(kind: String, materializer: KphpArtifactMaterializer)

    fun getFunctionEffects(canonicalName: String): DynamoFunctionEffects? =
        functionEffects[canonicalName]

    fun getArtifactMaterializer(kind: String): KphpArtifactMaterializer? =
        artifactMaterializers[kind]

    fun materializeArtifact(
        descriptor: DynamoPrecompiledArtifactDescriptor,
        payload: Any? = null
    ): Any? = getArtifactMaterializer(descriptor.kindTag)?.materialize(descriptor, payload)

    fun evaluatePureIntrinsic(functionName: String, args: List<Any?>): DynamoConstantEvalResult {
        namedPureIntrinsicEvaluators[functionName]?.let { named ->
            val res = named.evaluate(functionName, args)
            if (res is DynamoConstantEvalResult.Value) return res
        }
        for (evaluator in pureIntrinsicEvaluators) {
            val res = evaluator.evaluate(functionName, args)
            if (res is DynamoConstantEvalResult.Value) return res
        }
        return DynamoConstantEvalResult.Leave
    }

    fun buildIntrinsicRegistry(
        base: DynamoPureIntrinsicRegistry = DynamoPureIntrinsicRegistry.DEFAULT
    ): DynamoPureIntrinsicRegistry {
        var registry = base
        for ((name, evaluator) in namedPureIntrinsicEvaluators) {
            registry = registry.withIntrinsic(name, isPure = true, evaluator = evaluator)
        }
        return registry
    }

    fun optimizeAst(program: PhpProgram): PhpProgram {
        var current = program
        for (pass in astPasses) {
            current = pass.optimize(current)
        }
        return current
    }

    fun optimizeAst(program: PhpProgram, context: PhpOptimizationContext): PhpProgram {
        var current = program
        for (pass in astPasses) {
            current = pass.optimize(current, context)
        }
        return current
    }
}
