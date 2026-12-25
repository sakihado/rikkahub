#define __ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__
#include <jni.h>
#include <cerrno>
#include <fcntl.h>
#include <stdio.h>
#include <string>

// File names are UTF-8, not JNI modified UTF-8 (notably for emoji).
static std::string path(JNIEnv* env, jbyteArray bytes) {
    std::string result(env->GetArrayLength(bytes), '\0');
    env->GetByteArrayRegion(bytes, 0, result.size(), reinterpret_cast<jbyte*>(&result[0]));
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_workspace_WorkspaceRename_publish(JNIEnv* env, jobject, jbyteArray source, jbyteArray target) {
    if (__builtin_available(android 30, *)) {
        const auto from = path(env, source);
        const auto to = path(env, target);
        return renameat2(AT_FDCWD, from.c_str(), AT_FDCWD, to.c_str(), RENAME_NOREPLACE) == 0 ? 0 : errno;
    }
    return ENOSYS;
}
