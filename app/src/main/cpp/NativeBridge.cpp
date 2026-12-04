#include <jni.h>
#include <android/log.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>

#include <array>
#include <cstdlib>
#include <future>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <deque>
#include <filesystem>
#include <functional>
#include <iomanip>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include "zerotier/include/ZeroTierOne.h"
#include "zerotier/node/World.hpp"

namespace {
constexpr char kTag[] = "ZeroTierNova";
constexpr uint64_t kBroadcastMac = 0xffffffffffffULL;
constexpr uint64_t kZeroTierMulticastMac = 0x01005e000000ULL;
constexpr unsigned int kEtherTypeArp = 0x0806;
constexpr unsigned int kEtherTypeIpv4 = 0x0800;
constexpr unsigned int kEtherTypeIpv6 = 0x86dd;

int64_t monotonicMillis()
{
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
}

std::string hexId(uint64_t id, unsigned int width)
{
    std::ostringstream out;
    out << std::hex << std::nouppercase << std::setw(width) << std::setfill('0') << id;
    return out.str();
}

// Produce ASCII JSON so NewStringUTF never receives untrusted, standard UTF-8
// where JNI expects modified UTF-8. Supplementary characters use surrogate escapes.
void appendJsonString(std::ostringstream& out, const char* value, size_t capacity)
{
    static const char hex[] = "0123456789abcdef";
    const auto escape = [&](uint32_t ch) {
        out << "\\u" << hex[(ch >> 12) & 15] << hex[(ch >> 8) & 15]
            << hex[(ch >> 4) & 15] << hex[ch & 15];
    };
    out << '"';
    for (size_t index = 0; index < capacity && value[index]; ++index) {
        const unsigned char c = static_cast<unsigned char>(value[index]);
        if (c == '"' || c == '\\') {
            out << '\\' << static_cast<char>(c);
        } else if (c >= 0x20 && c <= 0x7e) {
            out << static_cast<char>(c);
        } else if (c < 0x80) {
            escape(c);
        } else {
            const size_t count = c >= 0xc2 && c <= 0xdf ? 2 : c >= 0xe0 && c <= 0xef ? 3 : c >= 0xf0 && c <= 0xf4 ? 4 : 0;
            bool valid = count != 0 && count <= capacity - index;
            uint32_t codePoint = c & (0x7f >> count);
            for (size_t offset = 1; valid && offset < count; ++offset) {
                const unsigned char next = static_cast<unsigned char>(value[index + offset]);
                valid = (next & 0xc0) == 0x80;
                codePoint = (codePoint << 6) | (next & 0x3f);
            }
            if (!valid || (count == 3 && codePoint < 0x800) || (count == 4 && codePoint < 0x10000) ||
                (codePoint >= 0xd800 && codePoint <= 0xdfff) || codePoint > 0x10ffff) {
                escape(0xfffd);
                continue;
            }
            index += count - 1;
            if (codePoint < 0x10000) {
                escape(codePoint);
            } else {
                const uint32_t scalar = codePoint - 0x10000;
                escape(0xd800 | (scalar >> 10));
                escape(0xdc00 | (scalar & 0x3ff));
            }
        }
    }
    out << '"';
}

bool ensureDirectory(const std::string& path);

std::string statePath(int type, const uint64_t id[2], bool customPlanet)
{
    switch (type) {
        case ZT_STATE_OBJECT_IDENTITY_PUBLIC: return "identity.public";
        case ZT_STATE_OBJECT_IDENTITY_SECRET: return "identity.secret";
        case ZT_STATE_OBJECT_PLANET: return customPlanet ? "custom.planet" : "planet";
        case ZT_STATE_OBJECT_MOON: return "moons.d/" + hexId(id[0], 16) + ".moon";
        case ZT_STATE_OBJECT_PEER: return "peers.d/" + hexId(id[0], 10);
        case ZT_STATE_OBJECT_NETWORK_CONFIG: return "networks.d/" + hexId(id[0], 16) + ".conf";
        default: return {};
    }
}

bool parseWorld(const uint8_t* bytes, size_t length, ZeroTier::World& world)
{
    if (!bytes || length == 0 || length > ZT_WORLD_MAX_SERIALIZED_LENGTH) return false;
    try {
        ZeroTier::Buffer<ZT_WORLD_MAX_SERIALIZED_LENGTH> buffer(bytes, static_cast<unsigned int>(length));
        return world.deserialize(buffer, 0) == length &&
            (world.type() == ZeroTier::World::TYPE_PLANET || world.type() == ZeroTier::World::TYPE_MOON) &&
            world.id() != 0;
    } catch (...) {
        return false;
    }
}

bool readRegularFile(const std::string& path, size_t maxLength, std::vector<uint8_t>& output)
{
    const int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return false;
    struct stat fileInfo{};
    if (fstat(fd, &fileInfo) != 0 || !S_ISREG(fileInfo.st_mode) || fileInfo.st_size <= 0 ||
        static_cast<uint64_t>(fileInfo.st_size) > maxLength) {
        close(fd);
        return false;
    }
    output.resize(static_cast<size_t>(fileInfo.st_size));
    size_t remaining = output.size();
    uint8_t* cursor = output.data();
    while (remaining) {
        const ssize_t count = read(fd, cursor, remaining);
        if (count < 0) {
            if (errno == EINTR) continue;
            close(fd);
            output.clear();
            return false;
        }
        if (count == 0) break;
        cursor += count;
        remaining -= static_cast<size_t>(count);
    }
    close(fd);
    if (remaining != 0) output.clear();
    return remaining == 0;
}

bool writeAtomicFile(const std::string& path, const uint8_t* bytes, size_t length)
{
    constexpr size_t kMaximumStateObjectSize = 16 * 1024 * 1024;
    if (!bytes || length == 0 || length > kMaximumStateObjectSize) return false;
    const auto slash = path.find_last_of('/');
    if (slash == std::string::npos || !ensureDirectory(path.substr(0, slash))) return false;
    static std::atomic<uint64_t> sequence{0};
    const std::string temporary = path + ".tmp." + std::to_string(getpid()) + "." +
        std::to_string(sequence.fetch_add(1));
    const int fd = open(temporary.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) return false;
    size_t remaining = length;
    const uint8_t* cursor = bytes;
    bool okay = true;
    while (remaining) {
        const ssize_t written = write(fd, cursor, remaining);
        if (written < 0) {
            if (errno == EINTR) continue;
            okay = false;
            break;
        }
        cursor += written;
        remaining -= static_cast<size_t>(written);
    }
    if (!okay || remaining != 0 || fsync(fd) != 0 || fchmod(fd, 0600) != 0) okay = false;
    close(fd);
    if (okay && rename(temporary.c_str(), path.c_str()) == 0) {
        const std::string parent = path.substr(0, slash);
        const int directoryFd = open(parent.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        if (directoryFd >= 0) {
            fsync(directoryFd);
            close(directoryFd);
        }
        return true;
    }
    unlink(temporary.c_str());
    return false;
}

std::vector<std::string> worldInfoLines(const ZeroTier::World& world)
{
    std::vector<std::string> lines;
    lines.push_back(std::to_string(static_cast<int>(world.type())) + "\t" +
        hexId(world.id(), 16) + "\t" + std::to_string(world.timestamp()));
    for (const auto& root : world.roots()) {
        std::string line = hexId(root.identity.address().toInt(), 10);
        for (const auto& endpoint : root.stableEndpoints) {
            char text[64]{};
            endpoint.toString(text);
            line += "\t";
            line += text;
        }
        lines.push_back(std::move(line));
    }
    return lines;
}

bool ensureDirectory(const std::string& path)
{
    std::error_code error;
    std::filesystem::create_directories(path, error);
    return !error;
}

class Bridge {
public:
    Bridge(JavaVM* vm, jobject callbacks, std::string stateDir, bool customPlanet)
        : vm_(vm), stateDir_(std::move(stateDir)), customPlanet_(customPlanet)
    {
        JNIEnv* env = nullptr;
        if (vm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
            throw std::runtime_error("JNI environment unavailable");
        }
        callbacks_ = env->NewGlobalRef(callbacks);
        worker_ = std::thread([this] { run(); });
        post([this] { initializeNode(); });
        waitForInitialization();
    }

    ~Bridge()
    {
        stop();
    }

    void stop()
    {
        bool expected = false;
        if (!stopping_.compare_exchange_strong(expected, true)) return;
        post([this] {
            if (node_) {
                ZT_Node_delete(node_);
                node_ = nullptr;
            }
        });
        {
            std::lock_guard<std::mutex> lock(queueMutex_);
            quit_ = true;
        }
        queueCondition_.notify_all();
        if (worker_.joinable()) worker_.join();
        JNIEnv* env = attach();
        if (env && callbacks_) env->DeleteGlobalRef(callbacks_);
        callbacks_ = nullptr;
        detach();
    }

    bool ready() const { return initialized_.load(); }

    int join(uint64_t nwid)
    {
        // The configuration revision is allocated by the Core's UP callback, not
        // here. Joining an already joined network is a no-op (Core API contract),
        // so it does not produce a new revision.
        //
        // A non-null network user pointer makes ZT_Node_leave emit the DESTROY
        // configuration callback. The pointer value is never dereferenced by this
        // bridge; Core only passes it back through the callback's nuptr argument.
        return invoke([this, nwid] {
            return node_ ? ZT_Node_join(node_, nwid, this, nullptr) : ZT_RESULT_FATAL_ERROR_INTERNAL;
        });
    }

    int leave(uint64_t nwid)
    {
        return invoke([this, nwid] {
            if (!node_) return static_cast<int>(ZT_RESULT_FATAL_ERROR_INTERNAL);
            const int result = ZT_Node_leave(node_, nwid, nullptr, nullptr);
            // Keep the revision keyed to the network when the Core rejects the
            // leave: the network can still exist, and its frames must stay valid.
            // A successful leave removes the Core network and its cached config.
            if (result == ZT_RESULT_OK) networkRevisions_.erase(nwid);
            return result;
        });
    }

    int orbit(uint64_t moonWorldId, uint64_t moonSeed)
    {
        return invoke([this, moonWorldId, moonSeed] {
            if (!node_) return static_cast<int>(ZT_RESULT_FATAL_ERROR_INTERNAL);
            suppressedMoonIds_.erase(moonWorldId);
            return static_cast<int>(ZT_Node_orbit(node_, nullptr, moonWorldId, moonSeed));
        });
    }

    int deorbit(uint64_t moonWorldId)
    {
        return invoke([this, moonWorldId] {
            if (!node_) return static_cast<int>(ZT_RESULT_FATAL_ERROR_INTERNAL);
            const int result = ZT_Node_deorbit(node_, nullptr, moonWorldId);
            if (result != ZT_RESULT_OK) return result;
            std::error_code error;
            std::filesystem::remove(moonFilePath(moonWorldId), error);
            if (error) {
                __android_log_print(ANDROID_LOG_ERROR, kTag,
                    "Cannot remove Moon state file %s: %s",
                    moonFilePath(moonWorldId).c_str(), error.message().c_str());
            }
            return result;
        });
    }

    int processWire(const sockaddr_storage& remote, const std::vector<uint8_t>& packet)
    {
        return invoke([this, remote, packet] {
            return node_ ? ZT_Node_processWirePacket(node_, nullptr, monotonicMillis(), 0, &remote,
                    packet.data(), static_cast<unsigned int>(packet.size()), &nextDeadline_) : ZT_RESULT_FATAL_ERROR_INTERNAL;
        });
    }

    int processFrame(uint64_t nwid, uint64_t revision, uint64_t sourceMac, uint64_t destinationMac,
                     unsigned int etherType, unsigned int vlanId, const std::vector<uint8_t>& payload)
    {
        return invoke([this, nwid, revision, sourceMac, destinationMac, etherType, vlanId, payload] {
            if (!node_) return static_cast<int>(ZT_RESULT_FATAL_ERROR_INTERNAL);
            const auto current = networkRevisions_.find(nwid);
            // A frame tagged with an obsolete configuration revision is dropped
            // and reported as success: it belongs to a network configuration that
            // has already been replaced or removed, and is not a transport error.
            if (current == networkRevisions_.end() || current->second != revision) {
                return static_cast<int>(ZT_RESULT_OK);
            }
            return static_cast<int>(ZT_Node_processVirtualNetworkFrame(node_, nullptr, monotonicMillis(), nwid,
                    sourceMac, destinationMac, etherType, vlanId, payload.data(),
                    static_cast<unsigned int>(payload.size()), &nextDeadline_));
        });
    }

    int multicastSubscribe(uint64_t nwid, uint64_t mac, unsigned long adi)
    {
        return invoke([this, nwid, mac, adi] {
            return node_ ? ZT_Node_multicastSubscribe(node_, nullptr, nwid, mac, adi) : ZT_RESULT_FATAL_ERROR_INTERNAL;
        });
    }

    int multicastUnsubscribe(uint64_t nwid, uint64_t mac, unsigned long adi)
    {
        return invoke([this, nwid, mac, adi] {
            return node_ ? ZT_Node_multicastUnsubscribe(node_, nwid, mac, adi) : ZT_RESULT_FATAL_ERROR_INTERNAL;
        });
    }

    std::vector<std::string> peersLines()
    {
        return invokeOr([this] { return buildPeersLines(); }, std::vector<std::string>{});
    }

    std::string nodeAddress()
    {
        return invokeOr([this] {
            if (!node_) return std::string{};
            ZT_NodeStatus status{};
            ZT_Node_status(node_, &status);
            return hexId(status.address, 10);
        }, std::string{});
    }

    int moonFileStatus(uint64_t worldId)
    {
        return invokeOr([this, worldId] {
            std::error_code error;
            const bool present = std::filesystem::exists(moonFilePath(worldId), error);
            if (error) return -1;
            return present ? 1 : 0;
        }, -1);
    }

    int importMoon(uint64_t worldId, std::vector<uint8_t> bytes)
    {
        return invoke([this, worldId, bytes = std::move(bytes)]() mutable {
            ZeroTier::World candidate;
            if (!node_ || !parseWorld(bytes.data(), bytes.size(), candidate) ||
                candidate.type() != ZeroTier::World::TYPE_MOON || candidate.id() != worldId) {
                return static_cast<int>(ZT_RESULT_FATAL_ERROR_INTERNAL);
            }
            const std::string path = moonFilePath(worldId);
            std::vector<uint8_t> existing;
            if (readRegularFile(path, ZT_WORLD_MAX_SERIALIZED_LENGTH, existing) &&
                existing == bytes) {
                suppressedMoonIds_.erase(worldId);
                forgetLocallyRemovedMoonBytes(worldId);
                return static_cast<int>(ZT_RESULT_OK);
            }
            struct stat fileInfo{};
            const bool fileMissing = lstat(path.c_str(), &fileInfo) != 0 && errno == ENOENT;
            const auto removed = locallyRemovedMoonBytes_.find(worldId);
            if (fileMissing && removed != locallyRemovedMoonBytes_.end() && removed->second == bytes &&
                writeAtomicFile(path, bytes.data(), bytes.size())) {
                suppressedMoonIds_.erase(worldId);
                forgetLocallyRemovedMoonBytes(worldId);
                return static_cast<int>(ZT_RESULT_OK);
            }
            pendingMoonImportId_ = worldId;
            pendingMoonImport_ = std::move(bytes);
            pendingMoonImportStored_ = false;
            suppressedMoonIds_.erase(worldId);
            const int result = ZT_Node_orbit(node_, this, worldId, 0);
            const bool stored = pendingMoonImportStored_;
            pendingMoonImportId_ = 0;
            pendingMoonImport_.clear();
            pendingMoonImportStored_ = false;
            if (result != ZT_RESULT_OK) return result;
            return stored ? static_cast<int>(ZT_RESULT_OK) : -1000;
        });
    }

    int removeMoonFileLocally(uint64_t worldId)
    {
        return invoke([this, worldId] {
            const bool newlySuppressed = suppressedMoonIds_.insert(worldId).second;
            const std::string path = moonFilePath(worldId);
            std::vector<uint8_t> existing;
            const bool haveAcceptedBytes = readRegularFile(
                path, ZT_WORLD_MAX_SERIALIZED_LENGTH, existing);
            if (unlink(path.c_str()) == 0 || errno == ENOENT) {
                if (haveAcceptedBytes) rememberLocallyRemovedMoonBytes(worldId, existing);
                return 0;
            }
            if (newlySuppressed) suppressedMoonIds_.erase(worldId);
            return -1;
        });
    }

private:
    std::string moonFilePath(uint64_t worldId) const
    {
        return stateDir_ + "/moons.d/" + hexId(worldId, 16) + ".moon";
    }

    void forgetLocallyRemovedMoonBytes(uint64_t worldId)
    {
        const auto found = locallyRemovedMoonBytes_.find(worldId);
        if (found == locallyRemovedMoonBytes_.end()) return;
        locallyRemovedMoonBytesSize_ -= found->second.size();
        locallyRemovedMoonBytes_.erase(found);
    }

    void rememberLocallyRemovedMoonBytes(uint64_t worldId, const std::vector<uint8_t>& bytes)
    {
        forgetLocallyRemovedMoonBytes(worldId);
        if (bytes.empty() || bytes.size() > ZT_WORLD_MAX_SERIALIZED_LENGTH) return;
        while (locallyRemovedMoonBytesSize_ > ZT_WORLD_MAX_SERIALIZED_LENGTH - bytes.size()) {
            if (locallyRemovedMoonBytes_.empty()) break;
            forgetLocallyRemovedMoonBytes(locallyRemovedMoonBytes_.begin()->first);
        }
        locallyRemovedMoonBytes_.emplace(worldId, bytes);
        locallyRemovedMoonBytesSize_ += bytes.size();
    }

    // Configuration revisions are allocated and looked up on the Core worker
    // thread only. UP/CONFIG_UPDATE callbacks run on that worker, and frame
    // submissions are marshalled through invoke(). DOWN/DESTROY allocate no
    // revision: they remove the keyed state and deliver revision 0.
    uint64_t beginNetworkConfiguration(uint64_t nwid)
    {
        uint64_t revision = nextNetworkRevision_++;
        if (revision == 0) revision = nextNetworkRevision_++;
        networkRevisions_[nwid] = revision;
        return revision;
    }

    uint64_t endNetworkConfiguration(uint64_t nwid)
    {
        networkRevisions_.erase(nwid);
        return 0;
    }

    struct Task {
        std::function<void()> run;
        std::function<void()> fail;
    };

    JNIEnv* attach()
    {
        JNIEnv* env = nullptr;
        if (vm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
        if (vm_->AttachCurrentThread(&env, nullptr) == JNI_OK) {
            attachedHere_ = true;
            return env;
        }
        return nullptr;
    }

    void detach()
    {
        if (attachedHere_) {
            vm_->DetachCurrentThread();
            attachedHere_ = false;
        }
    }

    void post(std::function<void()> fn, std::function<void()> fail = {})
    {
        {
            std::lock_guard<std::mutex> lock(queueMutex_);
            if (quit_) {
                if (fail) fail();
                return;
            }
            queue_.push_back({std::move(fn), std::move(fail)});
        }
        queueCondition_.notify_one();
    }

    template <typename F>
    auto invoke(F&& action) -> decltype(action())
    {
        using T = decltype(action());
        if (std::this_thread::get_id() == workerId_) return action();
        auto promise = std::make_shared<std::promise<T>>();
        auto future = promise->get_future();
        post([promise, action = std::forward<F>(action)]() mutable {
            try { promise->set_value(action()); }
            catch (...) { promise->set_exception(std::current_exception()); }
        }, [promise] { promise->set_value(static_cast<T>(ZT_RESULT_FATAL_ERROR_INTERNAL)); });
        try { return future.get(); }
        catch (...) { return static_cast<T>(ZT_RESULT_FATAL_ERROR_INTERNAL); }
    }

    template <typename F, typename T>
    T invokeOr(F&& action, T fallback)
    {
        if (std::this_thread::get_id() == workerId_) return action();
        auto promise = std::make_shared<std::promise<T>>();
        auto future = promise->get_future();
        post([promise, action = std::forward<F>(action)]() mutable {
            try { promise->set_value(action()); }
            catch (...) { promise->set_exception(std::current_exception()); }
        }, [promise, fallback = std::move(fallback)]() mutable { promise->set_value(std::move(fallback)); });
        try { return future.get(); }
        catch (...) { return T{}; }
    }

    static const char* peerRoleText(enum ZT_PeerRole role)
    {
        switch (role) {
            case ZT_PEER_ROLE_MOON: return "MOON";
            case ZT_PEER_ROLE_PLANET: return "PLANET";
            case ZT_PEER_ROLE_LEAF: return "LEAF";
            default: return "UNKNOWN";
        }
    }

    static std::string endpointText(const sockaddr_storage& address)
    {
        char text[INET6_ADDRSTRLEN]{};
        if (address.ss_family == AF_INET) {
            const auto* value = reinterpret_cast<const sockaddr_in*>(&address);
            if (!inet_ntop(AF_INET, &value->sin_addr, text, sizeof(text))) return {};
            return std::string(text) + ":" + std::to_string(ntohs(value->sin_port));
        }
        if (address.ss_family == AF_INET6) {
            const auto* value = reinterpret_cast<const sockaddr_in6*>(&address);
            if (!inet_ntop(AF_INET6, &value->sin6_addr, text, sizeof(text))) return {};
            return "[" + std::string(text) + "]:" + std::to_string(ntohs(value->sin6_port));
        }
        return {};
    }

    std::vector<std::string> buildPeersLines()
    {
        if (!node_) return {};
        ZT_PeerList* list = ZT_Node_peers(node_);
        if (!list) return {};
        std::vector<std::string> lines;
        lines.reserve(static_cast<size_t>(list->peerCount));
        for (unsigned long index = 0; index < list->peerCount; ++index) {
            const ZT_Peer& peer = list->peers[index];
            std::ostringstream line;
            line << hexId(peer.address, 10) << '\t' << peerRoleText(peer.role) << '\t' << peer.latency << '\t';
            if (peer.versionMajor >= 0 && peer.versionMinor >= 0 && peer.versionRev >= 0) {
                line << peer.versionMajor << '.' << peer.versionMinor << '.' << peer.versionRev;
            }
            line << '\t' << (peer.isBonded ? 1 : 0)
                 << '\t' << (peer.isBonded ? peer.numAliveLinks : -1)
                 << '\t' << (peer.isBonded ? peer.numTotalLinks : -1)
                 << '\t';
            for (unsigned int pathIndex = 0;
                 pathIndex < peer.pathCount && pathIndex < ZT_MAX_PEER_NETWORK_PATHS;
                 ++pathIndex) {
                if (pathIndex) line << ';';
                const ZT_PeerPhysicalPath& path = peer.paths[pathIndex];
                line << endpointText(path.address) << ','
                     << (path.preferred ? 1 : 0) << ','
                     << (path.lastReceive > 0 ? 1 : 0);
            }
            lines.push_back(line.str());
        }
        ZT_Node_freeQueryResult(node_, list);
        return lines;
    }

    void waitForInitialization()
    {
        std::unique_lock<std::mutex> lock(initMutex_);
        initCondition_.wait(lock, [this] { return initialized_.load() || initFailed_.load(); });
    }

    void initializeNode()
    {
        if (!ensureDirectory(stateDir_) || !ensureDirectory(stateDir_ + "/moons.d") ||
            !ensureDirectory(stateDir_ + "/peers.d") || !ensureDirectory(stateDir_ + "/networks.d")) {
            initFailed_ = true;
            initCondition_.notify_all();
            notifyEvent(1, "Cannot create private ZeroTier state directory");
            return;
        }
        if (customPlanet_) {
            std::vector<uint8_t> bytes;
            ZeroTier::World planet;
            if (!readRegularFile(stateDir_ + "/custom.planet", ZT_WORLD_MAX_SERIALIZED_LENGTH, bytes) ||
                !parseWorld(bytes.data(), bytes.size(), planet) ||
                planet.type() != ZeroTier::World::TYPE_PLANET) {
                initFailed_ = true;
                initCondition_.notify_all();
                notifyEvent(1, "Selected custom Planet file is missing or invalid");
                return;
            }
        }

        ZT_Node_Callbacks callbacks{};
        callbacks.version = 0;
        callbacks.statePutFunction = statePut;
        callbacks.stateGetFunction = stateGet;
        callbacks.wirePacketSendFunction = wireSend;
        callbacks.virtualNetworkFrameFunction = virtualFrame;
        callbacks.virtualNetworkConfigFunction = networkConfig;
        callbacks.eventCallback = event;

        ZT_Node_Config config{};
        const auto result = ZT_Node_new(&node_, &config, this, nullptr, &callbacks, monotonicMillis());
        if (result != ZT_RESULT_OK || !node_) {
            initFailed_ = true;
            initCondition_.notify_all();
            notifyEvent(1, "ZeroTier core initialization failed: " + std::to_string(result));
            return;
        }
        chmod((stateDir_ + "/identity.secret").c_str(), 0600);
        initialized_ = true;
        initCondition_.notify_all();
        ZT_NodeStatus status{};
        ZT_Node_status(node_, &status);
        notifyEvent(0, hexId(status.address, 10));
    }

    static Bridge* self(void* user) { return static_cast<Bridge*>(user); }

    static void statePut(ZT_Node*, void* user, void*, ZT_StateObjectType type,
                         const uint64_t id[2], const void* data, int length)
    {
        Bridge* bridge = self(user);
        const std::string relative = statePath(type, id, bridge->customPlanet_);
        if (relative.empty()) return;
        const bool isMoon = type == ZT_STATE_OBJECT_MOON;
        if (isMoon) {
            if (length < 0) {
                bridge->forgetLocallyRemovedMoonBytes(id[0]);
                bridge->suppressedMoonIds_.erase(id[0]);
            } else if (bridge->suppressedMoonIds_.count(id[0])) {
                if (data && length > 0 &&
                    static_cast<size_t>(length) <= ZT_WORLD_MAX_SERIALIZED_LENGTH) {
                    const auto* bytes = static_cast<const uint8_t*>(data);
                    bridge->rememberLocallyRemovedMoonBytes(
                        id[0], std::vector<uint8_t>(bytes, bytes + length));
                } else {
                    bridge->forgetLocallyRemovedMoonBytes(id[0]);
                }
                return;
            } else {
                bridge->forgetLocallyRemovedMoonBytes(id[0]);
            }
        }
        const std::string path = bridge->stateDir_ + "/" + relative;
        if (length < 0) {
            if (unlink(path.c_str()) != 0 && errno != ENOENT) {
                __android_log_print(ANDROID_LOG_ERROR, kTag,
                    "Cannot remove Core state %s: %s", path.c_str(), std::strerror(errno));
            }
            return;
        }
        const bool written = writeAtomicFile(path, static_cast<const uint8_t*>(data),
            static_cast<size_t>(length));
        if (!written) {
            __android_log_print(ANDROID_LOG_ERROR, kTag,
                "Cannot atomically write Core state %s: %s", path.c_str(), std::strerror(errno));
            return;
        }
        if (isMoon && id[0] == bridge->pendingMoonImportId_) {
            bridge->pendingMoonImportStored_ = true;
        }
    }

    static int stateGet(ZT_Node*, void* user, void*, ZT_StateObjectType type,
                        const uint64_t id[2], void* buffer, unsigned int maxLength)
    {
        Bridge* bridge = self(user);
        if (type == ZT_STATE_OBJECT_MOON && id[0] == bridge->pendingMoonImportId_ &&
            !bridge->pendingMoonImport_.empty()) {
            if (bridge->pendingMoonImport_.size() > maxLength) return -1;
            std::memcpy(buffer, bridge->pendingMoonImport_.data(), bridge->pendingMoonImport_.size());
            return static_cast<int>(bridge->pendingMoonImport_.size());
        }
        const std::string relative = statePath(type, id, bridge->customPlanet_);
        if (relative.empty()) return -1;
        const std::string path = bridge->stateDir_ + "/" + relative;
        const int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
        if (fd < 0) return -1;
        struct stat fileInfo{};
        if (fstat(fd, &fileInfo) != 0 || !S_ISREG(fileInfo.st_mode) ||
            fileInfo.st_size < 0 || static_cast<uint64_t>(fileInfo.st_size) > maxLength) {
            close(fd);
            return -1;
        }
        size_t remaining = static_cast<size_t>(fileInfo.st_size);
        auto* output = static_cast<uint8_t*>(buffer);
        const size_t total = remaining;
        while (remaining) {
            const ssize_t count = read(fd, output, remaining);
            if (count < 0) {
                if (errno == EINTR) continue;
                close(fd);
                return -1;
            }
            if (count == 0) break;
            output += count;
            remaining -= static_cast<size_t>(count);
        }
        close(fd);
        return remaining == 0 ? static_cast<int>(total) : -1;
    }

    static int wireSend(ZT_Node*, void* user, void*, int64_t, const sockaddr_storage* remote,
                        const void* packet, unsigned int length, unsigned int)
    {
        Bridge* bridge = self(user);
        auto* env = bridge->attach();
        if (!env || !bridge->callbacks_ || !remote) { bridge->detach(); return -1; }
        const jclass cls = env->GetObjectClass(bridge->callbacks_);
        if (!cls) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            bridge->detach();
            return -1;
        }
        const jmethodID method = env->GetMethodID(cls, "onWirePacket", "([BI[B)Z");
        if (!method || env->ExceptionCheck()) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            env->DeleteLocalRef(cls);
            bridge->detach();
            return -1;
        }
        uint16_t port = 0;
        std::array<uint8_t, 16> addressBytes{};
        size_t addressLength = 0;
        if (remote->ss_family == AF_INET) {
            const auto* ipv4 = reinterpret_cast<const sockaddr_in*>(remote);
            std::memcpy(addressBytes.data(), &ipv4->sin_addr, 4);
            addressLength = 4;
            port = ntohs(ipv4->sin_port);
        } else if (remote->ss_family == AF_INET6) {
            const auto* ipv6 = reinterpret_cast<const sockaddr_in6*>(remote);
            std::memcpy(addressBytes.data(), &ipv6->sin6_addr, 16);
            addressLength = 16;
            port = ntohs(ipv6->sin6_port);
        } else {
            env->DeleteLocalRef(cls);
            bridge->detach();
            return -1;
        }
        jbyteArray javaAddress = env->NewByteArray(static_cast<jsize>(addressLength));
        if (!javaAddress || env->ExceptionCheck()) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (javaAddress) env->DeleteLocalRef(javaAddress);
            env->DeleteLocalRef(cls);
            bridge->detach();
            return -1;
        }
        jbyteArray javaPacket = env->NewByteArray(static_cast<jsize>(length));
        if (!javaPacket || env->ExceptionCheck()) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            env->DeleteLocalRef(javaAddress);
            if (javaPacket) env->DeleteLocalRef(javaPacket);
            env->DeleteLocalRef(cls);
            bridge->detach();
            return -1;
        }
        env->SetByteArrayRegion(javaAddress, 0, static_cast<jsize>(addressLength), reinterpret_cast<const jbyte*>(addressBytes.data()));
        env->SetByteArrayRegion(javaPacket, 0, static_cast<jsize>(length), static_cast<const jbyte*>(packet));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(javaAddress);
            env->DeleteLocalRef(javaPacket);
            env->DeleteLocalRef(cls);
            bridge->detach();
            return -1;
        }
        const jboolean sent = env->CallBooleanMethod(bridge->callbacks_, method, javaAddress, static_cast<jint>(port), javaPacket);
        const bool threw = env->ExceptionCheck();
        if (threw) env->ExceptionClear();
        env->DeleteLocalRef(javaAddress);
        env->DeleteLocalRef(javaPacket);
        env->DeleteLocalRef(cls);
        bridge->detach();
        return !threw && sent == JNI_TRUE ? 0 : -1;
    }

    static void virtualFrame(ZT_Node*, void* user, void*, uint64_t nwid, void**, uint64_t sourceMac,
                             uint64_t destinationMac, unsigned int etherType, unsigned int vlanId,
                             const void* payload, unsigned int length)
    {
        Bridge* bridge = self(user);
        auto* env = bridge->attach();
        if (!env || !bridge->callbacks_) { bridge->detach(); return; }
        const jclass cls = env->GetObjectClass(bridge->callbacks_);
        const jmethodID method = env->GetMethodID(cls, "onVirtualFrame", "(JJJII[B)V");
        if (!method || env->ExceptionCheck()) { env->ExceptionClear(); bridge->detach(); return; }
        jbyteArray bytes = env->NewByteArray(static_cast<jsize>(length));
        if (!bytes) { bridge->detach(); return; }
        env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(length), static_cast<const jbyte*>(payload));
        env->CallVoidMethod(bridge->callbacks_, method, static_cast<jlong>(nwid), static_cast<jlong>(sourceMac),
                            static_cast<jlong>(destinationMac), static_cast<jint>(etherType),
                            static_cast<jint>(vlanId), bytes);
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(bytes);
        env->DeleteLocalRef(cls);
        bridge->detach();
    }

    static int networkConfig(ZT_Node*, void* user, void*, uint64_t nwid, void**,
                             ZT_VirtualNetworkConfigOperation operation, const ZT_VirtualNetworkConfig* config)
    {
        Bridge* bridge = self(user);
        uint64_t revision = 0;
        if (operation == ZT_VIRTUAL_NETWORK_CONFIG_OPERATION_UP ||
            operation == ZT_VIRTUAL_NETWORK_CONFIG_OPERATION_CONFIG_UPDATE) {
            if (config) revision = bridge->beginNetworkConfiguration(nwid);
        } else if (operation == ZT_VIRTUAL_NETWORK_CONFIG_OPERATION_DOWN ||
                   operation == ZT_VIRTUAL_NETWORK_CONFIG_OPERATION_DESTROY) {
            // Removed before notifying Java so frames carrying the old revision
            // are already stale. No revision is allocated for DOWN/DESTROY.
            revision = bridge->endNetworkConfiguration(nwid);
        }
        if (!config) return EINVAL;
        std::ostringstream json;
        json << "{\"networkId\":\"" << hexId(nwid, 16) << "\",\"status\":" << config->status
             << ",\"name\":";
        appendJsonString(json, config->name, sizeof(config->name));
        json << ",\"mac\":\"" << hexId(config->mac, 12) << "\",\"mtu\":" << config->mtu
             << ",\"addresses\":[";
        bool comma = false;
        for (unsigned int i = 0; i < config->assignedAddressCount; ++i) {
            const auto& address = config->assignedAddresses[i];
            char text[INET6_ADDRSTRLEN]{};
            int prefix = 0;
            if (address.ss_family == AF_INET) {
                const auto* value = reinterpret_cast<const sockaddr_in*>(&address);
                inet_ntop(AF_INET, &value->sin_addr, text, sizeof(text));
                prefix = ntohs(value->sin_port);
            } else if (address.ss_family == AF_INET6) {
                const auto* value = reinterpret_cast<const sockaddr_in6*>(&address);
                inet_ntop(AF_INET6, &value->sin6_addr, text, sizeof(text));
                prefix = ntohs(value->sin6_port);
            } else continue;
            if (comma) json << ',';
            json << "{\"address\":\"" << text << "\",\"prefix\":" << prefix << '}';
            comma = true;
        }
        json << "],\"routes\":[";
        comma = false;
        for (unsigned int i = 0; i < config->routeCount; ++i) {
            const auto& route = config->routes[i];
            char text[INET6_ADDRSTRLEN]{};
            int prefix = 0;
            if (route.target.ss_family == AF_INET) {
                const auto* value = reinterpret_cast<const sockaddr_in*>(&route.target);
                inet_ntop(AF_INET, &value->sin_addr, text, sizeof(text));
                prefix = ntohs(value->sin_port);
            } else if (route.target.ss_family == AF_INET6) {
                const auto* value = reinterpret_cast<const sockaddr_in6*>(&route.target);
                inet_ntop(AF_INET6, &value->sin6_addr, text, sizeof(text));
                prefix = ntohs(value->sin6_port);
            } else continue;
            char gateway[INET6_ADDRSTRLEN]{};
            if (route.via.ss_family == AF_INET) {
                const auto* value = reinterpret_cast<const sockaddr_in*>(&route.via);
                inet_ntop(AF_INET, &value->sin_addr, gateway, sizeof(gateway));
            } else if (route.via.ss_family == AF_INET6) {
                const auto* value = reinterpret_cast<const sockaddr_in6*>(&route.via);
                inet_ntop(AF_INET6, &value->sin6_addr, gateway, sizeof(gateway));
            }
            if (comma) json << ',';
            json << "{\"address\":\"" << text << "\",\"prefix\":" << prefix
                 << ",\"gateway\":\"" << gateway << "\"}";
            comma = true;
        }
        json << "],\"dnsServers\":[";
        comma = false;
        for (const auto& server : config->dns.server_addr) {
            char text[INET6_ADDRSTRLEN]{};
            if (server.ss_family == AF_INET) inet_ntop(AF_INET, &reinterpret_cast<const sockaddr_in*>(&server)->sin_addr, text, sizeof(text));
            else if (server.ss_family == AF_INET6) inet_ntop(AF_INET6, &reinterpret_cast<const sockaddr_in6*>(&server)->sin6_addr, text, sizeof(text));
            else continue;
            if (comma) json << ',';
            json << '"' << text << '"';
            comma = true;
        }
        json << "],\"dnsDomain\":";
        appendJsonString(json, config->dns.domain, sizeof(config->dns.domain));
        json << ",\"multicast\":[";
        comma = false;
        for (unsigned int i = 0; i < config->multicastSubscriptionCount; ++i) {
            if (comma) json << ',';
            json << "{\"mac\":\"" << hexId(config->multicastSubscriptions[i].mac, 12)
                 << "\",\"adi\":" << config->multicastSubscriptions[i].adi << '}';
            comma = true;
        }
        json << "]}";
        return bridge->notifyNetwork(nwid, revision, operation, config->status, json.str());
    }

    int notifyNetwork(uint64_t nwid, uint64_t revision, int operation, int status, const std::string& json)
    {
        auto* env = attach();
        if (!env || !callbacks_) { detach(); return EIO; }
        const jclass cls = env->GetObjectClass(callbacks_);
        const jmethodID method = env->GetMethodID(cls, "onNetworkConfig", "(JJIILjava/lang/String;)I");
        if (!method || env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(cls);
            detach();
            return EIO;
        }
        jstring text = env->NewStringUTF(json.c_str());
        if (!text || env->ExceptionCheck()) {
            env->ExceptionClear();
            env->DeleteLocalRef(cls);
            detach();
            return ENOMEM;
        }
        const jint result = env->CallIntMethod(callbacks_, method, static_cast<jlong>(nwid),
                static_cast<jlong>(revision), static_cast<jint>(operation),
                static_cast<jint>(status), text);
        const bool failed = env->ExceptionCheck();
        if (failed) env->ExceptionClear();
        env->DeleteLocalRef(text);
        env->DeleteLocalRef(cls);
        detach();
        return failed ? EIO : result;
    }

    static void event(ZT_Node*, void* user, void*, ZT_Event type, const void* metadata)
    {
        Bridge* bridge = self(user);
        std::string message;
        if (type == ZT_EVENT_UP) message = "node initialized";
        else if (type == ZT_EVENT_ONLINE) message = "online";
        else if (type == ZT_EVENT_OFFLINE) message = "offline";
        bridge->notifyEvent(type, message);
    }

    void notifyEvent(int type, const std::string& message)
    {
        auto* env = attach();
        if (!env || !callbacks_) { detach(); return; }
        const jclass cls = env->GetObjectClass(callbacks_);
        const jmethodID method = env->GetMethodID(cls, "onNodeEvent", "(ILjava/lang/String;)V");
        if (method && !env->ExceptionCheck()) {
            jstring text = env->NewStringUTF(message.c_str());
            env->CallVoidMethod(callbacks_, method, static_cast<jint>(type), text);
            if (env->ExceptionCheck()) env->ExceptionClear();
            env->DeleteLocalRef(text);
        } else if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteLocalRef(cls);
        detach();
    }

    void run()
    {
        workerId_ = std::this_thread::get_id();
        for (;;) {
            Task task;
            {
                std::unique_lock<std::mutex> lock(queueMutex_);
                if (queue_.empty() && !quit_) {
                    if (node_) {
                        const int64_t remaining = nextDeadline_ - monotonicMillis();
                        const int64_t waitMs = remaining > 0 ? remaining : 1;
                        queueCondition_.wait_for(lock, std::chrono::milliseconds(waitMs), [this] {
                            return quit_ || !queue_.empty();
                        });
                    } else {
                        queueCondition_.wait(lock, [this] { return quit_ || !queue_.empty(); });
                    }
                }
                if (quit_ && queue_.empty()) break;
                if (!queue_.empty()) {
                    task = std::move(queue_.front());
                    queue_.pop_front();
                }
            }
            if (task.run) task.run();
            if (node_) {
                const int64_t now = monotonicMillis();
                if (nextDeadline_ <= 0 || now >= nextDeadline_) {
                    ZT_Node_processBackgroundTasks(node_, nullptr, now, &nextDeadline_);
                }
            }
        }
    }

    JavaVM* vm_;
    jobject callbacks_ = nullptr;
    std::string stateDir_;
    bool customPlanet_ = false;
    ZT_Node* node_ = nullptr;
    uint64_t pendingMoonImportId_ = 0;
    std::vector<uint8_t> pendingMoonImport_;
    bool pendingMoonImportStored_ = false;
    std::unordered_set<uint64_t> suppressedMoonIds_;
    std::unordered_map<uint64_t, std::vector<uint8_t>> locallyRemovedMoonBytes_;
    size_t locallyRemovedMoonBytesSize_ = 0;
    // Worker-thread-only configuration revision state. Revisions are never 0;
    // 0 is the revision reported for DOWN/DESTROY and for unknown operations.
    std::unordered_map<uint64_t, uint64_t> networkRevisions_;
    uint64_t nextNetworkRevision_ = 1;
    std::thread worker_;
    std::thread::id workerId_;
    std::mutex queueMutex_;
    std::condition_variable queueCondition_;
    std::deque<Task> queue_;
    std::atomic<bool> initialized_{false};
    std::atomic<bool> initFailed_{false};
    std::atomic<bool> stopping_{false};
    std::mutex initMutex_;
    std::condition_variable initCondition_;
    bool quit_ = false;
    static thread_local bool attachedHere_;
    volatile int64_t nextDeadline_ = 0;
};

