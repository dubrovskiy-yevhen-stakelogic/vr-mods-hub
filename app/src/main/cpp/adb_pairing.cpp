// Adapted from RikkaApps/Shizuku manager/src/main/jni/adb_pairing.cpp (Apache-2.0).
// Modified for VR Mods Hub: bounded inputs, explicit JNI exports, cleansing,
// allocation checks, no secret logging, no Android hidden APIs or C++ runtime.
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <openssl/curve25519.h>
#include <openssl/crypto.h>
#include <openssl/hkdf.h>
#include <openssl/evp.h>
#include <openssl/aead.h>

struct Pairing {
    SPAKE2_CTX* spake;
    EVP_AEAD_CTX* cipher;
    uint8_t message[SPAKE2_MAX_MSG_SIZE];
    size_t message_size;
    uint64_t encrypt_sequence;
    uint64_t decrypt_sequence;
};

extern "C" JNIEXPORT jlong JNICALL
Java_org_vrmods_hub_boost_PairingContext_nativeCreate(JNIEnv* env, jclass, jbyteArray password) {
    if (!password || env->GetArrayLength(password) != 70) return 0;
    auto* context = static_cast<Pairing*>(calloc(1, sizeof(Pairing)));
    if (!context) return 0;
    static const uint8_t client[] = "adb pair client";
    static const uint8_t server[] = "adb pair server";
    context->spake = SPAKE2_CTX_new(spake2_role_alice, client, sizeof(client), server, sizeof(server));
    uint8_t secret[70];
    env->GetByteArrayRegion(password, 0, sizeof(secret), reinterpret_cast<jbyte*>(secret));
    bool ok = context->spake && !env->ExceptionCheck() && SPAKE2_generate_msg(context->spake,
        context->message, &context->message_size, sizeof(context->message), secret, sizeof(secret)) == 1;
    OPENSSL_cleanse(secret, sizeof(secret));
    if (!ok) { SPAKE2_CTX_free(context->spake); free(context); return 0; }
    return reinterpret_cast<jlong>(context);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_vrmods_hub_boost_PairingContext_nativeMessage(JNIEnv* env, jclass, jlong pointer) {
    auto* context = reinterpret_cast<Pairing*>(pointer);
    if (!context) return nullptr;
    jbyteArray result = env->NewByteArray(context->message_size);
    if (result) env->SetByteArrayRegion(result, 0, context->message_size, reinterpret_cast<jbyte*>(context->message));
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_vrmods_hub_boost_PairingContext_nativeInitialize(JNIEnv* env, jclass, jlong pointer, jbyteArray peer) {
    auto* context = reinterpret_cast<Pairing*>(pointer);
    if (!context || context->cipher || !peer) return JNI_FALSE;
    jsize length = env->GetArrayLength(peer);
    if (length <= 0 || length > SPAKE2_MAX_MSG_SIZE) return JNI_FALSE;
    uint8_t message[SPAKE2_MAX_MSG_SIZE];
    env->GetByteArrayRegion(peer, 0, length, reinterpret_cast<jbyte*>(message));
    if (env->ExceptionCheck()) return JNI_FALSE;
    uint8_t material[SPAKE2_MAX_KEY_SIZE];
    size_t material_length = 0;
    uint8_t key[16];
    static const uint8_t info[] = "adb pairing_auth aes-128-gcm key";
    bool ok = SPAKE2_process_msg(context->spake, material, &material_length, sizeof(material), message, length) == 1
        && HKDF(key, sizeof(key), EVP_sha256(), material, material_length, nullptr, 0, info, sizeof(info)-1) == 1;
    if (ok) context->cipher = EVP_AEAD_CTX_new(EVP_aead_aes_128_gcm(), key, sizeof(key), EVP_AEAD_DEFAULT_TAG_LENGTH);
    OPENSSL_cleanse(material, sizeof(material));
    OPENSSL_cleanse(key, sizeof(key));
    return context->cipher ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_vrmods_hub_boost_PairingContext_nativeCrypt(JNIEnv* env, jclass, jlong pointer, jbyteArray data, jboolean encrypt) {
    auto* context = reinterpret_cast<Pairing*>(pointer);
    if (!context || !context->cipher || !data) return nullptr;
    jsize length = env->GetArrayLength(data);
    if (length <= 0 || length > 16384) return nullptr;
    uint8_t input[16384];
    uint8_t output[16400];
    env->GetByteArrayRegion(data, 0, length, reinterpret_cast<jbyte*>(input));
    if (env->ExceptionCheck()) return nullptr;
    uint8_t nonce[12] = {};
    uint64_t sequence = encrypt ? context->encrypt_sequence : context->decrypt_sequence;
    // Protocol nonce is little endian on every build architecture.
    for (int i=0; i<8; ++i) nonce[i] = static_cast<uint8_t>(sequence >> (8*i));
    size_t written = 0;
    int ok = encrypt
        ? EVP_AEAD_CTX_seal(context->cipher, output, &written, sizeof(output), nonce, sizeof(nonce), input, length, nullptr, 0)
        : EVP_AEAD_CTX_open(context->cipher, output, &written, sizeof(output), nonce, sizeof(nonce), input, length, nullptr, 0);
    OPENSSL_cleanse(input, sizeof(input));
    if (!ok) { OPENSSL_cleanse(output, sizeof(output)); return nullptr; }
    if (encrypt) ++context->encrypt_sequence; else ++context->decrypt_sequence;
    jbyteArray result = env->NewByteArray(written);
    if (result) env->SetByteArrayRegion(result, 0, written, reinterpret_cast<jbyte*>(output));
    OPENSSL_cleanse(output, sizeof(output));
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_org_vrmods_hub_boost_PairingContext_nativeDestroy(JNIEnv*, jclass, jlong pointer) {
    auto* context = reinterpret_cast<Pairing*>(pointer);
    if (!context) return;
    SPAKE2_CTX_free(context->spake);
    EVP_AEAD_CTX_free(context->cipher);
    OPENSSL_cleanse(context, sizeof(*context));
    free(context);
}
