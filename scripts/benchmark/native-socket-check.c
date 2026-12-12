#include <assert.h>
#include <string.h>
#include <unistd.h>
#include "../../native/jni/socket_receive.c"

int main(void) {
    int pair[2];
    unsigned char dst[16];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0);
    memset(dst, 0x7f, sizeof dst);
    assert(receive_chunk(pair[0], dst+2, 3) == 0);
    assert(send(pair[1], "abcdef", 6, 0) == 6);
    assert(receive_chunk(pair[0], dst+2, 3) == 3);
    assert(memcmp(dst+2, "abc", 3) == 0 && dst[1] == 0x7f && dst[5] == 0x7f);
    assert(receive_chunk(pair[0], dst+5, 3) == 3);
    assert(memcmp(dst+2, "abcdef", 6) == 0);
    assert(close(pair[1]) == 0);
    assert(receive_chunk(pair[0], dst, sizeof dst) == -1);
    assert(close(pair[0]) == 0);
    assert(receive_chunk(pair[0], dst, sizeof dst) == RECEIVE_INVALID_FD);
    int pipes[2];
    assert(pipe(pipes) == 0);
    assert(write(pipes[1], "x", 1) == 1);
    assert(receive_chunk(pipes[0], dst, sizeof dst) == RECEIVE_INVALID_FD);
    assert(close(pipes[0]) == 0 && close(pipes[1]) == 0);
    assert(receive_error(ECONNRESET) == RECEIVE_RESET);
    assert(receive_error(ETIMEDOUT) == RECEIVE_TIMEOUT);
    assert(receive_error(ENETUNREACH) == RECEIVE_NETWORK_UNREACHABLE);
    assert(receive_error(ECONNABORTED) == RECEIVE_ABORTED);
    assert(receive_error(ENOTCONN) == RECEIVE_NOT_CONNECTED);
    assert(receive_error(EPIPE) == RECEIVE_BROKEN_PIPE);
    assert(receive_error(EIO) == RECEIVE_FAILED);
    return 0;
}
