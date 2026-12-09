#include <jni.h>
#include <cstdint>
#include <cstring>
#include <limits>
#include <new>
#include <sstream>
#include <string>
#include <vector>

#include "marisa.h"
#include "marisa/iostream.h"

namespace {

constexpr const char kMagic[] = "We love Marisa.\0";
constexpr std::size_t kMagicLen = 16;
constexpr int kBuildConfig =
    MARISA_DEFAULT_NUM_TRIES | MARISA_DEFAULT_CACHE | MARISA_BINARY_TAIL | MARISA_LABEL_ORDER;

void throwJavaException(JNIEnv *env, const char *className, const char *message) {
  if (env->ExceptionCheck()) {
    return;
  }
  jclass cls = env->FindClass(className);
  if (cls != nullptr) {
    env->ThrowNew(cls, message != nullptr ? message : "MARISA native error");
    env->DeleteLocalRef(cls);
  }
}

void throwIllegalArgument(JNIEnv *env, const char *message) {
  throwJavaException(env, "java/lang/IllegalArgumentException", message);
}

void throwRuntime(JNIEnv *env, const char *message) {
  throwJavaException(env, "java/lang/IllegalStateException", message);
}

void throwOutOfMemory(JNIEnv *env, const char *message) {
  throwJavaException(env, "java/lang/OutOfMemoryError", message);
}

}  // namespace

extern "C" JNIEXPORT jobject JNICALL
Java_org_lyaaz_fuckgboard_compiler_MarisaNative_nativeReadTrie(
    JNIEnv *env, jclass /* clazz */, jbyteArray data, jint offset, jint length) {
  if (data == nullptr) {
    throwIllegalArgument(env, "Trie byte array is null");
    return nullptr;
  }
  const jsize totalLen = env->GetArrayLength(data);
  if (offset < 0 || length < static_cast<jint>(kMagicLen) ||
      static_cast<int64_t>(offset) + static_cast<int64_t>(length) > totalLen) {
    throwIllegalArgument(env, "Invalid trie slice bounds");
    return nullptr;
  }

  std::vector<uint8_t> buffer;
  try {
    buffer.resize(static_cast<std::size_t>(length));
    env->GetByteArrayRegion(data, offset, length, reinterpret_cast<jbyte *>(buffer.data()));
    if (env->ExceptionCheck()) {
      return nullptr;
    }
    if (std::memcmp(buffer.data(), kMagic, kMagicLen) != 0) {
      throwIllegalArgument(env, "Not an embedded MARISA trie");
      return nullptr;
    }

    marisa::Trie trie;
    trie.map(buffer.data(), buffer.size());

    const std::size_t numKeys = trie.num_keys();
    const std::size_t ioSize = trie.io_size();
    const std::size_t numNodes = trie.num_nodes();
    if (numKeys > static_cast<std::size_t>(std::numeric_limits<jint>::max()) - 1 ||
        ioSize > static_cast<std::size_t>(length) ||
        numNodes > static_cast<std::size_t>(std::numeric_limits<jint>::max())) {
      throwRuntime(env, "MARISA trie exceeds supported JVM array limits");
      return nullptr;
    }

    std::vector<jint> offsets;
    offsets.reserve(numKeys + 1);
    offsets.push_back(0);
    std::vector<uint8_t> blob;
    blob.reserve(ioSize);

    marisa::Agent agent;
    for (std::size_t i = 0; i < numKeys; ++i) {
      agent.set_query(i);
      trie.reverse_lookup(agent);
      const marisa::Key &key = agent.key();
      const std::size_t keyLen = key.length();
      if (keyLen > static_cast<std::size_t>(std::numeric_limits<jint>::max()) - blob.size()) {
        throwRuntime(env, "Total MARISA key byte length exceeds JVM array limit");
        return nullptr;
      }
      const auto *ptr = reinterpret_cast<const uint8_t *>(key.ptr());
      blob.insert(blob.end(), ptr, ptr + keyLen);
      offsets.push_back(static_cast<jint>(blob.size()));
    }

    jbyteArray jBlob = env->NewByteArray(static_cast<jsize>(blob.size()));
    if (jBlob == nullptr) return nullptr;
    if (!blob.empty()) {
      env->SetByteArrayRegion(
          jBlob, 0, static_cast<jsize>(blob.size()), reinterpret_cast<const jbyte *>(blob.data()));
    }

    jintArray jOffsets = env->NewIntArray(static_cast<jsize>(offsets.size()));
    if (jOffsets == nullptr) {
      env->DeleteLocalRef(jBlob);
      return nullptr;
    }
    env->SetIntArrayRegion(jOffsets, 0, static_cast<jsize>(offsets.size()), offsets.data());

    jclass resultCls = env->FindClass("org/lyaaz/fuckgboard/compiler/MarisaReadResult");
    if (resultCls == nullptr) {
      env->DeleteLocalRef(jBlob);
      env->DeleteLocalRef(jOffsets);
      return nullptr;
    }
    jmethodID ctor = env->GetMethodID(resultCls, "<init>", "([B[III)V");
    if (ctor == nullptr) {
      env->DeleteLocalRef(resultCls);
      env->DeleteLocalRef(jBlob);
      env->DeleteLocalRef(jOffsets);
      return nullptr;
    }
    jobject result = env->NewObject(
        resultCls, ctor, jBlob, jOffsets, static_cast<jint>(ioSize), static_cast<jint>(numNodes));
    env->DeleteLocalRef(resultCls);
    env->DeleteLocalRef(jBlob);
    env->DeleteLocalRef(jOffsets);
    return result;
  } catch (const std::bad_alloc &e) {
    throwOutOfMemory(env, e.what());
    return nullptr;
  } catch (const marisa::Exception &e) {
    throwRuntime(env, e.what());
    return nullptr;
  } catch (const std::exception &e) {
    throwRuntime(env, e.what());
    return nullptr;
  }
}

