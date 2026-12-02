#include <jni.h>
#include <android/log.h>
#include <arpa/inet.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>

#include <array>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>

#include "frame_assembler.h"

namespace {
using Clock = std::chrono::steady_clock;

uint64_t nowMs() {
    return static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::milliseconds>(
        Clock::now().time_since_epoch()).count());
}

std::runtime_error socketError(const char* operation) {
    return std::runtime_error(std::string(operation) + ": " + std::strerror(errno));
}

class Receiver {
public:
    explicit Receiver(int port) {
        fd_ = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        if (fd_ < 0) throw socketError("socket");
        // Best effort: Android may clamp this to its system receive-buffer limit.
        const int bufferSize = 4 * 1024 * 1024;
        setsockopt(fd_, SOL_SOCKET, SO_RCVBUF, &bufferSize, sizeof(bufferSize));
        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_addr.s_addr = htonl(INADDR_ANY);
        address.sin_port = htons(static_cast<uint16_t>(port));
        if (bind(fd_, reinterpret_cast<sockaddr*>(&address), sizeof(address)) < 0) {
            const auto error = socketError("bind");
            close(fd_);
            fd_ = -1;
            throw error;
        }
        try {
            thread_ = std::thread(&Receiver::receiveLoop, this);
        } catch (...) {
            close(fd_);
            fd_ = -1;
            throw;
        }
    }

    ~Receiver() {
        running_.store(false);
        if (thread_.joinable()) thread_.join();
        if (fd_ >= 0) close(fd_);
    }

    std::optional<camera::Frame> next() {
        std::unique_lock<std::mutex> lock(mutex_);
        ready_.wait_for(lock, std::chrono::milliseconds(50), [this] {
            return latest_.has_value() || !error_.empty() || !running_.load();
        });
        if (!error_.empty()) throw std::runtime_error(error_);
        auto result = std::move(latest_);
        latest_.reset();
        return result;
    }

private:
    void receiveLoop() noexcept {
        try {
            camera::FrameAssembler assembler;
            std::array<uint8_t, camera::kPacketSize + 1> buffer{};
            while (running_.load()) {
                pollfd descriptor{fd_, POLLIN, 0};
                const int status = poll(&descriptor, 1, 50);
                if (status < 0) {
                    if (errno == EINTR) continue;
                    throw socketError("poll");
                }
                if (status == 0) {
                    assembler.expire(nowMs());
                    continue;
                }
                if (descriptor.revents & (POLLERR | POLLHUP | POLLNVAL)) {
                    throw std::runtime_error("UDP socket closed unexpectedly");
                }
                // Bound each drain so a busy sender cannot delay stop().
                for (int n = 0; n < 64 && running_.load(); ++n) {
                    sockaddr_in source{};
                    socklen_t sourceSize = sizeof(source);
                    const ssize_t length = recvfrom(fd_, buffer.data(), buffer.size(), MSG_DONTWAIT,
                        reinterpret_cast<sockaddr*>(&source), &sourceSize);
                    if (length < 0) {
                        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                        if (errno == EINTR) continue;
                        throw socketError("recvfrom");
                    }
                    const uint64_t peer = (static_cast<uint64_t>(source.sin_addr.s_addr) << 16) |
                                          source.sin_port;
                    const auto previousSession = assembler.session();
                    auto frame = assembler.receive(buffer.data(), static_cast<size_t>(length), peer, nowMs());
                    if (frame || assembler.session() != previousSession) {
                        std::lock_guard<std::mutex> lock(mutex_);
                        if (assembler.session() != previousSession) latest_.reset();
                        if (frame) latest_ = std::move(frame);
                        ready_.notify_one();
                    }
                }
            }
        } catch (const std::exception& e) {
            __android_log_print(ANDROID_LOG_ERROR, "CameraUdp", "%s", e.what());
            std::lock_guard<std::mutex> lock(mutex_);
            error_ = e.what();
        } catch (...) {
            std::lock_guard<std::mutex> lock(mutex_);
            error_ = "Unknown UDP receive failure";
        }
        running_.store(false);
        ready_.notify_all();
    }

    int fd_ = -1;
    std::atomic<bool> running_{true};
    std::thread thread_;
    std::mutex mutex_;
    std::condition_variable ready_;
    std::optional<camera::Frame> latest_;
    std::string error_;
};

void throwIoException(JNIEnv* env, const char* message) {
    jclass type = env->FindClass("java/io/IOException");
    if (type != nullptr) env->ThrowNew(type, message);
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_wasd_viewer_NativeReceiver_start(JNIEnv* env, jobject, jint port) {
    if (port < 1 || port > 65535) {
        throwIoException(env, "UDP port must be between 1 and 65535");
        return 0;
    }
    try {
        return reinterpret_cast<jlong>(new Receiver(port));
    } catch (const std::exception& e) {
        throwIoException(env, e.what());
        return 0;
    }
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_wasd_viewer_NativeReceiver_nextFrame(JNIEnv* env, jobject, jlong handle) {
    if (handle == 0) return nullptr;
    try {
        auto frame = reinterpret_cast<Receiver*>(handle)->next();
        if (!frame) return nullptr;
        jclass type = env->FindClass("com/wasd/viewer/ReceivedFrame");
        if (type == nullptr) return nullptr;
        jmethodID constructor = env->GetMethodID(type, "<init>", "(JJJ[B)V");
        if (constructor == nullptr) return nullptr;
        jbyteArray bytes = env->NewByteArray(static_cast<jsize>(frame->jpeg.size()));
        if (bytes == nullptr) return nullptr;
        env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(frame->jpeg.size()),
                               reinterpret_cast<const jbyte*>(frame->jpeg.data()));
        if (env->ExceptionCheck()) return nullptr;
        return env->NewObject(type, constructor, static_cast<jlong>(frame->id),
                              static_cast<jlong>(frame->captureUs),
                              static_cast<jlong>(frame->session), bytes);
    } catch (const std::exception& e) {
        throwIoException(env, e.what());
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_wasd_viewer_NativeReceiver_stop(JNIEnv*, jobject, jlong handle) {
    // Kotlin stops polling first, then calls this once in its worker's finally.
    delete reinterpret_cast<Receiver*>(handle);
}
