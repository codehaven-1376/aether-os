// AETHER-OS native helpers (NDK 26, C++20).
//
// These three functions are the native half of com.aetheros.jnillm.NativeBridge.
// The Kotlin fallbacks in NativeBridge.kt implement the exact same arithmetic,
// so hash values are identical whether or not libaether_native.so loaded.

#include <jni.h>

#include <cstdint>
#include <string>

namespace {

// splitmix64 finalizer (Stafford / Vigna). All arithmetic wraps mod 2^64.
std::uint64_t splitmix64(std::uint64_t x) {
    std::uint64_t z = x + 0x9e3779b97f4a7c15ULL;
    z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ULL;
    z = (z ^ (z >> 27)) * 0x94d049bb133111ebULL;
    return z ^ (z >> 31);
}

constexpr std::uint64_t kFnvOffsetBasis = 0xcbf29ce484222325ULL;
constexpr std::uint64_t kFnvPrime = 0x100000001b3ULL;

}  // namespace

extern "C" {

// FNV-1a 64 over the UTF-16 code units of the input, finished with splitmix64
// so low-entropy inputs (short node labels, package names) avalanche well
// enough for Zobrist-style screen hashing.
JNIEXPORT jlong JNICALL
Java_com_aetheros_jnillm_NativeBridge_nativeHashString(JNIEnv* env, jobject /*thiz*/,
                                                       jstring input) {
    std::uint64_t hash = kFnvOffsetBasis;
    if (input != nullptr) {
        const jsize length = env->GetStringLength(input);
        const jchar* chars = env->GetStringChars(input, nullptr);
        if (chars != nullptr) {
            for (jsize i = 0; i < length; ++i) {
                hash ^= static_cast<std::uint64_t>(chars[i]);
                hash *= kFnvPrime;
            }
            env->ReleaseStringChars(input, chars);
        }
    }
    return static_cast<jlong>(splitmix64(hash));
}

// Mix one value into a running Zobrist seed.
JNIEXPORT jlong JNICALL
Java_com_aetheros_jnillm_NativeBridge_nativeZobristMix(JNIEnv* /*env*/, jobject /*thiz*/,
                                                       jlong seed, jlong value) {
    const std::uint64_t mixed = static_cast<std::uint64_t>(seed) ^
                                static_cast<std::uint64_t>(value);
    return static_cast<jlong>(splitmix64(mixed));
}

// One axis of a cubic Bezier at parameter t (clamped to [0, 1]).
// Used to shape human-like swipe paths: evaluate once per axis.
JNIEXPORT jfloat JNICALL
Java_com_aetheros_jnillm_NativeBridge_nativeBezierPoint(JNIEnv* /*env*/, jobject /*thiz*/,
                                                        jfloat t, jfloat p0, jfloat p1,
                                                        jfloat p2, jfloat p3) {
    const float clamped = t < 0.0f ? 0.0f : (t > 1.0f ? 1.0f : t);
    const float u = 1.0f - clamped;
    const float result = u * u * u * p0 +
                         3.0f * u * u * clamped * p1 +
                         3.0f * u * clamped * clamped * p2 +
                         clamped * clamped * clamped * p3;
    return static_cast<jfloat>(result);
}

}  // extern "C"