extern "C" JNIEXPORT jobject JNICALL
Java_org_lyaaz_fuckgboard_compiler_MarisaNative_nativeBuildTrie(
    JNIEnv *env, jclass /* clazz */, jbyteArray keysBlob, jintArray keyOffsets) {
  if (keysBlob == nullptr || keyOffsets == nullptr) {
    throwIllegalArgument(env, "Keyset inputs must not be null");
    return nullptr;
  }
  const jsize blobLen = env->GetArrayLength(keysBlob);
  const jsize offsetsLen = env->GetArrayLength(keyOffsets);
  if (offsetsLen < 1) {
    throwIllegalArgument(env, "keyOffsets must have length >= 1");
    return nullptr;
  }
  const std::size_t keyCount = static_cast<std::size_t>(offsetsLen - 1);

  try {
    std::vector<jint> offsets(static_cast<std::size_t>(offsetsLen));
    env->GetIntArrayRegion(keyOffsets, 0, offsetsLen, offsets.data());
    if (env->ExceptionCheck()) return nullptr;
    if (offsets[0] != 0 || offsets[keyCount] > blobLen) {
      throwIllegalArgument(env, "Invalid keyOffsets bounds");
      return nullptr;
    }

    std::vector<uint8_t> blob(static_cast<std::size_t>(blobLen));
    if (blobLen > 0) {
      env->GetByteArrayRegion(keysBlob, 0, blobLen, reinterpret_cast<jbyte *>(blob.data()));
      if (env->ExceptionCheck()) return nullptr;
    }

    marisa::Keyset keyset;
    for (std::size_t i = 0; i < keyCount; ++i) {
      const jint start = offsets[i];
      const jint end = offsets[i + 1];
      if (start < 0 || end < start || end > blobLen) {
        throwIllegalArgument(env, "Non-monotonic or out-of-range keyOffsets");
        return nullptr;
      }
      const char *ptr = (end > start) ? reinterpret_cast<const char *>(blob.data() + start) : "";
      keyset.push_back(ptr, static_cast<std::size_t>(end - start), 1.0f);
    }

    marisa::Trie trie;
    trie.build(keyset, kBuildConfig);
    keyset.clear();

    const std::size_t builtCount = trie.num_keys();
    if (builtCount != keyCount) {
      throwRuntime(env, "Built MARISA key count differs from distinct input count");
      return nullptr;
    }

    std::vector<jint> assignedIds(keyCount);
    marisa::Agent agent;
    for (std::size_t i = 0; i < keyCount; ++i) {
      const jint start = offsets[i];
      const jint end = offsets[i + 1];
      const char *ptr = (end > start) ? reinterpret_cast<const char *>(blob.data() + start) : "";
      agent.set_query(ptr, static_cast<std::size_t>(end - start));
      if (!trie.lookup(agent)) {
        throwRuntime(env, "Built MARISA cannot find input key");
        return nullptr;
      }
      const std::size_t id = agent.key().id();
      if (id >= builtCount) {
        throwRuntime(env, "Built MARISA returned out-of-range key ID");
        return nullptr;
      }
      assignedIds[i] = static_cast<jint>(id);
    }

    std::ostringstream stream(std::ios::binary);
    marisa::write(stream, trie);
    if (!stream.good()) {
      throwRuntime(env, "Failed to serialize MARISA trie");
      return nullptr;
    }
    const std::string serialized = stream.str();
    if (serialized.size() > static_cast<std::size_t>(std::numeric_limits<jint>::max())) {
      throwRuntime(env, "Serialized MARISA trie exceeds JVM array limit");
      return nullptr;
    }

    jbyteArray jTrie = env->NewByteArray(static_cast<jsize>(serialized.size()));
    if (jTrie == nullptr) return nullptr;
    if (!serialized.empty()) {
      env->SetByteArrayRegion(
          jTrie, 0, static_cast<jsize>(serialized.size()),
          reinterpret_cast<const jbyte *>(serialized.data()));
    }

    jintArray jIds = env->NewIntArray(static_cast<jsize>(assignedIds.size()));
    if (jIds == nullptr) {
      env->DeleteLocalRef(jTrie);
      return nullptr;
    }
    if (!assignedIds.empty()) {
      env->SetIntArrayRegion(jIds, 0, static_cast<jsize>(assignedIds.size()), assignedIds.data());
    }

    jclass resultCls = env->FindClass("org/lyaaz/fuckgboard/compiler/MarisaBuildResult");
    if (resultCls == nullptr) {
      env->DeleteLocalRef(jTrie);
      env->DeleteLocalRef(jIds);
      return nullptr;
    }
    jmethodID ctor = env->GetMethodID(resultCls, "<init>", "([B[I)V");
    if (ctor == nullptr) {
      env->DeleteLocalRef(resultCls);
      env->DeleteLocalRef(jTrie);
      env->DeleteLocalRef(jIds);
      return nullptr;
    }
    jobject result = env->NewObject(resultCls, ctor, jTrie, jIds);
    env->DeleteLocalRef(resultCls);
    env->DeleteLocalRef(jTrie);
    env->DeleteLocalRef(jIds);
    return result;
  } catch (const std::bad_alloc &e) {
    throwOutOfMemory(env, e.what());
    return nullptr;
  } catch (const marisa::Exception &e) {
    throwRuntime(env, e.what());
    return nullptr;
  } catch (const std::exception &e) {
    throwRuntime(env, e.what());
    return nullptr;
  }
}

