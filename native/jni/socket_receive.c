/* POSIX I/O bridge for a reader-owned, already connected/bound duplicate FD.
 * No fd retention, ownership transfer, blocking flag changes, or unbounded poll. */
#include <jni.h>
#include <errno.h>
#include <stddef.h>
#include <stdint.h>
#include <poll.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <netinet/tcp.h>

#define JNI_NAME(x) Java_io_github_externalvnc_repo_manager_rfb_codec_NativeSocketIo_##x

/* Stable bridge status values, never raw platform errno. */
enum receive_status {
    RECEIVE_FAILED = -2, RECEIVE_INVALID_ARGUMENT = -3, RECEIVE_INVALID_FD = -4,
    RECEIVE_RESET = -5, RECEIVE_TIMEOUT = -6, RECEIVE_NETWORK_UNREACHABLE = -7,
    RECEIVE_ABORTED = -8, RECEIVE_NOT_CONNECTED = -9, RECEIVE_BROKEN_PIPE = -10
};

static int receive_error(int error) {
    switch (error) {
        case EBADF: case ENOTSOCK: return RECEIVE_INVALID_FD;
        case ECONNRESET: return RECEIVE_RESET;
        case ETIMEDOUT: return RECEIVE_TIMEOUT;
        case ENETDOWN: case ENETUNREACH: case EHOSTUNREACH: return RECEIVE_NETWORK_UNREACHABLE;
        case ECONNABORTED: return RECEIVE_ABORTED;
        case ENOTCONN: return RECEIVE_NOT_CONNECTED;
        case EPIPE: return RECEIVE_BROKEN_PIPE;
        default: return RECEIVE_FAILED;
    }
}

static int receive_chunk(int fd, void *dst, size_t len) {
    struct pollfd p = { .fd = fd, .events = POLLIN };
    int ready = poll(&p, 1, 100);
    if (ready == 0 || (ready < 0 && errno == EINTR)) return 0;
    if (ready < 0) return receive_error(errno);
    if (p.revents & POLLNVAL) return RECEIVE_INVALID_FD;
    ssize_t n = recv(fd, dst, len, MSG_DONTWAIT);
    if (n > 0) return (int)n;
    if (n == 0) return -1;
    return errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR ? 0 : receive_error(errno);
}

JNIEXPORT jint JNICALL JNI_NAME(nativeVersion)(JNIEnv *env, jclass type) {
    (void)env; (void)type; return 2;
}

JNIEXPORT jint JNICALL JNI_NAME(nativeReceive)(JNIEnv *env, jclass type, jint fd,
        jobject buffer, jint offset, jint length) {
    (void)type;
    if (fd < 0 || !buffer || offset < 0 || length <= 0 || length > 65536) return RECEIVE_INVALID_ARGUMENT;
    jlong cap = (*env)->GetDirectBufferCapacity(env, buffer);
    void *data = (*env)->GetDirectBufferAddress(env, buffer);
    if (!data || cap < 0 || (jlong)offset + length > cap) return RECEIVE_INVALID_ARGUMENT;
    return receive_chunk(fd, (uint8_t *)data + offset, (size_t)length);
}

JNIEXPORT jboolean JNICALL JNI_NAME(nativeTcpInfo)(JNIEnv *env, jclass type, jint fd, jlongArray out) {
    (void)type;
    if (fd < 0 || !out || (*env)->GetArrayLength(env, out) != 5) return JNI_FALSE;
    struct tcp_info info = {0};
    socklen_t size = sizeof(info);
    if (getsockopt(fd, IPPROTO_TCP, TCP_INFO, &info, &size) != 0 ||
            size < (socklen_t)(offsetof(struct tcp_info, tcpi_total_retrans) + sizeof(info.tcpi_total_retrans))) return JNI_FALSE;
    jlong values[5] = {info.tcpi_rtt, info.tcpi_rttvar, info.tcpi_snd_cwnd, info.tcpi_total_retrans, info.tcpi_unacked};
    (*env)->SetLongArrayRegion(env, out, 0, 5, values);
    return (*env)->ExceptionCheck(env) ? JNI_FALSE : JNI_TRUE;
}
