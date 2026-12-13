#include "sin30°.h"
#ifndef OZ_BRIDGE_FQCN
#include "generated_names.h"  // The 1.20.1 build generates its obfuscated bridge name.
#endif

#include <cstring>

namespace sin30::classes {

namespace {
    bool check_and_clear(JNIEnv* env, const char* where) {
        if (env->ExceptionCheck()) {
            log::error("JNI exception at %s", where);
            env->ExceptionDescribe();
            env->ExceptionClear();
            return true;
        }
        return false;
    }

    jvmtiEnv* get_jvmti(JavaVM* vm) {
        jvmtiEnv* jvmti = nullptr;
        if (vm->GetEnv((void**)&jvmti, JVMTI_VERSION_1_2) != JNI_OK || !jvmti) {
            log::error("GetEnv(JVMTI_VERSION_1_2) failed");
            return nullptr;
        }
        return jvmti;
    }

    jobject class_loader_of(JNIEnv* env, jclass cls) {
        jclass classCls = env->FindClass("java/lang/Class");
        if (!classCls) return nullptr;
        jmethodID mid = env->GetMethodID(classCls, "getClassLoader",
                                          "()Ljava/lang/ClassLoader;");
        if (!mid) return nullptr;
        jobject loader = env->CallObjectMethod(cls, mid);
        env->DeleteLocalRef(classCls);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return nullptr;
        }
        return loader;
    }
}

jobject find_game_class_loader(JavaVM* vm, JNIEnv* env) {
    jvmtiEnv* jvmti = get_jvmti(vm);
    if (!jvmti) return nullptr;

    jint count = 0;
    jclass* classes = nullptr;
    jvmtiError rc = jvmti->GetLoadedClasses(&count, &classes);
    if (rc != JVMTI_ERROR_NONE || !classes) {
        log::error("GetLoadedClasses failed: %d", (int)rc);
        return nullptr;
    }
    log::info("GetLoadedClasses returned %d classes", (int)count);

    jobject game_loader = nullptr;
    const char* matched = nullptr;

    // Anchor candidates, tried in order.
    //
    // A vanilla release jar is fully ProGuard-obfuscated: net/minecraft/client/
    // Minecraft only exists when a modding platform supplies an unobfuscated
    // (mojmap) runtime, so it must be tried first to preserve the behaviour of
    // modded installations. When it is absent we fall back to classes Mojang
    // never obfuscates, which are present in every release:
    //   * net/minecraft/client/main/Main - the launch entry named by the
    //     version json, so the obfuscator cannot rename it.
    //   * net/minecraft/client/ClientBrandRetriever - carries @DontObfuscate.
    //
    // Fabric is the third case and needs its own anchor: its loader rewrites the
    // game jar to intermediary names, so Main and ClientBrandRetriever are gone
    // too (only members survive under those owners, not the class files) and
    // every anchor above misses. class_310 is the intermediary id of the client
    // class and is stable across 1.14 - 1.21.x, which is why it can be named
    // literally here while the ProGuard name around it keeps changing.
    static const char* const kAnchors[] = {
        "Lnet/minecraft/client/Minecraft;",
        "Lnet/minecraft/client/main/Main;",
        "Lnet/minecraft/client/ClientBrandRetriever;",
        "Lnet/minecraft/class_310;",
    };

    for (size_t a = 0; a < sizeof(kAnchors) / sizeof(kAnchors[0]) && !game_loader; ++a) {
        const char* needle = kAnchors[a];
        for (jint i = 0; i < count && !game_loader; ++i) {
            char* sig = nullptr;
            if (jvmti->GetClassSignature(classes[i], &sig, nullptr) != JVMTI_ERROR_NONE) continue;
            if (sig && std::strcmp(sig, needle) == 0) {
                log::info("Matched class signature %s", sig);
                game_loader = class_loader_of(env, classes[i]);
                if (game_loader) matched = needle;
            }
            if (sig) jvmti->Deallocate((unsigned char*)sig);
        }
    }

    jvmti->Deallocate((unsigned char*)classes);

    if (!game_loader) {
        log::error("No game class anchor found among loaded classes");
        return nullptr;
    }
    log::info("Game class loader resolved via anchor %s", matched);
    return game_loader;
}

