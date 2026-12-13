#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <cstring>
#include <mutex>
#include <shared_mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

#define LOG_TAG "VortexCoreNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct RedirectRule {
    std::string sourcePrefix;
    std::string targetPrefix;
};

std::shared_mutex gRulesMutex;
std::vector<RedirectRule> gRedirectRules;
std::atomic<uint64_t> gRedirectHits{0};
std::atomic<bool> gHooksInstalled{false};

JavaVM* gJavaVm = nullptr;
std::mutex gCrashMutex;
std::string gCrashReportPath;
struct sigaction gOldSigSegv{};
struct sigaction gOldSigAbrt{};
struct sigaction gOldSigBus{};

// Fast prefix translation without allocating unnecessary copies when no rule matches
std::string TranslatePathInternal(const char* inputPath) {
    if (!inputPath || inputPath[0] == '\0') {
        return "";
    }
    std::string path(inputPath);
    std::shared_lock<std::shared_mutex> lock(gRulesMutex);
    for (const auto& rule : gRedirectRules) {
        if (path.size() >= rule.sourcePrefix.size() &&
            path.compare(0, rule.sourcePrefix.size(), rule.sourcePrefix) == 0) {
            // Ensure boundary match ('/' or exact)
            if (path.size() == rule.sourcePrefix.size() ||
                path[rule.sourcePrefix.size()] == '/' ||
                rule.sourcePrefix.back() == '/') {
                gRedirectHits.fetch_add(1, std::memory_order_relaxed);
                std::string suffix = path.substr(rule.sourcePrefix.size());
                return rule.targetPrefix + suffix;
            }
        }
    }
    return path;
}

// Original libc function pointers for PLT/GOT hook chain
using OpenFn = int (*)(const char*, int, ...);
using OpenAtFn = int (*)(int, const char*, int, ...);
using AccessFn = int (*)(const char*, int);
using StatFn = int (*)(const char*, struct stat*);

OpenFn gOrigOpen = nullptr;
OpenAtFn gOrigOpenAt = nullptr;
AccessFn gOrigAccess = nullptr;
StatFn gOrigStat = nullptr;

int HookedOpen(const char* pathname, int flags, ...) {
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list args;
        va_start(args, flags);
        mode = static_cast<mode_t>(va_arg(args, int));
        va_end(args);
    }
    std::string redirected = TranslatePathInternal(pathname);
    if (gOrigOpen) {
        return (flags & O_CREAT)
                   ? gOrigOpen(redirected.c_str(), flags, mode)
                   : gOrigOpen(redirected.c_str(), flags);
    }
    return (flags & O_CREAT)
               ? ::open(redirected.c_str(), flags, mode)
               : ::open(redirected.c_str(), flags);
}

int HookedOpenAt(int dirfd, const char* pathname, int flags, ...) {
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list args;
        va_start(args, flags);
        mode = static_cast<mode_t>(va_arg(args, int));
        va_end(args);
    }
    std::string redirected = TranslatePathInternal(pathname);
    if (gOrigOpenAt) {
        return (flags & O_CREAT)
                   ? gOrigOpenAt(dirfd, redirected.c_str(), flags, mode)
                   : gOrigOpenAt(dirfd, redirected.c_str(), flags);
    }
    return (flags & O_CREAT)
               ? ::openat(dirfd, redirected.c_str(), flags, mode)
               : ::openat(dirfd, redirected.c_str(), flags);
}

int HookedAccess(const char* pathname, int mode) {
    std::string redirected = TranslatePathInternal(pathname);
    AccessFn fn = gOrigAccess ? gOrigAccess : ::access;
    return fn(redirected.c_str(), mode);
}

int HookedStat(const char* pathname, struct stat* statbuf) {
    std::string redirected = TranslatePathInternal(pathname);
    StatFn fn = gOrigStat ? gOrigStat : ::stat;
    return fn(redirected.c_str(), statbuf);
}

struct HookTarget {
    const char* symbol;
    void* replacement;
    void** originalSlot;
};

