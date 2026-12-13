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
    assert(receive_chunk(pair[0], dst, sizeof dst) == -2);
    assert(map_receive_errno(ECONNABORTED) == -3);
    assert(map_receive_errno(ECONNRESET) == -4);
    assert(map_receive_errno(ETIMEDOUT) == -5);
    assert(map_receive_errno(ENETUNREACH) == -6);
    assert(map_receive_errno(EHOSTUNREACH) == -7);
    assert(map_receive_errno(EPIPE) == -8);
    assert(map_receive_errno(ENOTCONN) == -9);
    assert(map_receive_errno(EPERM) == -10);
    assert(map_receive_errno(ENETDOWN) == -11);
    assert(map_receive_errno(EBADF) == -2);
    return 0;
}