jclass load_dll_bootstrap(JNIEnv* env, jobject game_loader,
                          const std::wstring& jar_path) {
    // Build java.io.File(jar_path)
    jclass fileCls = env->FindClass("java/io/File");
    if (!fileCls) { check_and_clear(env, "FindClass File"); return nullptr; }
    jmethodID fileCtor = env->GetMethodID(fileCls, "<init>", "(Ljava/lang/String;)V");
    if (!fileCtor) { check_and_clear(env, "GetMethodID File.<init>"); return nullptr; }
    jstring jarStr = env->NewString(
        reinterpret_cast<const jchar*>(jar_path.c_str()),
        static_cast<jsize>(jar_path.size()));
    jobject file = env->NewObject(fileCls, fileCtor, jarStr);
    if (check_and_clear(env, "new File")) return nullptr;

    // file.toURI()
    jmethodID toURI = env->GetMethodID(fileCls, "toURI", "()Ljava/net/URI;");
    jobject uri = env->CallObjectMethod(file, toURI);
    if (check_and_clear(env, "File.toURI")) return nullptr;

    // uri.toURL()
    jclass uriCls = env->FindClass("java/net/URI");
    jmethodID toURL = env->GetMethodID(uriCls, "toURL", "()Ljava/net/URL;");
    jobject url = env->CallObjectMethod(uri, toURL);
    if (check_and_clear(env, "URI.toURL")) return nullptr;

    // URL[] urls = { url };
    jclass urlCls = env->FindClass("java/net/URL");
    jobjectArray urls = env->NewObjectArray(1, urlCls, url);
    if (check_and_clear(env, "NewObjectArray URL[]")) return nullptr;

    // new URLClassLoader(urls, gameLoader)
    jclass urlclCls = env->FindClass("java/net/URLClassLoader");
    if (!urlclCls) { check_and_clear(env, "FindClass URLClassLoader"); return nullptr; }
    jmethodID urlclCtor = env->GetMethodID(urlclCls, "<init>",
        "([Ljava/net/URL;Ljava/lang/ClassLoader;)V");
    if (!urlclCtor) { check_and_clear(env, "GetMethodID URLClassLoader.<init>"); return nullptr; }
    jobject urlcl = env->NewObject(urlclCls, urlclCtor, urls, game_loader);
    if (check_and_clear(env, "new URLClassLoader")) return nullptr;
    log::info("URLClassLoader constructed with parent=gameLoader");

    // urlcl.loadClass(OZ_BRIDGE_FQCN)  (the build-time-obfuscated GameLoaderBridge)
    //
    // We deliberately load GameLoaderBridge - not DllBootstrap - because the
    // bridge's job is to re-define every class in sin30°.jar onto the game
    // class loader so retransformed Minecraft classes can resolve our patch
    // handlers (defining-loader equality). DllBootstrap is then loaded by
    // the game loader from the bridge.
    //
    // The build renames every Sin30 class to an opaque generated name (see
    // build.gradle ext.obfuscateJar). It also emits generated_names.h with the
    // bridge's new FQCN as OZ_BRIDGE_FQCN, so this stays in lockstep with the
    // embedded jar without any hard-coded class name. The bridge's
    // load(String, ClassLoader) method name is preserved by the rename, so the
    // GetStaticMethodID(bridge_cls, "load", ...) lookup in main.cpp still works.
    jclass classLoaderCls = env->FindClass("java/lang/ClassLoader");
    jmethodID loadClass = env->GetMethodID(classLoaderCls, "loadClass",
        "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring name = env->NewStringUTF(OZ_BRIDGE_FQCN);
    jobject loaded = env->CallObjectMethod(urlcl, loadClass, name);
    // The JDK's ClassLoader.loadClass can leave a NoClassDefFoundError pending
    // on the parent chain even when the child (URLClassLoader) itself resolved
    // the class. The class came from our own jar via the child loader, so we
    // must not bail on that pending exception. Clear it and verify the loaded
    // class is really the bridge below.
    env->ExceptionClear();
    if (!loaded) {
        log::error("loadClass returned null for GameLoaderBridge");
        return nullptr;
    }
    log::info("GameLoaderBridge class loaded via URLClassLoader");
    return static_cast<jclass>(loaded);
}

} // namespace sin30::classes
