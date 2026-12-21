#include <errno.h>
#include <fcntl.h>
#include <liburing.h>
#include <limits.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/socket.h>
#include <unistd.h>

struct sender {
    struct io_uring ring;
    int socket;
    uint64_t copied_requests;
};

int fdt_uring_probe(void)
{
    struct io_uring ring;
    int result = io_uring_queue_init(8, &ring, 0);
    if (result < 0)
        return result;
    struct io_uring_probe *probe = io_uring_get_probe_ring(&ring);
    result = probe && io_uring_opcode_supported(probe, IORING_OP_SEND_ZC) ? 0 : -EOPNOTSUPP;
    io_uring_free_probe(probe);
    io_uring_queue_exit(&ring);
    return result;
}

void *fdt_uring_open(int descriptor)
{
    struct sender *sender = calloc(1, sizeof(*sender));
    if (!sender)
        return NULL;
    sender->socket = fcntl(descriptor, F_DUPFD_CLOEXEC, 0);
    if (sender->socket < 0) {
        free(sender);
        return NULL;
    }
    int result = io_uring_queue_init(8, &sender->ring, 0);
    if (result < 0) {
        close(sender->socket);
        free(sender);
        errno = -result;
        return NULL;
    }
    return sender;
}

int fdt_uring_send(struct sender *sender, const void *buffer, int length)
{
    struct io_uring_sqe *submission = io_uring_get_sqe(&sender->ring);
    if (!submission)
        return -EBUSY;
    io_uring_prep_send_zc(submission, sender->socket, buffer, length,
                          MSG_DONTWAIT | MSG_NOSIGNAL, IORING_SEND_ZC_REPORT_USAGE);
    int result;
    do {
        result = io_uring_submit(&sender->ring);
    } while (result == -EINTR);
    if (result != 1)
        return result < 0 ? result : -EIO;

    int send_result = 0;
    unsigned flags;
    do {
        struct io_uring_cqe *completion;
        do {
            result = io_uring_wait_cqe(&sender->ring, &completion);
        } while (result == -EINTR);
        if (result < 0)
            return INT_MIN;
        flags = completion->flags;
        if (flags & IORING_CQE_F_NOTIF) {
            if ((uint32_t) completion->res & IORING_NOTIF_USAGE_ZC_COPIED)
                sender->copied_requests++;
        } else {
            send_result = completion->res;
        }
        io_uring_cqe_seen(&sender->ring, completion);
    } while (flags & IORING_CQE_F_MORE);
    return send_result == -EAGAIN ? 0 : send_result;
}

uint64_t fdt_uring_copied_requests(const struct sender *sender)
{
    return sender->copied_requests;
}

void fdt_uring_close(struct sender *sender)
{
    io_uring_queue_exit(&sender->ring);
    close(sender->socket);
    free(sender);
}
