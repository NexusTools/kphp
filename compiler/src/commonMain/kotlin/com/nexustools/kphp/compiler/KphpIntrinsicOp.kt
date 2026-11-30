package com.nexustools.kphp.compiler

import com.nexustools.kphp.runtime.PhpContext
import com.nexustools.kphp.runtime.PhpReference
import com.nexustools.kphp.runtime.PhpValue

/**
 * Numeric opcode table for `__kphp_*` compiler intrinsics enabling O(1) integer dispatch
 * and zero-copy raw [String] argument extraction across IR lowering and [KphpDynamoRuntimeHooks].
 */
enum class KphpIntrinsicOp(val code: Int, val symbol: String) {
    ECHO(1, "__kphp_echo"),
    ECHO_BYTES(2, "__kphp_echo_bytes"),
    PRINT(3, "__kphp_print"),
    EXIT(4, "__kphp_exit"),
    EVAL(5, "__kphp_eval"),
    INCLUDE(6, "__kphp_include"),
    INCLUDE_ONCE(7, "__kphp_include_once"),
    REQUIRE(8, "__kphp_require"),
    REQUIRE_ONCE(9, "__kphp_require_once"),
    MARK_INCLUDED(10, "__kphp_mark_included"),
    ISSET_VAR(11, "__kphp_isset_var"),
    ISSET_PROP(12, "__kphp_isset_prop"),
    ISSET_IDX(13, "__kphp_isset_idx"),
    ISSET_STATIC(14, "__kphp_isset_static"),
    UNSET_VAR(15, "__kphp_unset_var"),
    CLONE(16, "__kphp_clone"),
    CAST(17, "__kphp_cast"),
    ARRAY_BUILD(18, "__kphp_array_build"),
    ARRAY_NEW(19, "__kphp_array_new"),
    ARRAY_APPEND(20, "__kphp_array_append"),
    ARRAY_ENSURE_KEY(21, "__kphp_array_ensure_key"),
    SHARE_VAL(22, "__kphp_share_val"),
    ENSURE_ARRAY(23, "__kphp_ensure_array"),
    STRICT_COERCE(24, "__kphp_strict_coerce"),
    GET_VAR_REF(25, "__kphp_get_var_ref"),
    SET_VAR_REF(26, "__kphp_set_var_ref"),
    PROP_REF(27, "__kphp_prop_ref"),
    IDX_REF(28, "__kphp_idx_ref"),
    STATIC_PROP_REF(29, "__kphp_static_prop_ref"),
    ENSURE_CELL(30, "__kphp_ensure_cell"),
    BIND_GLOBAL(31, "__kphp_bind_global"),
    INIT_STATIC(32, "__kphp_init_static"),
    GET_VAR_VAR(33, "__kphp_get_var_var"),
    SET_VAR_VAR(34, "__kphp_set_var_var"),
    ISSET_VAR_VAR(35, "__kphp_isset_var_var"),
    UNSET_VAR_VAR(36, "__kphp_unset_var_var"),
    ENTER_FRAME(37, "__kphp_enter_frame"),
    ENTER_LIGHTWEIGHT_FRAME(38, "__kphp_enter_lightweight_frame"),
    BIND_PARAM(39, "__kphp_bind_param"),
    EXIT_FRAME(40, "__kphp_exit_frame"),
    EXIT_LIGHTWEIGHT_FRAME(41, "__kphp_exit_lightweight_frame"),
    SCOPE_DEPTH(42, "__kphp_scope_depth"),
    RESTORE_SCOPE_DEPTH(43, "__kphp_restore_scope_depth"),
    VARIADIC_PACK(44, "__kphp_variadic_pack"),
    SILENT_GET_PROP(45, "__kphp_silent_get_prop"),
    SILENT_GET_IDX(46, "__kphp_silent_get_idx"),
    SILENCE_ENTER(47, "__kphp_silence_enter"),
    SILENCE_EXIT(48, "__kphp_silence_exit"),
    BACKTICK(49, "__kphp_backtick"),
    MATCH_ERROR(50, "__kphp_match_error"),
    DEFINE_CONST(51, "__kphp_define_const"),
    CONST_FETCH(52, "__kphp_const_fetch"),
    CLASS_CONST_FETCH(53, "__kphp_class_const_fetch"),
    STATIC_CALL(54, "__kphp_static_call"),
    NULLSAFE_PROP(55, "__kphp_nullsafe_prop"),
    NULLSAFE_CALL(56, "__kphp_nullsafe_call"),
    CALL_NAMED(57, "__kphp_call_named"),
    FIRST_CLASS_CALLABLE(58, "__kphp_first_class_callable"),
    PIPE_CALL(59, "__kphp_pipe_call"),
    FOREACH_ENTRIES(60, "__kphp_foreach_entries"),
    FOREACH_SIZE(61, "__kphp_foreach_size"),
    FOREACH_KEY(62, "__kphp_foreach_key"),
    FOREACH_VAL(63, "__kphp_foreach_val"),
    MAKE_GENERATOR(64, "__kphp_make_generator"),
    GEN_YIELD(65, "__kphp_gen_yield"),
    GEN_DONE(66, "__kphp_gen_done"),
    GEN_YIELD_FROM_ENTRIES(67, "__kphp_gen_yield_from_entries"),
    REGISTER_FN(68, "__kphp_register_fn"),
    REGISTER_FN_DESC(69, "__kphp_register_fn_desc"),
    REGISTER_INTERFACE(70, "__kphp_register_interface"),
    REGISTER_TRAIT(71, "__kphp_register_trait"),
    REGISTER_CLASS(72, "__kphp_register_class"),
    REGISTER_ENUM(73, "__kphp_register_enum"),
    REGISTER_META_DESC(74, "__kphp_register_meta_desc"),
    NEW_INSTANCE(75, "__kphp_new_instance"),
    NEW_ANON_CLASS(76, "__kphp_new_anon_class"),
    DECLARE_STRICT(77, "__kphp_declare_strict"),
    CURRENT_THIS(78, "__kphp_current_this"),
    RESOLVE_FILE(79, "__kphp_resolve_file"),
    FORMAT_EVAL(80, "__kphp_format_eval"),
    FORMAT_PRINTF(81, "__kphp_format_printf"),
    FORMAT_DATE(82, "__kphp_format_date"),
    FORMAT_PACK(83, "__kphp_format_pack"),
    HASH_SET_CONTAINS(84, "__kphp_hash_set_contains"),
    CALL_INTRINSIC_OP(85, "__kphp_op"),
    JAR_DECODE_BYTES(86, "__kphp_jar_decode_bytes"),
    JAR_ARTIFACT(87, "__kphp_jar_artifact"),
    JAR_FORMAT_TEMPLATE(88, "__kphp_jar_format_template"),
    JAR_REGEX(89, "__kphp_jar_regex");