bool PatchGotEntry(void** gotEntry, void* replacement, void** originalSlot) {
    if (!gotEntry || *gotEntry == replacement) {
        return false;
    }
    const long pageSize = sysconf(_SC_PAGESIZE);
    uintptr_t addr = reinterpret_cast<uintptr_t>(gotEntry);
    uintptr_t pageStart = addr & ~(static_cast<uintptr_t>(pageSize) - 1);

    if (mprotect(reinterpret_cast<void*>(pageStart), static_cast<size_t>(pageSize),
                 PROT_READ | PROT_WRITE) != 0) {
        return false;
    }
    if (originalSlot && *originalSlot == nullptr) {
        *originalSlot = *gotEntry;
    }
    *gotEntry = replacement;
    __builtin___clear_cache(reinterpret_cast<char*>(addr),
                            reinterpret_cast<char*>(addr + sizeof(void*)));
    return true;
}

int IteratePhdrCallback(struct dl_phdr_info* info, size_t /*size*/, void* data) {
    if (!info->dlpi_name || info->dlpi_name[0] == '\0') {
        return 0;
    }
    // Only patch guest or non-system libraries to keep host ART/Binder untouched
    std::string libName(info->dlpi_name);
    if (libName.find("/system/") == 0 || libName.find("/apex/") == 0 ||
        libName.find("libvortex_core.so") != std::string::npos) {
        return 0;
    }

    const auto* targets = static_cast<const std::vector<HookTarget>*>(data);
    const ElfW(Dyn)* dyn = nullptr;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const ElfW(Dyn)*>(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 0;

    const char* strTab = nullptr;
    const ElfW(Sym)* symTab = nullptr;
    uintptr_t jmpRelAddr = 0;
    size_t jmpRelSize = 0;
    ElfW(Sword) pltRelType = DT_RELA;

    for (const ElfW(Dyn)* d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_STRTAB:
                strTab = reinterpret_cast<const char*>(info->dlpi_addr + d->d_un.d_ptr);
                break;
            case DT_SYMTAB:
                symTab = reinterpret_cast<const ElfW(Sym)*>(info->dlpi_addr + d->d_un.d_ptr);
                break;
            case DT_JMPREL:
                jmpRelAddr = info->dlpi_addr + d->d_un.d_ptr;
                break;
            case DT_PLTRELSZ:
                jmpRelSize = d->d_un.d_val;
                break;
            case DT_PLTREL:
                pltRelType = static_cast<ElfW(Sword)>(d->d_un.d_val);
                break;
            default:
                break;
        }
    }

    if (!strTab || !symTab || !jmpRelAddr || jmpRelSize == 0) {
        return 0;
    }

#if defined(__LP64__)
    if (pltRelType == DT_RELA) {
        const auto* relas = reinterpret_cast<const ElfW(Rela)*>(jmpRelAddr);
        const size_t count = jmpRelSize / sizeof(ElfW(Rela));
        for (size_t i = 0; i < count; ++i) {
            uint32_t symIdx = ELF64_R_SYM(relas[i].r_info);
            const char* symName = strTab + symTab[symIdx].st_name;
            for (const auto& t : *targets) {
                if (std::strcmp(symName, t.symbol) == 0) {
                    void** gotSlot = reinterpret_cast<void**>(info->dlpi_addr + relas[i].r_offset);
                    PatchGotEntry(gotSlot, t.replacement, t.originalSlot);
                }
            }
        }
    }
#else
    if (pltRelType == DT_REL) {
        const auto* rels = reinterpret_cast<const ElfW(Rel)*>(jmpRelAddr);
        const size_t count = jmpRelSize / sizeof(ElfW(Rel));
        for (size_t i = 0; i < count; ++i) {
            uint32_t symIdx = ELF32_R_SYM(rels[i].r_info);
            const char* symName = strTab + symTab[symIdx].st_name;
            for (const auto& t : *targets) {
                if (std::strcmp(symName, t.symbol) == 0) {
                    void** gotSlot = reinterpret_cast<void**>(info->dlpi_addr + rels[i].r_offset);
                    PatchGotEntry(gotSlot, t.replacement, t.originalSlot);
                }
            }
        }
    }
#endif
    return 0;
}

const char* SignalName(int sig) {
    switch (sig) {
        case SIGSEGV: return "SIGSEGV (Segmentation Fault)";
        case SIGABRT: return "SIGABRT (Abort Signal)";
        case SIGBUS:  return "SIGBUS (Bus Error)";
        default:      return "UNKNOWN_SIGNAL";
    }
}