thread_local bool Bridge::attachedHere_ = false;

jbyteArray byteArray(JNIEnv* env, jbyteArray input, std::vector<uint8_t>& output)
{
    const jsize length = env->GetArrayLength(input);
    output.resize(static_cast<size_t>(length));
    if (length) env->GetByteArrayRegion(input, 0, length, reinterpret_cast<jbyte*>(output.data()));
    return input;
}

bool copyWorldByteArray(JNIEnv* env, jbyteArray input, std::vector<uint8_t>& output)
{
    if (!input) return false;
    const jsize length = env->GetArrayLength(input);
    if (length <= 0 || static_cast<size_t>(length) > ZT_WORLD_MAX_SERIALIZED_LENGTH) return false;
    output.resize(static_cast<size_t>(length));
    env->GetByteArrayRegion(input, 0, length, reinterpret_cast<jbyte*>(output.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        output.clear();
        return false;
    }
    return true;
}

jobjectArray stringArray(JNIEnv* env, const std::vector<std::string>& values)
{
    const jclass stringClass = env->FindClass("java/lang/String");
    if (!stringClass) return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(values.size()), stringClass, nullptr);
    if (!result) {
        env->DeleteLocalRef(stringClass);
        return nullptr;
    }
    for (size_t index = 0; index < values.size(); ++index) {
        const jstring value = env->NewStringUTF(values[index].c_str());
        if (!value || env->ExceptionCheck()) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (value) env->DeleteLocalRef(value);
            env->DeleteLocalRef(stringClass);
            return result;
        }
        env->SetObjectArrayElement(result, static_cast<jsize>(index), value);
        env->DeleteLocalRef(value);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            break;
        }
    }
    env->DeleteLocalRef(stringClass);
    return result;
}

