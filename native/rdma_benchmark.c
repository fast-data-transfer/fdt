#include <errno.h>
#include <netinet/in.h>
#include <poll.h>
#include <rdma/rdma_cma.h>
#include <rdma/rdma_verbs.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define DEPTH 16
#define COOKIE_BYTES 16
#define COMPLETE_TIMEOUT_MS 250

struct receiver {
    struct rdma_cm_id *id;
    struct ibv_mr *memory;
    unsigned char *buffers;
    size_t size;
    size_t stride;
};

int fdt_rdma_probe(void)
{
    int count = 0;
    struct ibv_device **devices = ibv_get_device_list(&count);
    if (!devices)
        return -errno;
    ibv_free_device_list(devices);
    return count > 0 ? 0 : -ENODEV;
}

static int last_error(void)
{
    return errno > 0 ? errno : EIO;
}

static struct ibv_qp_init_attr queue_attributes(void)
{
    struct ibv_qp_init_attr attr = {0};
    attr.qp_type = IBV_QPT_RC;
    attr.cap.max_send_wr = DEPTH;
    attr.cap.max_recv_wr = DEPTH;
    attr.cap.max_send_sge = 1;
    attr.cap.max_recv_sge = 1;
    attr.sq_sig_all = 1;
    return attr;
}

static int address(const char *host, int port, bool passive, struct rdma_addrinfo **result)
{
    struct rdma_addrinfo hints = {0};
    hints.ai_flags = RAI_NUMERICHOST | (passive ? RAI_PASSIVE : 0);
    hints.ai_port_space = RDMA_PS_TCP;
    hints.ai_qp_type = IBV_QPT_RC;
    char service[6];
    snprintf(service, sizeof(service), "%u", (unsigned) (uint16_t) port);
    return rdma_getaddrinfo(host, service, &hints, result);
}

void *fdt_rdma_listen(const char *host)
{
    struct rdma_addrinfo *info = NULL;
    struct rdma_cm_id *listener = NULL;
    struct ibv_qp_init_attr attr = queue_attributes();
    if (address(host, 0, true, &info))
        return NULL;
    int result = rdma_create_ep(&listener, info, NULL, &attr);
    rdma_freeaddrinfo(info);
    if (result)
        return NULL;
    if (!rdma_listen(listener, DEPTH))
        return listener;
    int error = last_error();
    rdma_destroy_ep(listener);
    errno = error;
    return NULL;
}

int fdt_rdma_port(struct rdma_cm_id *listener)
{
    return ntohs(rdma_get_src_port(listener));
}

void fdt_rdma_close_listener(struct rdma_cm_id *listener)
{
    rdma_destroy_ep(listener);
}

static int ready(int fd, int timeout)
{
    struct pollfd event = {.fd = fd, .events = POLLIN};
    int result;
    do {
        result = poll(&event, 1, timeout);
    } while (result < 0 && errno == EINTR);
    if (result < 0)
        return -last_error();
    if (result > 0 && !(event.revents & POLLIN))
        return -EIO;
    return result;
}

static int completions(struct ibv_cq *queue, struct ibv_comp_channel *channel,
                       struct ibv_wc *events, int count)
{
    int received = ibv_poll_cq(queue, count, events);
    if (received != 0)
        return received < 0 ? -EIO : received;
    int result = ibv_req_notify_cq(queue, 0);
    if (result)
        return -result;
    received = ibv_poll_cq(queue, count, events);
    if (received != 0)
        return received < 0 ? -EIO : received;
    result = ready(channel->fd, COMPLETE_TIMEOUT_MS);
    if (result <= 0)
        return result;
    struct ibv_cq *event_queue;
    void *context;
    if (ibv_get_cq_event(channel, &event_queue, &context))
        return -last_error();
    ibv_ack_cq_events(event_queue, 1);
    received = ibv_poll_cq(queue, count, events);
    return received < 0 ? -EIO : received;
}

static int post_receive(struct receiver *receiver, unsigned slot)
{
    return rdma_post_recv(receiver->id, (void *) (uintptr_t) slot,
                          receiver->buffers + slot * receiver->stride, receiver->size, receiver->memory);
}

void fdt_rdma_close_receiver(struct receiver *receiver)
{
    rdma_disconnect(receiver->id);
    rdma_destroy_qp(receiver->id);
    if (receiver->memory)
        rdma_dereg_mr(receiver->memory);
    rdma_destroy_ep(receiver->id);
    free(receiver->buffers);
    free(receiver);
}