void GuestNativeSignalHandler(int sig, siginfo_t* info, void* /*ucontext*/) {
    if (!gCrashReportPath.empty()) {
        int fd = ::open(gCrashReportPath.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (fd >= 0) {
            char buf[512];
            int len = snprintf(
                buf, sizeof(buf),
                "SIGNAL=%s\nSIGNUM=%d\nPID=%d\nFAULT_ADDR=%p\nERRNO=%d\n",
                SignalName(sig), sig, static_cast<int>(getpid()),
                info ? info->si_addr : nullptr,
                info ? info->si_errno : 0
            );
            if (len > 0) {
                ::write(fd, buf, static_cast<size_t>(len));
            }
            ::close(fd);
        }
    }

    // Restore default/previous handler and re-raise for clean process termination
    struct sigaction* oldAct = nullptr;
    if (sig == SIGSEGV) oldAct = &gOldSigSegv;
    else if (sig == SIGABRT) oldAct = &gOldSigAbrt;
    else if (sig == SIGBUS) oldAct = &gOldSigBus;

    if (oldAct && oldAct->sa_handler != SIG_DFL && oldAct->sa_handler != SIG_IGN) {
        sigaction(sig, oldAct, nullptr);
    } else {
        signal(sig, SIG_DFL);
    }
    raise(sig);
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_example_vortex_nativebridge_VortexNativeCore_nativeClearRedirectRules(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    std::unique_lock<std::shared_mutex> lock(gRulesMutex);
    gRedirectRules.clear();
}

JNIEXPORT void JNICALL
Java_com_example_vortex_nativebridge_VortexNativeCore_nativeAddRedirectRule(
    JNIEnv* env, jobject /*thiz*/, jstring sourcePrefix, jstring targetPrefix) {
    const char* src = env->GetStringUTFChars(sourcePrefix, nullptr);
    const char* dst = env->GetStringUTFChars(targetPrefix, nullptr);
    if (src && dst) {
        std::unique_lock<std::shared_mutex> lock(gRulesMutex);
        gRedirectRules.push_back(RedirectRule{std::string(src), std::string(dst)});
    }
    if (src) env->ReleaseStringUTFChars(sourcePrefix, src);
    if (dst) env->ReleaseStringUTFChars(targetPrefix, dst);
}

JNIEXPORT jboolean JNICALL
Java_com_example_vortex_nativebridge_VortexNativeCore_nativeInstallIoHooks(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    std::vector<HookTarget> targets = {
        {"open", reinterpret_cast<void*>(HookedOpen), reinterpret_cast<void**>(&gOrigOpen)},
        {"open64", reinterpret_cast<void*>(HookedOpen), reinterpret_cast<void**>(&gOrigOpen)},
        {"openat", reinterpret_cast<void*>(HookedOpenAt), reinterpret_cast<void**>(&gOrigOpenAt)},
        {"access", reinterpret_cast<void*>(HookedAccess), reinterpret_cast<void**>(&gOrigAccess)},
        {"stat", reinterpret_cast<void*>(HookedStat), reinterpret_cast<void**>(&gOrigStat)}
    };
    dl_iterate_phdr(IteratePhdrCallback, &targets);
    gHooksInstalled.store(true, std::memory_order_release);
    LOGI("PLT/GOT IO Redirection hooks installed.");
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_example_vortex_nativebridge_VortexNativeCore_nativeTranslatePath(
    JNIEnv* env, jobject /*thiz*/, jstring inputPath) {
    const char* raw = env->GetStringUTFChars(inputPath, nullptr);
    std::string translated = TranslatePathInternal(raw);
    if (raw) env->ReleaseStringUTFChars(inputPath, raw);
    return env->NewStringUTF(translated.c_str());
}

JNIEXPORT jlong JNICALL
Java_com_example_vortex_nativebridge_VortexNativeCore_nativeGetRedirectHitCount(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    return static_cast<jlong>(gRedirectHits.load(std::memory_order_relaxed));
}

JNIEXPORT void JNICALL
Java_com_example_vortex_nativebridge_VortexNativeCore_nativeInstallCrashGuard(
    JNIEnv* env, jobject /*thiz*/, jstring crashReportPath) {
    std::lock_guard<std::mutex> lock(gCrashMutex);
    const char* path = env->GetStringUTFChars(crashReportPath, nullptr);
    if (path) {
        gCrashReportPath = std::string(path);
        env->ReleaseStringUTFChars(crashReportPath, path);
    }
    struct sigaction sa{};
    sigemptyset(&sa.sa_mask);
    sa.sa_sigaction = GuestNativeSignalHandler;
    sa.sa_flags = SA_SIGINFO | SA_RESETHAND;
    sigaction(SIGSEGV, &sa, &gOldSigSegv);
    sigaction(SIGABRT, &sa, &gOldSigAbrt);
    sigaction(SIGBUS, &sa, &gOldSigBus);
    LOGI("Native signal crash guard armed -> %s", gCrashReportPath.c_str());
}

JNIEXPORT void JNICALL
Java_com_example_vortex_nativebridge_VortexNativeCore_nativeTriggerTestSegfault(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    // Only invoked inside isolated :guest_p0 test harness when user explicitly tests crash isolation
    volatile int* invalidPtr = reinterpret_cast<volatile int*>(0x10);
    *invalidPtr = 42;
}

JNIEXPORT jstring JNICALL
Java_com_example_vortex_nativebridge_VortexNativeCore_nativeGetAbiArch(
    JNIEnv* env, jobject /*thiz*/) {
#if defined(__aarch64__)
    return env->NewStringUTF("arm64-v8a");
#elif defined(__arm__)
    return env->NewStringUTF("armeabi-v7a");
#elif defined(__x86_64__)
    return env->NewStringUTF("x86_64");
#elif defined(__i386__)
    return env->NewStringUTF("x86");
#else
    return env->NewStringUTF("unknown");
#endif
}

JNIEXPORT jboolean JNICALL
Java_com_example_vortex_nativebridge_VortexNativeCore_nativeExemptHiddenApis(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    if (!gJavaVm) {
        return JNI_FALSE;
    }
    std::atomic<bool> ok{false};
    std::thread worker([&ok]() {
        JNIEnv* tEnv = nullptr;
        if (gJavaVm->AttachCurrentThread(&tEnv, nullptr) != JNI_OK || !tEnv) {
            return;
        }
        jclass vmRuntimeCls = tEnv->FindClass("dalvik/system/VMRuntime");
        if (vmRuntimeCls && !tEnv->ExceptionCheck()) {
            jmethodID getRuntimeMid = tEnv->GetStaticMethodID(
                vmRuntimeCls, "getRuntime", "()Ldalvik/system/VMRuntime;");
            jmethodID setExemptionsMid = tEnv->GetMethodID(
                vmRuntimeCls, "setHiddenApiExemptions", "([Ljava/lang/String;)V");
            if (getRuntimeMid && setExemptionsMid && !tEnv->ExceptionCheck()) {
                jobject runtime = tEnv->CallStaticObjectMethod(vmRuntimeCls, getRuntimeMid);
                jclass strCls = tEnv->FindClass("java/lang/String");
                if (runtime && strCls && !tEnv->ExceptionCheck()) {
                    jstring prefix = tEnv->NewStringUTF("L");
                    jobjectArray arr = tEnv->NewObjectArray(1, strCls, prefix);
                    if (arr) {
                        tEnv->CallVoidMethod(runtime, setExemptionsMid, arr);
                        if (!tEnv->ExceptionCheck()) {
                            ok.store(true, std::memory_order_release);
                        }
                        tEnv->DeleteLocalRef(arr);
                    }
                    if (prefix) tEnv->DeleteLocalRef(prefix);
                    tEnv->DeleteLocalRef(strCls);
                }
                if (runtime) tEnv->DeleteLocalRef(runtime);
            }
            tEnv->DeleteLocalRef(vmRuntimeCls);
        }
        if (tEnv->ExceptionCheck()) {
            tEnv->ExceptionClear();
        }
        gJavaVm->DetachCurrentThread();
    });
    worker.join();
    return ok.load(std::memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
}

} // extern "C"

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    gJavaVm = vm;
    return JNI_VERSION_1_6;
}
