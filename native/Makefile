CC ?= cc
CFLAGS ?= -O3 -Wall -Wextra -Werror

.PHONY: all clean
all: libfdt_uring.so libfdt_rdma.so

libfdt_uring.so: uring_send.c
	$(CC) $(CPPFLAGS) $(CFLAGS) -fPIC -shared $(LDFLAGS) -o $@ $< -luring

libfdt_rdma.so: rdma_benchmark.c
	$(CC) $(CPPFLAGS) $(CFLAGS) -fPIC -shared $(LDFLAGS) -o $@ $< -lrdmacm -libverbs

clean:
	$(RM) libfdt_uring.so libfdt_rdma.so
