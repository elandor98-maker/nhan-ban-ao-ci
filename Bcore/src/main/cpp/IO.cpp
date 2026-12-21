



#include "IO.h"
#include "Log.h"

#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

jmethodID getAbsolutePathMethodId;

list<IO::RelocateInfo> relocate_rule;

char *replace(const char *str, const char *src, const char *dst) {
    const char *pos = str;
    int count = 0;
    while ((pos = strstr(pos, src))) {
        count++;
        pos += strlen(src);
    }

    size_t result_len = strlen(str) + (strlen(dst) - strlen(src)) * count + 1;
    char *result = (char *) malloc(result_len);
    memset(result, 0, strlen(result));

    const char *left = str;
    const char *right = nullptr;

    while ((right = strstr(left, src))) {
        strncat(result, left, right - left);
        strcat(result, dst);
        right += strlen(src);
        left = right;
    }
    strcat(result, left);
    return result;
}

namespace {

// Lexically resolve "." and ".." segments (and duplicate slashes).
// 1.13 cross-review: the old bypass was
// !strstr(__path, "/blackbox/"), so "/sdcard/blackbox/../Pictures/x"
// skipped relocation and the kernel resolved it to the REAL
// Pictures directory. Paths are normalized before any bypass or
// rule matching now, mirroring IOCore.normalizePath in Java.
std::string normalizePath(const char *path) {
    bool absolute = path[0] == '/';
    std::vector<std::string> segments;
    std::string current;
    auto flush = [&]() {
        if (current.empty() || current == ".") {
            // skip
        } else if (current == "..") {
            if (!segments.empty() && segments.back() != "..") {
                segments.pop_back();
            } else if (!absolute) {
                segments.push_back(current);
            }
            // Absolute path: ".." at the root stays at the root.
        } else {
            segments.push_back(current);
        }
        current.clear();
    };
    for (const char *p = path; ; ++p) {
        if (*p == '/' || *p == '\0') {
            flush();
            if (*p == '\0') {
                break;
            }
        } else {
            current += *p;
        }
    }
    std::string joined;
    for (size_t i = 0; i < segments.size(); ++i) {
        if (i > 0) {
            joined += '/';
        }
        joined += segments[i];
    }
    if (absolute) {
        return "/" + joined;
    }
    return joined.empty() ? "." : joined;
}

// True when key is a whole path prefix of path (exact match or
// followed by '/'), so "/sdcard" never matches "/sdcard2/...".
bool isPathPrefix(const std::string &path, const char *key) {
    size_t keyLen = strlen(key);
    if (path.size() < keyLen || path.compare(0, keyLen, key) != 0) {
        return false;
    }
    return path.size() == keyLen || path[keyLen] == '/';
}

char *dupString(const std::string &value) {
    char *result = (char *) malloc(value.size() + 1);
    if (result != nullptr) {
        memcpy(result, value.c_str(), value.size() + 1);
    }
    return result;
}

}  // namespace

const char *IO::redirectPath(const char *__path) {
    if (__path == nullptr) {
        return __path;
    }

    if (strstr(__path, "resource-cache")) {
        ALOGD("Blocking resource-cache path: %s", __path);
        return "/dev/null";
    }


    if (strstr(__path, "@idmap")) {
        ALOGD("Blocking idmap path: %s", __path);
        return "/dev/null";
    }


    if (strstr(__path, "systemui") && (strstr(__path, ".frro") || strstr(__path, "-accent-") || strstr(__path, "-dynamic-") || strstr(__path, "-neutral-"))) {
        ALOGD("Blocking systemui problematic path: %s", __path);
        return "/dev/null";
    }


    if (strstr(__path, "data@resource-cache@")) {
        ALOGD("Blocking data@resource-cache@ pattern: %s", __path);
        return "/dev/null";
    }


    if (strstr(__path, ".frro")) {
        ALOGD("Blocking .frro file: %s", __path);
        return "/dev/null";
    }


    if (strstr(__path, "systemui")) {
        ALOGD("Blocking systemui path: %s", __path);
        return "/dev/null";
    }

    std::string normalized = normalizePath(__path);

    // Already inside the virtual tree: the normalized path lies
    // under one of the relocation destinations (the virtual data
    // dir, external virtual dir, native lib dir, profiles dir).
    // Merely containing "/blackbox/" before a ".." no longer
    // bypasses anything -- normalization already resolved it.
    list<IO::RelocateInfo>::iterator iterator;
    for (iterator = relocate_rule.begin(); iterator != relocate_rule.end(); ++iterator) {
        IO::RelocateInfo info = *iterator;
        if (info.relocatePath != nullptr && isPathPrefix(normalized, info.relocatePath)) {
            return dupString(normalized);
        }
    }
    // Longest matching target prefix wins, matched at a segment
    // boundary from the start of the path (the old code matched
    // the target anywhere via strstr and replaced every
    // occurrence).
    const IO::RelocateInfo *best = nullptr;
    size_t bestLen = 0;
    for (iterator = relocate_rule.begin(); iterator != relocate_rule.end(); ++iterator) {
        IO::RelocateInfo &info = *iterator;
        if (info.targetPath == nullptr) {
            continue;
        }
        size_t targetLen = strlen(info.targetPath);
        if (targetLen > bestLen && isPathPrefix(normalized, info.targetPath)) {
            best = &info;
            bestLen = targetLen;
        }
    }
    if (best != nullptr) {
        return dupString(std::string(best->relocatePath) + normalized.substr(bestLen));
    }
    // No rule matched. Still hand back the normalized form when it
    // differs, so no caller string-checks a path that still
    // contains ".." segments.
    if (normalized != __path) {
        return dupString(normalized);
    }
    return __path;
}

jstring IO::redirectPath(JNIEnv *env, jstring path) {




    return BoxCore::redirectPathString(env, path);
}

jobject IO::redirectPath(JNIEnv *env, jobject path) {






    return BoxCore::redirectPathFile(env, path);
}

void IO::addRule(const char *targetPath, const char *relocatePath) {
    IO::RelocateInfo info{};
    info.targetPath = targetPath;
    info.relocatePath = relocatePath;
    relocate_rule.push_back(info);
}

void IO::init(JNIEnv *env) {
    jclass tmpFile = env->FindClass("java/io/File");
    getAbsolutePathMethodId = env->GetMethodID(tmpFile, "getAbsolutePath", "()Ljava/lang/String;");
}
