#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <atomic>
#include <string>

namespace {

constexpr const char* kTag = "NetherLink";
constexpr const char* kJsCallSymbol = "Java_com_mojang_minecraftpe_MainActivity_nativeJsCall";

// 与引擎导出函数一致：MainActivity 实例方法 nativeJsCall(String message, Callback callback)
using JsCallFn = void (*)(JNIEnv*, jobject /*activity*/, jstring /*message*/, jobject /*callback*/);

std::atomic<JsCallFn> gJsCall{nullptr};

void throwJava(JNIEnv* env, const char* type, const std::string& message) {
    if (jclass klass = env->FindClass(type)) {
        env->ThrowNew(klass, message.c_str());
    }
}

} // namespace

// 引擎库已经由 dev 版 MainActivity 的静态初始化加载；这里只做 RTLD_NOLOAD 查找，不会重复加载。
extern "C" JNIEXPORT void JNICALL
Java_dev_netherlink_game_EngineBridge_nativeInitialize(JNIEnv* env, jclass, jstring enginePath) {
    const char* path = env->GetStringUTFChars(enginePath, nullptr);
    void*       handle = dlopen(path, RTLD_NOW | RTLD_NOLOAD);
    std::string pathCopy(path);
    env->ReleaseStringUTFChars(enginePath, path);
    if (handle == nullptr) {
        const char* error = dlerror();
        throwJava(env, "java/lang/UnsatisfiedLinkError",
                  "engine library is not loaded in this namespace: " + pathCopy + " (" + (error ? error : "?") + ")");
        return;
    }
    auto* symbol = reinterpret_cast<JsCallFn>(dlsym(handle, kJsCallSymbol));
    if (symbol == nullptr) {
        const char* error = dlerror();
        throwJava(env, "java/lang/UnsatisfiedLinkError",
                  std::string("engine does not export ") + kJsCallSymbol + " (" + (error ? error : "?") + ")");
        return;
    }
    gJsCall.store(symbol);
    __android_log_print(ANDROID_LOG_INFO, kTag, "engine Python bridge resolved from %s", pathCopy.c_str());
}

// 非虚调用 android.app.Activity 的无参生命周期方法，不经过子类的重写
extern "C" JNIEXPORT void JNICALL
Java_dev_netherlink_game_EngineBridge_nativeActivityOnly(JNIEnv* env, jclass, jobject activity, jstring method) {
    jclass base = env->FindClass("android/app/Activity");
    if (base == nullptr) {
        return;
    }
    const char* name = env->GetStringUTFChars(method, nullptr);
    if (name == nullptr) {
        return;
    }
    jmethodID id = env->GetMethodID(base, name, "()V");
    env->ReleaseStringUTFChars(method, name);
    if (id != nullptr) {
        env->CallNonvirtualVoidMethod(activity, base, id);
    }
}

extern "C" JNIEXPORT void JNICALL Java_dev_netherlink_game_EngineBridge_nativeJsCall(
    JNIEnv* env, jclass, jobject activity, jstring message, jobject callback) {
    JsCallFn call = gJsCall.load();
    if (call == nullptr) {
        throwJava(env, "java/lang/IllegalStateException", "EngineBridge is not initialized");
        return;
    }
    call(env, activity, message, callback);
}
