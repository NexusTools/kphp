#ifndef KPHP_EXTENSION_ABI_H
#define KPHP_EXTENSION_ABI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define KPHP_EXTENSION_ABI_VERSION_V1 1
#define KPHP_EXTENSION_ABI_VERSION 2

#define KPHP_FN_NONE       0
#define KPHP_FN_PURE       (1 << 0)
#define KPHP_FN_NO_THROW   (1 << 1)
#define KPHP_FN_IDEMPOTENT (1 << 2)
#define KPHP_FN_READ_ONLY  (1 << 3)
#define KPHP_FN_NO_ALLOC   (1 << 4)
#define KPHP_FN_LEAF       (1 << 5)

typedef enum KphpCValueTag {
    KPHP_CVAL_NULL = 0,
    KPHP_CVAL_BOOL = 1,
    KPHP_CVAL_INT = 2,
    KPHP_CVAL_FLOAT = 3,
    KPHP_CVAL_STRING = 4
} KphpCValueTag;

typedef struct KphpCValue {
    int32_t tag;
    int32_t bool_val;
    int64_t int_val;
    double float_val;
    const char* str_val;
    int32_t str_len;
} KphpCValue;

typedef KphpCValue (*KphpCNativeFn)(
    void* user_data,
    int32_t argc,
    const KphpCValue* argv,
    void* host_context
);

typedef struct KphpHostAbiTable {
    int32_t abi_version;
    void* host_registrar;

    int32_t (*register_constant_null)(void* registrar, const char* name);
    int32_t (*register_constant_bool)(void* registrar, const char* name, int32_t value);
    int32_t (*register_constant_int)(void* registrar, const char* name, int64_t value);
    int32_t (*register_constant_float)(void* registrar, const char* name, double value);
    int32_t (*register_constant_string)(void* registrar, const char* name, const char* value, int32_t len);

    int32_t (*register_function)(void* registrar, const char* name, KphpCNativeFn fn, void* user_data);
    int32_t (*register_ini_default)(void* registrar, const char* key, const char* value);
    void (*log_message)(void* registrar, int32_t level, const char* message);
    void (*set_last_error)(void* registrar, const char* message);
    KphpCValue (*alloc_return_string)(void* host_context, const char* value, int32_t len);

    /* ABI v2 optimization slots (valid when abi_version >= 2) */
    int32_t (*register_function_with_effects)(
        void* registrar,
        const char* name,
        KphpCNativeFn fn,
        void* user_data,
        int32_t effect_flags
    );
    int32_t (*register_optimization_descriptor)(
        void* registrar,
        const char* kind_tag,
        const char* key,
        const char* payload_ptr,
        int32_t payload_len
    );
} KphpHostAbiTable;

typedef int32_t (*KphpExtensionInitFn)(const KphpHostAbiTable* abi);
typedef void (*KphpExtensionShutdownFn)(void);

#ifdef __cplusplus
}
#endif

#endif /* KPHP_EXTENSION_ABI_H */