uint64_t parseHex(JNIEnv* env, jstring value)
{
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return 0;
    char* end = nullptr;
    const uint64_t result = std::strtoull(chars, &end, 16);
    const bool valid = end && *end == '\0' && end != chars;
    env->ReleaseStringUTFChars(value, chars);
    return valid ? result : 0;
}

Bridge* fromHandle(jlong handle) { return reinterpret_cast<Bridge*>(handle); }
}

extern "C" JNIEXPORT jlong JNICALL
Java_nova_lunavane_core_NativeCore_create(JNIEnv* env, jobject, jobject callbacks, jstring directory,
                                           jboolean customPlanet)
{
    const char* path = env->GetStringUTFChars(directory, nullptr);
    if (!path) return 0;
    std::string stateDir(path);
    env->ReleaseStringUTFChars(directory, path);
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) return 0;
    try {
        auto* bridge = new Bridge(vm, callbacks, std::move(stateDir), customPlanet == JNI_TRUE);
        if (!bridge->ready()) { delete bridge; return 0; }
        return reinterpret_cast<jlong>(bridge);
    } catch (const std::exception& exception) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Core initialization: %s", exception.what());
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_nova_lunavane_core_NativeCore_destroy(JNIEnv*, jobject, jlong handle)
{
    delete fromHandle(handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_join(JNIEnv* env, jobject, jlong handle, jstring networkId)
{
    if (!handle) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    const uint64_t id = parseHex(env, networkId);
    if (!id) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    return fromHandle(handle)->join(id);
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_leave(JNIEnv* env, jobject, jlong handle, jstring networkId)
{
    if (!handle) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    const uint64_t id = parseHex(env, networkId);
    if (!id) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    return fromHandle(handle)->leave(id);
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_orbit(JNIEnv* env, jobject, jlong handle, jstring moonWorldId, jstring moonSeed)
{
    if (!handle) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    const uint64_t id = parseHex(env, moonWorldId);
    const uint64_t seed = parseHex(env, moonSeed);
    if (!id) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    return fromHandle(handle)->orbit(id, seed);
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_deorbit(JNIEnv* env, jobject, jlong handle, jstring moonWorldId)
{
    if (!handle) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    const uint64_t id = parseHex(env, moonWorldId);
    if (!id) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    return fromHandle(handle)->deorbit(id);
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_processWirePacket(JNIEnv* env, jobject, jlong handle,
                                                         jbyteArray address, jint port, jbyteArray packet)
{
    if (!handle) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    std::vector<uint8_t> addressBytes;
    std::vector<uint8_t> packetBytes;
    byteArray(env, address, addressBytes);
    byteArray(env, packet, packetBytes);
    sockaddr_storage remote{};
    if (addressBytes.size() == 4) {
        auto* value = reinterpret_cast<sockaddr_in*>(&remote);
        value->sin_family = AF_INET;
        value->sin_port = htons(static_cast<uint16_t>(port));
        std::memcpy(&value->sin_addr, addressBytes.data(), 4);
    } else if (addressBytes.size() == 16) {
        auto* value = reinterpret_cast<sockaddr_in6*>(&remote);
        value->sin6_family = AF_INET6;
        value->sin6_port = htons(static_cast<uint16_t>(port));
        std::memcpy(&value->sin6_addr, addressBytes.data(), 16);
    } else return ZT_RESULT_FATAL_ERROR_INTERNAL;
    return fromHandle(handle)->processWire(remote, packetBytes);
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_processVirtualFrame(JNIEnv* env, jobject, jlong handle,
                                                            jlong networkId, jlong revision,
                                                            jlong sourceMac, jlong destinationMac,
                                                            jint etherType, jint vlanId,
                                                            jbyteArray payload)
{
    if (!handle) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    std::vector<uint8_t> bytes;
    byteArray(env, payload, bytes);
    return fromHandle(handle)->processFrame(static_cast<uint64_t>(networkId),
            static_cast<uint64_t>(revision), static_cast<uint64_t>(sourceMac),
            static_cast<uint64_t>(destinationMac),
            static_cast<unsigned int>(etherType), static_cast<unsigned int>(vlanId), bytes);
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_multicastSubscribe(JNIEnv* env, jobject, jlong handle,
                                                          jlong networkId, jlong mac, jlong adi)
{
    if (!handle) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    return fromHandle(handle)->multicastSubscribe(static_cast<uint64_t>(networkId),
            static_cast<uint64_t>(mac), static_cast<unsigned long>(adi));
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_multicastUnsubscribe(JNIEnv* env, jobject, jlong handle,
                                                            jlong networkId, jlong mac, jlong adi)
{
    if (!handle) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    return fromHandle(handle)->multicastUnsubscribe(static_cast<uint64_t>(networkId),
            static_cast<uint64_t>(mac), static_cast<unsigned long>(adi));
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_nova_lunavane_core_NativeCore_peers(JNIEnv* env, jobject, jlong handle)
{
    if (!handle) return nullptr;
    const std::vector<std::string> lines = fromHandle(handle)->peersLines();
    const jclass stringClass = env->FindClass("java/lang/String");
    if (!stringClass) return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(lines.size()), stringClass, nullptr);
    if (!result) {
        env->DeleteLocalRef(stringClass);
        return nullptr;
    }
    for (size_t index = 0; index < lines.size(); ++index) {
        const jstring line = env->NewStringUTF(lines[index].c_str());
        if (!line) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            break;
        }
        env->SetObjectArrayElement(result, static_cast<jsize>(index), line);
        env->DeleteLocalRef(line);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            break;
        }
    }
    env->DeleteLocalRef(stringClass);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_nova_lunavane_core_NativeCore_nodeAddress(JNIEnv* env, jobject, jlong handle)
{
    if (!handle) return nullptr;
    const std::string address = fromHandle(handle)->nodeAddress();
    if (address.empty()) return nullptr;
    return env->NewStringUTF(address.c_str());
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_nova_lunavane_core_NativeCore_inspectWorld(JNIEnv* env, jobject, jbyteArray input)
{
    std::vector<uint8_t> bytes;
    if (!copyWorldByteArray(env, input, bytes)) return nullptr;
    ZeroTier::World world;
    if (!parseWorld(bytes.data(), bytes.size(), world)) return nullptr;
    return stringArray(env, worldInfoLines(world));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_nova_lunavane_core_NativeCore_isWorldUpdateValid(JNIEnv* env, jobject,
                                                       jbyteArray currentInput, jbyteArray candidateInput)
{
    std::vector<uint8_t> currentBytes;
    std::vector<uint8_t> candidateBytes;
    if (!copyWorldByteArray(env, currentInput, currentBytes) ||
        !copyWorldByteArray(env, candidateInput, candidateBytes)) return JNI_FALSE;
    ZeroTier::World current;
    ZeroTier::World candidate;
    if (!parseWorld(currentBytes.data(), currentBytes.size(), current) ||
        !parseWorld(candidateBytes.data(), candidateBytes.size(), candidate) ||
        current.type() != candidate.type() || current.id() != candidate.id()) return JNI_FALSE;
    return current.shouldBeReplacedBy(candidate) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_maxWorldBytes(JNIEnv*, jobject)
{
    return ZT_WORLD_MAX_SERIALIZED_LENGTH;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_nova_lunavane_core_NativeCore_isCustomPlanetValid(JNIEnv* env, jobject, jstring directory)
{
    const char* chars = env->GetStringUTFChars(directory, nullptr);
    if (!chars) return JNI_FALSE;
    const std::string path = std::string(chars) + "/custom.planet";
    env->ReleaseStringUTFChars(directory, chars);
    std::vector<uint8_t> bytes;
    ZeroTier::World world;
    return readRegularFile(path, ZT_WORLD_MAX_SERIALIZED_LENGTH, bytes) &&
        parseWorld(bytes.data(), bytes.size(), world) && world.type() == ZeroTier::World::TYPE_PLANET
        ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_importMoon(JNIEnv* env, jobject, jlong handle,
                                               jstring moonWorldId, jbyteArray input)
{
    if (!handle) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    const uint64_t id = parseHex(env, moonWorldId);
    std::vector<uint8_t> bytes;
    if (!id || !copyWorldByteArray(env, input, bytes)) return ZT_RESULT_FATAL_ERROR_INTERNAL;
    return fromHandle(handle)->importMoon(id, std::move(bytes));
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_removeMoonFileLocally(JNIEnv* env, jobject, jlong handle,
                                                          jstring moonWorldId)
{
    if (!handle) return -1;
    const uint64_t id = parseHex(env, moonWorldId);
    if (!id) return -1;
    return fromHandle(handle)->removeMoonFileLocally(id);
}

extern "C" JNIEXPORT jint JNICALL
Java_nova_lunavane_core_NativeCore_moonFileStatus(JNIEnv* env, jobject, jlong handle, jstring moonWorldId)
{
    if (!handle) return -1;
    const uint64_t id = parseHex(env, moonWorldId);
    if (!id) return -1;
    return fromHandle(handle)->moonFileStatus(id);
}
