#include <android/api-level.h>
#include <dirent.h>
#include <endian.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>

#include <algorithm>
#include <string>
#include <utility>
#include <vector>

#include "zygisk.hpp"

namespace {

#ifndef MODULE_PKG
#define MODULE_PKG "io.github.ascare.autoqqpet"
#endif

constexpr const char *kTargetProcess = "com.tencent.mobileqq";
constexpr const char *kTargetDataSuffix = "/com.tencent.mobileqq";
constexpr const char *kModulePkg = MODULE_PKG;
constexpr const char *kEntryClass = "io.github.juwanhwang.autoqqpet.hook.ZygiskEntry";
constexpr const char *kEntryMethod = "start";
constexpr const char *kEntrySig = "()V";

constexpr uint8_t kCmdFetchDex = 0x44; // 'D'
constexpr uint32_t kMaxDexCount = 16;
constexpr uint32_t kMaxDexSize = 32U * 1024U * 1024U; // 32 MB per dex

bool read_all(int fd, void *buf, size_t len) {
    auto *p = static_cast<uint8_t *>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t n = read(fd, p + done, len - done);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

bool write_all(int fd, const void *buf, size_t len) {
    const auto *p = static_cast<const uint8_t *>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t n = write(fd, p + done, len - done);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

bool ends_with(const char *str, const char *suffix) {
    if (!str || !suffix) return false;
    size_t slen = strlen(str);
    size_t flen = strlen(suffix);
    return slen >= flen && memcmp(str + slen - flen, suffix, flen) == 0;
}

bool starts_with(const char *str, const char *prefix) {
    if (!str || !prefix) return false;
    size_t plen = strlen(prefix);
    return strncmp(str, prefix, plen) == 0;
}

// ── Companion 侧（Root 守护进程）：定位 base.apk 并从 ZIP 中提取 classes*.dex ──

bool is_pkg_dir_name(const char *name) {
    size_t pkg_len = strlen(kModulePkg);
    return strncmp(name, kModulePkg, pkg_len) == 0 &&
           (name[pkg_len] == '-' || name[pkg_len] == '\0');
}

void consider_apk_candidate(const std::string &dir_path, std::string &best_path, time_t &best_mtime) {
    std::string apk = dir_path + "/base.apk";
    struct stat st {};
    if (stat(apk.c_str(), &st) != 0 || !S_ISREG(st.st_mode)) return;
    // 仅接受 system(1000) 或 root(0) 所有的正规安装 APK，防止非特权目录伪造
    if (st.st_uid != 1000 && st.st_uid != 0) return;
    if (best_path.empty() || st.st_mtime >= best_mtime) {
        best_path = apk;
        best_mtime = st.st_mtime;
    }
}

std::string find_module_apk() {
    DIR *root = opendir("/data/app");
    if (!root) return {};

    std::string best_path;
    time_t best_mtime = 0;

    while (struct dirent *ent = readdir(root)) {
        const char *name = ent->d_name;
        if (name[0] == '.') continue;

        if (is_pkg_dir_name(name)) {
            // Android 8 ~ 10: /data/app/<pkg>-<hash>/base.apk
            consider_apk_candidate(std::string("/data/app/") + name, best_path, best_mtime);
        } else if (starts_with(name, "~~")) {
            // Android 11+: /data/app/~~<hash>/<pkg>-<hash>/base.apk
            std::string sub_path = std::string("/data/app/") + name;
            DIR *sub = opendir(sub_path.c_str());
            if (!sub) continue;
            while (struct dirent *sub_ent = readdir(sub)) {
                if (sub_ent->d_name[0] == '.') continue;
                if (is_pkg_dir_name(sub_ent->d_name)) {
                    consider_apk_candidate(sub_path + "/" + sub_ent->d_name, best_path, best_mtime);
                }
            }
            closedir(sub);
        }
    }
    closedir(root);
    return best_path;
}

inline uint16_t read_le16(const uint8_t *p) {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

inline uint32_t read_le32(const uint8_t *p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

// 匹配 classes.dex (索引 1)、classes2.dex (索引 2)、classes3.dex ...，非 dex 返回 0
int parse_classes_dex_index(const std::string &name) {
    if (name == "classes.dex") return 1;
    if (name.size() <= 11) return 0; // "classes" + digit(s) + ".dex"
    if (name.compare(0, 7, "classes") != 0) return 0;
    if (name.compare(name.size() - 4, 4, ".dex") != 0) return 0;
    std::string num = name.substr(7, name.size() - 11);
    int idx = 0;
    for (char c : num) {
        if (c < '0' || c > '9') return 0;
        idx = idx * 10 + (c - '0');
        if (idx > 64) return 0;
    }
    return idx >= 2 ? idx : 0;
}

bool inflate_raw_deflate(const uint8_t *src, size_t src_len, std::vector<uint8_t> &dst, size_t expected_len) {
    dst.resize(expected_len);
    z_stream zs {};
    zs.next_in = const_cast<Bytef *>(reinterpret_cast<const Bytef *>(src));
    zs.avail_in = static_cast<uInt>(src_len);
    zs.next_out = reinterpret_cast<Bytef *>(dst.data());
    zs.avail_out = static_cast<uInt>(expected_len);

    if (inflateInit2(&zs, -MAX_WBITS) != Z_OK) {
        dst.clear();
        return false;
    }
    int ret = inflate(&zs, Z_FINISH);
    size_t out_size = zs.total_out;
    inflateEnd(&zs);

    if (ret != Z_STREAM_END || out_size != expected_len) {
        dst.clear();
        return false;
    }
    return true;
}

bool extract_dex_entries_from_apk(const std::string &apk_path, std::vector<std::vector<uint8_t>> &out_dexes) {
    int fd = open(apk_path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;

    struct stat st {};
    if (fstat(fd, &st) != 0 || st.st_size < 22 || st.st_size > 128LL * 1024LL * 1024LL) {
        close(fd);
        return false;
    }
    const size_t file_size = static_cast<size_t>(st.st_size);

    // 1. 从文件末尾查找 EOCD (0x06054b50)
    const size_t tail_len = std::min<size_t>(file_size, 65535 + 22);
    std::vector<uint8_t> tail(tail_len);
    if (pread(fd, tail.data(), tail_len, static_cast<off_t>(file_size - tail_len)) != static_cast<ssize_t>(tail_len)) {
        close(fd);
        return false;
    }

    size_t eocd_pos = tail_len;
    for (size_t i = tail_len - 22; ; --i) {
        if (read_le32(tail.data() + i) == 0x06054b50U) {
            uint16_t comment_len = read_le16(tail.data() + i + 20);
            if (i + 22 + comment_len == tail_len) {
                eocd_pos = i;
                break;
            }
        }
        if (i == 0) break;
    }
    if (eocd_pos == tail_len) {
        close(fd);
        return false;
    }

    const uint16_t cd_entries = read_le16(tail.data() + eocd_pos + 10);
    const uint32_t cd_size = read_le32(tail.data() + eocd_pos + 12);
    const uint32_t cd_offset = read_le32(tail.data() + eocd_pos + 16);
    if (static_cast<uint64_t>(cd_offset) + cd_size > file_size || cd_size > 16U * 1024U * 1024U) {
        close(fd);
        return false;
    }

    // 2. 读取 Central Directory
    std::vector<uint8_t> cd(cd_size);
    if (pread(fd, cd.data(), cd_size, static_cast<off_t>(cd_offset)) != static_cast<ssize_t>(cd_size)) {
        close(fd);
        return false;
    }

    struct DexMeta {
        int index;
        uint16_t method;
        uint32_t comp_size;
        uint32_t uncomp_size;
        uint32_t local_hdr_offset;
    };
    std::vector<DexMeta> metas;

    size_t pos = 0;
    for (uint16_t i = 0; i < cd_entries && pos + 46 <= cd_size; ++i) {
        if (read_le32(cd.data() + pos) != 0x02014b50U) break;
        const uint16_t method = read_le16(cd.data() + pos + 10);
        const uint32_t comp_size = read_le32(cd.data() + pos + 20);
        const uint32_t uncomp_size = read_le32(cd.data() + pos + 24);
        const uint16_t name_len = read_le16(cd.data() + pos + 28);
        const uint16_t extra_len = read_le16(cd.data() + pos + 30);
        const uint16_t comment_len = read_le16(cd.data() + pos + 32);
        const uint32_t local_off = read_le32(cd.data() + pos + 42);

        if (pos + 46 + name_len + extra_len + comment_len > cd_size) break;
        std::string name(reinterpret_cast<const char *>(cd.data() + pos + 46), name_len);
        pos += 46 + name_len + extra_len + comment_len;

        int idx = parse_classes_dex_index(name);
        if (idx > 0 && uncomp_size >= 112 && uncomp_size <= kMaxDexSize && (method == 0 || method == 8)) {
            metas.push_back({idx, method, comp_size, uncomp_size, local_off});
        }
    }

    if (metas.empty() || metas.size() > kMaxDexCount) {
        close(fd);
        return false;
    }

    std::sort(metas.begin(), metas.end(), [](const DexMeta &a, const DexMeta &b) {
        return a.index < b.index;
    });

    // 3. 逐个读取并解压为原始 DEX 字节
    for (const auto &m : metas) {
        uint8_t lfh[30];
        if (static_cast<uint64_t>(m.local_hdr_offset) + sizeof(lfh) > file_size) {
            close(fd);
            return false;
        }
        if (pread(fd, lfh, sizeof(lfh), static_cast<off_t>(m.local_hdr_offset)) != static_cast<ssize_t>(sizeof(lfh))) {
            close(fd);
            return false;
        }
        if (read_le32(lfh) != 0x04034b50U) {
            close(fd);
            return false;
        }
        const uint16_t lfh_name_len = read_le16(lfh + 26);
        const uint16_t lfh_extra_len = read_le16(lfh + 28);
        const uint64_t data_off = static_cast<uint64_t>(m.local_hdr_offset) + 30 + lfh_name_len + lfh_extra_len;
        if (data_off + m.comp_size > file_size) {
            close(fd);
            return false;
        }

        std::vector<uint8_t> raw(m.comp_size);
        if (pread(fd, raw.data(), m.comp_size, static_cast<off_t>(data_off)) != static_cast<ssize_t>(m.comp_size)) {
            close(fd);
            return false;
        }

        std::vector<uint8_t> dex;
        if (m.method == 0) {
            if (raw.size() != m.uncomp_size) {
                close(fd);
                return false;
            }
            dex = std::move(raw);
        } else {
            if (!inflate_raw_deflate(raw.data(), raw.size(), dex, m.uncomp_size)) {
                close(fd);
                return false;
            }
        }

        // 校验 DEX 魔数 "dex\n"
        if (dex.size() < 8 || memcmp(dex.data(), "dex\n", 4) != 0) {
            close(fd);
            return false;
        }
        out_dexes.push_back(std::move(dex));
    }

    close(fd);
    return !out_dexes.empty();
}

void companion_handler(int client_fd) {
    uint8_t cmd = 0;
    if (!read_all(client_fd, &cmd, 1) || cmd != kCmdFetchDex) {
        return;
    }

    std::vector<std::vector<uint8_t>> dexes;
    std::string apk_path = find_module_apk();
    if (!apk_path.empty()) {
        extract_dex_entries_from_apk(apk_path, dexes);
    }

    uint32_t count = static_cast<uint32_t>(dexes.size());
    if (!write_all(client_fd, &count, sizeof(count))) return;

    for (const auto &dex : dexes) {
        uint32_t len = static_cast<uint32_t>(dex.size());
        if (!write_all(client_fd, &len, sizeof(len))) return;
        if (len > 0 && !write_all(client_fd, dex.data(), len)) return;
    }
}

// ── Zygisk 注入模块（目标进程侧）──────────────────────────────────────────────

class AutoqqpetModule : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        api_ = api;
        env_ = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        if (!args || !args->nice_name) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        const char *proc = env_->GetStringUTFChars(args->nice_name, nullptr);
        bool is_target = (proc != nullptr && strcmp(proc, kTargetProcess) == 0);
        if (proc) env_->ReleaseStringUTFChars(args->nice_name, proc);

        if (!is_target) {
            // 非 QQ 主进程（含 QQ 全部子进程 :MSF / :tool 等）立即卸载，零残留
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        if (args->app_data_dir) {
            const char *data_dir = env_->GetStringUTFChars(args->app_data_dir, nullptr);
            bool dir_ok = (data_dir != nullptr && ends_with(data_dir, kTargetDataSuffix));
            if (data_dir) env_->ReleaseStringUTFChars(args->app_data_dir, data_dir);
            if (!dir_ok) {
                api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
                return;
            }
        }

        // 确保 Magisk / Zygisk 挂载对 QQ 进程不可见
        api_->setOption(zygisk::Option::FORCE_DENYLIST_UNMOUNT);

        // 在进入应用沙盒前通过 Companion 获取内存 DEX 字节（QQ 进程本身不打开任何模块 APK 文件）
        int fd = api_->connectCompanion();
        if (fd < 0) {
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
            return;
        }

        bool ok = fetch_dexes_from_companion(fd);
        close(fd);

        if (ok && !dex_buffers_.empty()) {
            should_inject_ = true;
        } else {
            clear_dex_buffers();
            api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
        }
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *) override {
        // 无论成功与否，本模块不留任何 JNI/PLT/ART Hook，postAppSpecialize 返回后立即 dlclose 卸载 .so
        api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);

        if (!should_inject_ || dex_buffers_.empty()) {
            clear_dex_buffers();
            return;
        }

        inject_in_memory_dex();
        clear_dex_buffers();
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs *) override {
        api_->setOption(zygisk::Option::DLCLOSE_MODULE_LIBRARY);
    }

private:
    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
    bool should_inject_ = false;
    std::vector<std::vector<uint8_t>> dex_buffers_;

    void clear_dex_buffers() {
        for (auto &buf : dex_buffers_) {
            if (!buf.empty()) memset(buf.data(), 0, buf.size());
        }
        dex_buffers_.clear();
        dex_buffers_.shrink_to_fit();
    }

    bool fetch_dexes_from_companion(int fd) {
        if (!write_all(fd, &kCmdFetchDex, 1)) return false;

        uint32_t count = 0;
        if (!read_all(fd, &count, sizeof(count))) return false;
        if (count == 0 || count > kMaxDexCount) return false;

        dex_buffers_.reserve(count);
        for (uint32_t i = 0; i < count; ++i) {
            uint32_t len = 0;
            if (!read_all(fd, &len, sizeof(len))) return false;
            if (len < 112 || len > kMaxDexSize) return false;
            std::vector<uint8_t> buf(len);
            if (!read_all(fd, buf.data(), len)) return false;
            dex_buffers_.push_back(std::move(buf));
        }
        return true;
    }

    void clear_exception() {
        if (env_->ExceptionCheck()) {
            env_->ExceptionClear();
        }
    }

    void inject_in_memory_dex() {
        jclass bb_cls = env_->FindClass("java/nio/ByteBuffer");
        jclass cl_cls = env_->FindClass("java/lang/ClassLoader");
        jclass imdcl_cls = env_->FindClass("dalvik/system/InMemoryDexClassLoader");
        if (!bb_cls || !cl_cls || !imdcl_cls) {
            clear_exception();
            return;
        }

        jmethodID alloc_direct = env_->GetStaticMethodID(bb_cls, "allocateDirect", "(I)Ljava/nio/ByteBuffer;");
        jmethodID get_sys_cl = env_->GetStaticMethodID(cl_cls, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
        jmethodID load_class = env_->GetMethodID(cl_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
        if (!alloc_direct || !get_sys_cl || !load_class) {
            clear_exception();
            return;
        }

        jobject sys_cl = env_->CallStaticObjectMethod(cl_cls, get_sys_cl);
        if (!sys_cl || env_->ExceptionCheck()) {
            clear_exception();
            return;
        }

        // 把 DEX 字节拷入 Java 托管的 DirectByteBuffer：与 .so 地址空间完全解耦，dlclose 后零悬空指针风险
        std::vector<jobject> java_bufs;
        java_bufs.reserve(dex_buffers_.size());
        for (auto &raw : dex_buffers_) {
            jobject bb = env_->CallStaticObjectMethod(bb_cls, alloc_direct, static_cast<jint>(raw.size()));
            if (!bb || env_->ExceptionCheck()) {
                clear_exception();
                return;
            }
            void *dst = env_->GetDirectBufferAddress(bb);
            if (!dst) return;
            memcpy(dst, raw.data(), raw.size());
            memset(raw.data(), 0, raw.size());
            java_bufs.push_back(bb);
        }

        jobject dex_loader = nullptr;
        if (java_bufs.size() == 1) {
            // 单 DEX 构造器：兼容 Android 8.0+ (API 26+)
            jmethodID ctor = env_->GetMethodID(
                imdcl_cls, "<init>", "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
            if (ctor) {
                dex_loader = env_->NewObject(imdcl_cls, ctor, java_bufs[0], sys_cl);
            }
        } else {
            // 多 DEX 构造器：Android 8.1+ (API 27+)
            jmethodID ctor = env_->GetMethodID(
                imdcl_cls, "<init>", "([Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
            if (ctor) {
                jobjectArray arr = env_->NewObjectArray(static_cast<jsize>(java_bufs.size()), bb_cls, nullptr);
                if (arr) {
                    for (size_t i = 0; i < java_bufs.size(); ++i) {
                        env_->SetObjectArrayElement(arr, static_cast<jsize>(i), java_bufs[i]);
                    }
                    dex_loader = env_->NewObject(imdcl_cls, ctor, arr, sys_cl);
                    env_->DeleteLocalRef(arr);
                }
            }
        }

        for (jobject bb : java_bufs) env_->DeleteLocalRef(bb);
        env_->DeleteLocalRef(sys_cl);

        if (!dex_loader || env_->ExceptionCheck()) {
            clear_exception();
            return;
        }

        jstring cls_name = env_->NewStringUTF(kEntryClass);
        auto entry_cls = static_cast<jclass>(env_->CallObjectMethod(dex_loader, load_class, cls_name));
        env_->DeleteLocalRef(cls_name);

        if (entry_cls && !env_->ExceptionCheck()) {
            jmethodID start_id = env_->GetStaticMethodID(entry_cls, kEntryMethod, kEntrySig);
            if (start_id && !env_->ExceptionCheck()) {
                env_->CallStaticVoidMethod(entry_cls, start_id);
            }
            env_->DeleteLocalRef(entry_cls);
        }

        clear_exception();
        env_->DeleteLocalRef(dex_loader);
    }
};

} // namespace

REGISTER_ZYGISK_MODULE(AutoqqpetModule)
REGISTER_ZYGISK_COMPANION(companion_handler)
