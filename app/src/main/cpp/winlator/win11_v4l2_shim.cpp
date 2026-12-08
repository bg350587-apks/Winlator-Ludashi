// Winlator 11 — Userspace V4L2 LD_PRELOAD shim for Samsung Galaxy S25+ Camera2 bridge.
// Intercepts /dev/video0 opens and standard Linux V4L2 ioctls from Wine's winegstreamer/v4l2
// backend and feeds live YUYV 640x480 frames streamed over WIN11_WEBCAM_SOCKET by Camera2WebcamService.

#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

namespace {

constexpr int kFakeFdBase = 9001;
constexpr uint32_t kDefaultWidth = 640;
constexpr uint32_t kDefaultHeight = 480;
constexpr uint32_t kFrameSize = kDefaultWidth * kDefaultHeight * 2; // YUYV 4:2:2
constexpr uint32_t kNumBuffers = 2;
constexpr uint32_t kCamMagic = 0x43414D30u; // "CAM0"

struct VirtualCamera {
    bool open = false;
    bool streaming = false;
    int sockFd = -1;
    uint32_t width = kDefaultWidth;
    uint32_t height = kDefaultHeight;
    uint32_t seq = 0;
    uint8_t* buffers[kNumBuffers] = {nullptr, nullptr};
    bool queued[kNumBuffers] = {false, false};
    uint32_t nextDequeue = 0;
};

pthread_mutex_t gLock = PTHREAD_MUTEX_INITIALIZER;
VirtualCamera gCam;

using OpenFn = int (*)(const char*, int, ...);
using CloseFn = int (*)(int);
using IoctlFn = int (*)(int, unsigned long, ...);
using MmapFn = void* (*)(void*, size_t, int, int, int, off_t);
using MunmapFn = int (*)(void*, size_t);
using PollFn = int (*)(struct pollfd*, nfds_t, int);

OpenFn realOpen = nullptr;
CloseFn realClose = nullptr;
IoctlFn realIoctl = nullptr;
MmapFn realMmap = nullptr;
MunmapFn realMunmap = nullptr;
PollFn realPoll = nullptr;

void initSymbols() {
    if (!realOpen) realOpen = reinterpret_cast<OpenFn>(dlsym(RTLD_NEXT, "open"));
    if (!realClose) realClose = reinterpret_cast<CloseFn>(dlsym(RTLD_NEXT, "close"));
    if (!realIoctl) realIoctl = reinterpret_cast<IoctlFn>(dlsym(RTLD_NEXT, "ioctl"));
    if (!realMmap) realMmap = reinterpret_cast<MmapFn>(dlsym(RTLD_NEXT, "mmap"));
    if (!realMunmap) realMunmap = reinterpret_cast<MunmapFn>(dlsym(RTLD_NEXT, "munmap"));
    if (!realPoll) realPoll = reinterpret_cast<PollFn>(dlsym(RTLD_NEXT, "poll"));
}

bool isVirtualVideoPath(const char* path) {
    if (!path) return false;
    const char* configured = getenv("WIN11_V4L2_DEVICE");
    if (configured && strcmp(path, configured) == 0) return true;
    return strcmp(path, "/dev/video0") == 0;
}

bool readExact(int fd, void* dst, size_t n) {
    uint8_t* p = static_cast<uint8_t*>(dst);
    size_t got = 0;
    while (got < n) {
        ssize_t r = read(fd, p + got, n - got);
        if (r <= 0) return false;
        got += static_cast<size_t>(r);
    }
    return true;
}

bool connectCameraSocket() {
    if (gCam.sockFd >= 0) return true;
    const char* sockPath = getenv("WIN11_WEBCAM_SOCKET");
    if (!sockPath || sockPath[0] == '\0') return false;

    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    if (s < 0) return false;

    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    strncpy(addr.sun_path, sockPath, sizeof(addr.sun_path) - 1);
    if (connect(s, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0) {
        if (realClose) realClose(s);
        return false;
    }
    gCam.sockFd = s;
    return true;
}

void fillTestPatternYuyv(uint8_t* dst, uint32_t size) {
    // Neutral dark-slate YUYV frame when Camera2 service is off or paused
    for (uint32_t i = 0; i + 3 < size; i += 4) {
        dst[i] = 32;
        dst[i + 1] = 128;
        dst[i + 2] = 32;
        dst[i + 3] = 128;
    }
}

void pullNextFrame(uint8_t* dst, uint32_t dstCap) {
    if (!connectCameraSocket()) {
        fillTestPatternYuyv(dst, dstCap);
        return;
    }
    uint32_t hdr[4] = {0, 0, 0, 0};
    if (!readExact(gCam.sockFd, hdr, sizeof(hdr))) {
        if (realClose) realClose(gCam.sockFd);
        gCam.sockFd = -1;
        fillTestPatternYuyv(dst, dstCap);
        return;
    }
    uint32_t magic = ntohl(hdr[0]);
    uint32_t byteSize = ntohl(hdr[3]);
    if (magic != kCamMagic || byteSize == 0 || byteSize > dstCap) {
        if (realClose) realClose(gCam.sockFd);
        gCam.sockFd = -1;
        fillTestPatternYuyv(dst, dstCap);
        return;
    }
    if (!readExact(gCam.sockFd, dst, byteSize)) {
        if (realClose) realClose(gCam.sockFd);
        gCam.sockFd = -1;
        fillTestPatternYuyv(dst, dstCap);
    }
}

void ensureBuffersLocked() {
    for (uint32_t i = 0; i < kNumBuffers; ++i) {
        if (!gCam.buffers[i]) {
            gCam.buffers[i] = static_cast<uint8_t*>(
                realMmap(nullptr, kFrameSize, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0)
            );
            if (gCam.buffers[i] != MAP_FAILED) {
                fillTestPatternYuyv(gCam.buffers[i], kFrameSize);
            } else {
                gCam.buffers[i] = nullptr;
            }
        }
    }
}

} // namespace

extern "C" {

int open(const char* pathname, int flags, ...) {
    initSymbols();
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    if (isVirtualVideoPath(pathname)) {
        pthread_mutex_lock(&gLock);
        gCam.open = true;
        ensureBuffersLocked();
        pthread_mutex_unlock(&gLock);
        return kFakeFdBase;
    }
    return realOpen(pathname, flags, mode);
}

int open64(const char* pathname, int flags, ...) {
    initSymbols();
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    if (isVirtualVideoPath(pathname)) {
        return open(pathname, flags, mode);
    }
    return realOpen(pathname, flags, mode);
}

int close(int fd) {
    initSymbols();
    if (fd == kFakeFdBase) {
        pthread_mutex_lock(&gLock);
        gCam.open = false;
        gCam.streaming = false;
        if (gCam.sockFd >= 0) {
            realClose(gCam.sockFd);
            gCam.sockFd = -1;
        }
        pthread_mutex_unlock(&gLock);
        return 0;
    }
    return realClose(fd);
}

void* mmap(void* addr, size_t length, int prot, int flags, int fd, off_t offset) {
    initSymbols();
    if (fd == kFakeFdBase) {
        pthread_mutex_lock(&gLock);
        ensureBuffersLocked();
        uint32_t idx = static_cast<uint32_t>(offset / kFrameSize);
        if (idx >= kNumBuffers) idx = 0;
        void* ptr = gCam.buffers[idx];
        pthread_mutex_unlock(&gLock);
        return ptr ? ptr : MAP_FAILED;
    }
    return realMmap(addr, length, prot, flags, fd, offset);
}

int munmap(void* addr, size_t length) {
    initSymbols();
    pthread_mutex_lock(&gLock);
    for (uint32_t i = 0; i < kNumBuffers; ++i) {
        if (gCam.buffers[i] == addr) {
            pthread_mutex_unlock(&gLock);
            return 0;
        }
    }
    pthread_mutex_unlock(&gLock);
    return realMunmap(addr, length);
}

int poll(struct pollfd* fds, nfds_t nfds, int timeout) {
    initSymbols();
    for (nfds_t i = 0; i < nfds; ++i) {
        if (fds[i].fd == kFakeFdBase) {
            fds[i].revents = POLLIN;
            return 1;
        }
    }
    return realPoll(fds, nfds, timeout);
}

int ioctl(int fd, unsigned long request, ...) {
    initSymbols();
    va_list ap;
    va_start(ap, request);
    void* arg = va_arg(ap, void*);
    va_end(ap);

    if (fd != kFakeFdBase) {
        return realIoctl(fd, request, arg);
    }

    pthread_mutex_lock(&gLock);
    int rc = 0;
    switch (request) {
        case VIDIOC_QUERYCAP: {
            auto* cap = static_cast<struct v4l2_capability*>(arg);
            memset(cap, 0, sizeof(*cap));
            strncpy(reinterpret_cast<char*>(cap->driver), "win11_cam2", sizeof(cap->driver) - 1);
            strncpy(reinterpret_cast<char*>(cap->card), "Galaxy S25+ Spectra Webcam", sizeof(cap->card) - 1);
            strncpy(reinterpret_cast<char*>(cap->bus_info), "platform:win11-camera2", sizeof(cap->bus_info) - 1);
            cap->version = 0x00010000;
            cap->capabilities = V4L2_CAP_VIDEO_CAPTURE | V4L2_CAP_STREAMING | V4L2_CAP_DEVICE_CAPS;
            cap->device_caps = V4L2_CAP_VIDEO_CAPTURE | V4L2_CAP_STREAMING;
            break;
        }
        case VIDIOC_ENUM_FMT: {
            auto* fmtdesc = static_cast<struct v4l2_fmtdesc*>(arg);
            if (fmtdesc->index > 0 || fmtdesc->type != V4L2_BUF_TYPE_VIDEO_CAPTURE) {
                errno = EINVAL;
                rc = -1;
            } else {
                fmtdesc->pixelformat = V4L2_PIX_FMT_YUYV;
                strncpy(reinterpret_cast<char*>(fmtdesc->description), "YUYV 4:2:2", sizeof(fmtdesc->description) - 1);
            }
            break;
        }
        case VIDIOC_ENUM_FRAMESIZES: {
            auto* fsize = static_cast<struct v4l2_frmsizeenum*>(arg);
            if (fsize->index > 0) {
                errno = EINVAL;
                rc = -1;
            } else {
                fsize->type = V4L2_FRMSIZE_TYPE_DISCRETE;
                fsize->discrete.width = kDefaultWidth;
                fsize->discrete.height = kDefaultHeight;
            }
            break;
        }
        case VIDIOC_ENUM_FRAMEINTERVALS: {
            auto* fival = static_cast<struct v4l2_frmivalenum*>(arg);
            if (fival->index > 0) {
                errno = EINVAL;
                rc = -1;
            } else {
                fival->type = V4L2_FRMIVAL_TYPE_DISCRETE;
                fival->discrete.numerator = 1;
                fival->discrete.denominator = 30;
            }
            break;
        }
        case VIDIOC_G_FMT:
        case VIDIOC_S_FMT:
        case VIDIOC_TRY_FMT: {
            auto* fmt = static_cast<struct v4l2_format*>(arg);
            fmt->type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
            fmt->fmt.pix.width = gCam.width;
            fmt->fmt.pix.height = gCam.height;
            fmt->fmt.pix.pixelformat = V4L2_PIX_FMT_YUYV;
            fmt->fmt.pix.field = V4L2_FIELD_NONE;
            fmt->fmt.pix.bytesperline = gCam.width * 2;
            fmt->fmt.pix.sizeimage = kFrameSize;
            fmt->fmt.pix.colorspace = V4L2_COLORSPACE_SRGB;
            break;
        }
        case VIDIOC_REQBUFS: {
            auto* req = static_cast<struct v4l2_requestbuffers*>(arg);
            req->count = kNumBuffers;
            req->memory = V4L2_MEMORY_MMAP;
            ensureBuffersLocked();
            break;
        }
        case VIDIOC_QUERYBUF: {
            auto* buf = static_cast<struct v4l2_buffer*>(arg);
            if (buf->index >= kNumBuffers) {
                errno = EINVAL;
                rc = -1;
            } else {
                buf->type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
                buf->memory = V4L2_MEMORY_MMAP;
                buf->length = kFrameSize;
                buf->bytesused = kFrameSize;
                buf->m.offset = buf->index * kFrameSize;
                buf->flags = V4L2_BUF_FLAG_MAPPED;
            }
            break;
        }
        case VIDIOC_QBUF: {
            auto* buf = static_cast<struct v4l2_buffer*>(arg);
            if (buf->index < kNumBuffers) gCam.queued[buf->index] = true;
            break;
        }
        case VIDIOC_DQBUF: {
            auto* buf = static_cast<struct v4l2_buffer*>(arg);
            uint32_t idx = gCam.nextDequeue % kNumBuffers;
            gCam.nextDequeue = (idx + 1) % kNumBuffers;
            if (gCam.buffers[idx]) {
                pullNextFrame(gCam.buffers[idx], kFrameSize);
            }
            gCam.queued[idx] = false;
            buf->index = idx;
            buf->type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
            buf->memory = V4L2_MEMORY_MMAP;
            buf->length = kFrameSize;
            buf->bytesused = kFrameSize;
            buf->m.offset = idx * kFrameSize;
            buf->sequence = gCam.seq++;
            buf->flags = V4L2_BUF_FLAG_MAPPED | V4L2_BUF_FLAG_DONE;
            break;
        }
        case VIDIOC_STREAMON:
            gCam.streaming = true;
            connectCameraSocket();
            break;
        case VIDIOC_STREAMOFF:
            gCam.streaming = false;
            break;
        default:
            errno = ENOTTY;
            rc = -1;
            break;
    }
    pthread_mutex_unlock(&gLock);
    return rc;
}

} // extern "C"