int fdt_rdma_accept(struct rdma_cm_id *listener, const void *cookie, int size, void **output)
{
    int status = ready(listener->channel->fd, COMPLETE_TIMEOUT_MS);
    if (status <= 0)
        return status;
    struct rdma_cm_id *id = NULL;
    if (rdma_get_request(listener, &id))
        return -last_error();
    const struct rdma_conn_param *request = &id->event->param.conn;
    if (request->private_data_len < COOKIE_BYTES ||
        memcmp(request->private_data, cookie, COOKIE_BYTES) != 0) {
        rdma_reject(id, NULL, 0);
        rdma_destroy_ep(id);
        return -EACCES;
    }
    struct receiver *receiver = calloc(1, sizeof(*receiver));
    if (!receiver) {
        rdma_reject(id, NULL, 0);
        rdma_destroy_ep(id);
        return -ENOMEM;
    }
    receiver->id = id;
    receiver->size = (size_t) size;
    receiver->stride = (receiver->size + 4095) & ~(size_t) 4095;
    if (posix_memalign((void **) &receiver->buffers, 4096, receiver->stride * DEPTH)) {
        fdt_rdma_close_receiver(receiver);
        return -ENOMEM;
    }
    receiver->memory = rdma_reg_msgs(id, receiver->buffers, receiver->stride * DEPTH);
    if (!receiver->memory)
        goto failure;
    for (unsigned slot = 0; slot < DEPTH; slot++) {
        if (post_receive(receiver, slot))
            goto failure;
    }
    if (rdma_accept(id, NULL))
        goto failure;
    *output = receiver;
    return 1;

failure:
    status = last_error();
    fdt_rdma_close_receiver(receiver);
    return -status;
}

int fdt_rdma_receive(struct receiver *receiver)
{
    struct ibv_wc events[DEPTH];
    int count = completions(receiver->id->recv_cq, receiver->id->recv_cq_channel, events, DEPTH);
    if (count <= 0)
        return count;
    int bytes = 0;
    for (int i = 0; i < count; i++) {
        if (events[i].status != IBV_WC_SUCCESS)
            return -EIO;
        bytes += (int) events[i].byte_len;
        if (post_receive(receiver, (unsigned) events[i].wr_id))
            return -last_error();
    }
    return bytes;
}

struct sender {
    struct rdma_cm_id *id;
    struct ibv_mr *memory;
    unsigned outstanding;
    unsigned block_size;
};

void fdt_rdma_close_sender(struct sender *sender)
{
    rdma_disconnect(sender->id);
    rdma_destroy_qp(sender->id);
    if (sender->memory)
        rdma_dereg_mr(sender->memory);
    rdma_destroy_ep(sender->id);
    free(sender);
}

void *fdt_rdma_connect(const char *host, int port, const void *cookie, void *buffer, int size)
{
    struct sender *sender = calloc(1, sizeof(*sender));
    if (!sender)
        return NULL;
    struct rdma_addrinfo *info = NULL;
    struct ibv_qp_init_attr attr = queue_attributes();
    sender->block_size = (unsigned) size;
    if (address(host, port, false, &info))
        goto failure_without_id;
    int result = rdma_create_ep(&sender->id, info, NULL, &attr);
    rdma_freeaddrinfo(info);
    if (result)
        goto failure_without_id;
    sender->memory = rdma_reg_msgs(sender->id, buffer, (size_t) size);
    if (!sender->memory)
        goto failure;
    struct rdma_conn_param parameters = {
        .private_data = cookie, .private_data_len = COOKIE_BYTES, .retry_count = 3, .rnr_retry_count = 3
    };
    if (rdma_connect(sender->id, &parameters))
        goto failure;
    return sender;

failure:
    result = last_error();
    fdt_rdma_close_sender(sender);
    errno = result;
    return NULL;
failure_without_id:
    result = last_error();
    free(sender);
    errno = result;
    return NULL;
}

int fdt_rdma_send(struct sender *sender, int allow_post)
{
    if (allow_post) {
        while (sender->outstanding < DEPTH) {
            if (rdma_post_send(sender->id, NULL, sender->memory->addr, sender->block_size, sender->memory, 0))
                return -last_error();
            sender->outstanding++;
        }
    }
    if (!sender->outstanding)
        return 0;
    struct ibv_wc events[DEPTH];
    int count = completions(sender->id->send_cq, sender->id->send_cq_channel, events, DEPTH);
    if (count <= 0)
        return count;
    for (int i = 0; i < count; i++) {
        if (events[i].status != IBV_WC_SUCCESS)
            return -EIO;
    }
    sender->outstanding -= (unsigned) count;
    return count * (int) sender->block_size;
}

int fdt_rdma_pending(const struct sender *sender)
{
    return (int) sender->outstanding;
}