extern "C" JNIEXPORT jint JNICALL
Java_org_lyaaz_fuckgboard_compiler_MarisaNative_nativeLookupKey(
    JNIEnv *env, jclass /* clazz */, jbyteArray data, jint offset, jint length, jbyteArray query) {
  if (data == nullptr || query == nullptr) {
    throwIllegalArgument(env, "Arguments must not be null");
    return -1;
  }
  const jsize totalLen = env->GetArrayLength(data);
  if (offset < 0 || length < static_cast<jint>(kMagicLen) ||
      static_cast<int64_t>(offset) + static_cast<int64_t>(length) > totalLen) {
    throwIllegalArgument(env, "Invalid trie slice bounds");
    return -1;
  }
  const jsize queryLen = env->GetArrayLength(query);

  try {
    std::vector<uint8_t> buffer(static_cast<std::size_t>(length));
    env->GetByteArrayRegion(data, offset, length, reinterpret_cast<jbyte *>(buffer.data()));
    if (env->ExceptionCheck()) return -1;
    if (std::memcmp(buffer.data(), kMagic, kMagicLen) != 0) {
      throwIllegalArgument(env, "Not an embedded MARISA trie");
      return -1;
    }

    std::vector<uint8_t> q(static_cast<std::size_t>(queryLen));
    if (queryLen > 0) {
      env->GetByteArrayRegion(query, 0, queryLen, reinterpret_cast<jbyte *>(q.data()));
      if (env->ExceptionCheck()) return -1;
    }

    marisa::Trie trie;
    trie.map(buffer.data(), buffer.size());
    marisa::Agent agent;
    agent.set_query(q.empty() ? "" : reinterpret_cast<const char *>(q.data()), q.size());
    if (!trie.lookup(agent)) {
      return -1;
    }
    return static_cast<jint>(agent.key().id());
  } catch (const std::bad_alloc &e) {
    throwOutOfMemory(env, e.what());
    return -1;
  } catch (const marisa::Exception &e) {
    throwRuntime(env, e.what());
    return -1;
  } catch (const std::exception &e) {
    throwRuntime(env, e.what());
    return -1;
  }
}
