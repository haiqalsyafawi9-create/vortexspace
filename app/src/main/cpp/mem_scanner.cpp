#include <jni.h>
#include <android/log.h>
#include <sys/uio.h>
#include <unistd.h>

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

#define LOG_TAG "VortexMemScan"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

struct MemRegion {
    uint64_t start;
    uint64_t end;
    std::string perms;
    std::string label;
};

std::vector<MemRegion> ParseReadableWritableRegions(int pid) {
    std::vector<MemRegion> regions;
    std::string mapsPath = "/proc/" + std::to_string(pid) + "/maps";
    std::ifstream ifs(mapsPath);
    if (!ifs.is_open()) {
        return regions;
    }

    std::string line;
    while (std::getline(ifs, line)) {
        std::istringstream iss(line);
        std::string range, perms, offset, dev, inode, pathname;
        if (!(iss >> range >> perms >> offset >> dev >> inode)) {
            continue;
        }
        std::getline(iss, pathname);
        // Trim leading spaces
        size_t firstChar = pathname.find_first_not_of(" \t");
        std::string label = (firstChar != std::string::npos) ? pathname.substr(firstChar) : "[anon]";

        // Focus on writable private regions (heap, anon, guest .bss/.data)
        if (perms.size() >= 3 && perms[0] == 'r' && perms[1] == 'w' && perms[3] == 'p') {
            // Skip GPU/driver device mappings
            if (label.find("/dev/") == 0 || label.find("/dmabuf") != std::string::npos) {
                continue;
            }
            size_t dash = range.find('-');
            if (dash != std::string::npos) {
                uint64_t start = std::strtoull(range.substr(0, dash).c_str(), nullptr, 16);
                uint64_t end = std::strtoull(range.substr(dash + 1).c_str(), nullptr, 16);
                if (end > start && (end - start) <= 64ULL * 1024ULL * 1024ULL) {
                    regions.push_back(MemRegion{start, end, perms, label});
                }
            }
        }
    }
    return regions;
}

bool ReadTargetMemory(int pid, uint64_t addr, void* outBuf, size_t size) {
    if (pid == getpid()) {
        std::memcpy(outBuf, reinterpret_cast<const void*>(addr), size);
        return true;
    }
    struct iovec local{outBuf, size};
    struct iovec remote{reinterpret_cast<void*>(addr), size};
    ssize_t n = process_vm_readv(pid, &local, 1, &remote, 1, 0);
    return n == static_cast<ssize_t>(size);
}

bool WriteTargetMemory(int pid, uint64_t addr, const void* inBuf, size_t size) {
    if (pid == getpid()) {
        std::memcpy(reinterpret_cast<void*>(addr), inBuf, size);
        return true;
    }
    struct iovec local{const_cast<void*>(inBuf), size};
    struct iovec remote{reinterpret_cast<void*>(addr), size};
    ssize_t n = process_vm_writev(pid, &local, 1, &remote, 1, 0);
    return n == static_cast<ssize_t>(size);
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_example_vortex_memscan_NativeMemoryScanner_nativeCountWritableRegions(
    JNIEnv* /*env*/, jobject /*thiz*/, jint pid) {
    int targetPid = (pid <= 0) ? getpid() : static_cast<int>(pid);
    auto regions = ParseReadableWritableRegions(targetPid);
    return static_cast<jint>(regions.size());
}

JNIEXPORT jlongArray JNICALL
Java_com_example_vortex_memscan_NativeMemoryScanner_nativeScanInt32(
    JNIEnv* env, jobject /*thiz*/, jint pid, jint targetValue, jint maxResults) {
    int targetPid = (pid <= 0) ? getpid() : static_cast<int>(pid);
    auto regions = ParseReadableWritableRegions(targetPid);
    std::vector<jlong> matches;
    const size_t limit = static_cast<size_t>(maxResults > 0 ? maxResults : 512);
    const size_t chunkSize = 64 * 1024;
    std::vector<uint8_t> buffer(chunkSize);

    for (const auto& r : regions) {
        for (uint64_t addr = r.start; addr < r.end && matches.size() < limit; addr += chunkSize) {
            size_t toRead = static_cast<size_t>(
                std::min<uint64_t>(chunkSize, r.end - addr));
            if (toRead < sizeof(int32_t)) break;
            if (!ReadTargetMemory(targetPid, addr, buffer.data(), toRead)) {
                continue;
            }
            for (size_t off = 0; off + sizeof(int32_t) <= toRead; off += sizeof(int32_t)) {
                int32_t val = 0;
                std::memcpy(&val, buffer.data() + off, sizeof(int32_t));
                if (val == targetValue) {
                    matches.push_back(static_cast<jlong>(addr + off));
                    if (matches.size() >= limit) break;
                }
            }
        }
        if (matches.size() >= limit) break;
    }

    jlongArray out = env->NewLongArray(static_cast<jsize>(matches.size()));
    if (!matches.empty()) {
        env->SetLongArrayRegion(out, 0, static_cast<jsize>(matches.size()), matches.data());
    }
    return out;
}

JNIEXPORT jlongArray JNICALL
Java_com_example_vortex_memscan_NativeMemoryScanner_nativeRefineInt32(
    JNIEnv* env, jobject /*thiz*/, jint pid, jlongArray previousAddresses, jint newValue) {
    int targetPid = (pid <= 0) ? getpid() : static_cast<int>(pid);
    jsize len = env->GetArrayLength(previousAddresses);
    jlong* addrs = env->GetLongArrayElements(previousAddresses, nullptr);
    std::vector<jlong> refined;
    if (addrs) {
        for (jsize i = 0; i < len; ++i) {
            int32_t current = 0;
            if (ReadTargetMemory(targetPid, static_cast<uint64_t>(addrs[i]), &current, sizeof(int32_t))) {
                if (current == newValue) {
                    refined.push_back(addrs[i]);
                }
            }
        }
        env->ReleaseLongArrayElements(previousAddresses, addrs, JNI_ABORT);
    }
    jlongArray out = env->NewLongArray(static_cast<jsize>(refined.size()));
    if (!refined.empty()) {
        env->SetLongArrayRegion(out, 0, static_cast<jsize>(refined.size()), refined.data());
    }
    return out;
}

JNIEXPORT jint JNICALL
Java_com_example_vortex_memscan_NativeMemoryScanner_nativeReadInt32(
    JNIEnv* /*env*/, jobject /*thiz*/, jint pid, jlong address) {
    int targetPid = (pid <= 0) ? getpid() : static_cast<int>(pid);
    int32_t val = 0;
    ReadTargetMemory(targetPid, static_cast<uint64_t>(address), &val, sizeof(int32_t));
    return val;
}

JNIEXPORT jboolean JNICALL
Java_com_example_vortex_memscan_NativeMemoryScanner_nativeWriteInt32(
    JNIEnv* /*env*/, jobject /*thiz*/, jint pid, jlong address, jint newValue) {
    int targetPid = (pid <= 0) ? getpid() : static_cast<int>(pid);
    int32_t v = static_cast<int32_t>(newValue);
    return WriteTargetMemory(targetPid, static_cast<uint64_t>(address), &v, sizeof(int32_t))
               ? JNI_TRUE
               : JNI_FALSE;
}

} // extern "C"