    companion object {
        const val CODE_SYMBOL: String = "__kphp_op"

        private val byCode: Array<KphpIntrinsicOp?> = arrayOfNulls<KphpIntrinsicOp>(entries.maxOf { it.code } + 1).apply {
            for (op in entries) {
                this[op.code] = op
            }
        }

        private val bySymbol: Map<String, KphpIntrinsicOp> = entries.associateBy { it.symbol }

        fun fromCode(code: Int): KphpIntrinsicOp? =
            if (code >= 0 && code < byCode.size) byCode[code] else null

        fun fromSymbol(symbol: String): KphpIntrinsicOp? = bySymbol[symbol]

        /**
         * Extracts a Kotlin [String] directly from IR argument registers without forcing a
         * `PhpString` allocation/round-trip when the argument is already a Kotlin `String`.
         */
        fun rawString(raw: Any?, context: PhpContext): String = when (raw) {
            is String -> raw
            is PhpValue.PhpString -> raw.asUtf8String()
            is PhpReference -> when (val inner = raw.get()) {
                is PhpValue.PhpString -> inner.asUtf8String()
                PhpValue.PhpNull -> ""
                else -> inner.toPhpString(context)
            }
            null, PhpValue.PhpNull -> ""
            is PhpValue -> raw.toPhpString(context)
            else -> raw.toString()
        }

        fun rawBool(raw: Any?): Boolean = when (raw) {
            is Boolean -> raw
            is PhpValue.PhpBool -> raw.value
            is Number -> raw.toLong() != 0L
            is PhpReference -> raw.get().isTruthy()
            is PhpValue -> raw.isTruthy()
            null -> false
            else -> true
        }

        fun rawInt(raw: Any?): Long = when (raw) {
            is Long -> raw
            is Int -> raw.toLong()
            is Number -> raw.toLong()
            is PhpValue.PhpInt -> raw.value
            is Boolean -> if (raw) 1L else 0L
            is PhpValue -> raw.toPhpInt()
            is PhpReference -> raw.get().toPhpInt()
            else -> 0L
        }
    }
}
