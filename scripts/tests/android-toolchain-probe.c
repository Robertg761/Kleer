#include <android/log.h>
#include <stdint.h>
#include <stdlib.h>

#if !defined(__ANDROID__) || __ANDROID_API__ != 28
#error This probe must compile against Android API 28.
#endif

#if defined(__x86_64__)
#include <immintrin.h>
__m128i kleer_simd_add(__m128i first, __m128i second) {
    return _mm_add_epi64(first, second);
}
#elif defined(__ARM_NEON)
#include <arm_neon.h>
uint32x4_t kleer_simd_add(uint32x4_t first, uint32x4_t second) {
    return vaddq_u32(first, second);
}
#endif

/* Variable division requires compiler-rt on 32-bit ARM. */
uint64_t kleer_divide(uint64_t first, uint64_t second) {
    return first / second;
}

void *kleer_allocate(size_t size) {
    __android_log_write(ANDROID_LOG_INFO, "Kleer", "toolchain probe");
    return malloc(size);
}
