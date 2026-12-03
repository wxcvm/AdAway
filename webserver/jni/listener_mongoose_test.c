/* Real bundled Mongoose sockets, using the same IPv6-only build flag as Android. */
#include "listener_pair.h"
#include "mongoose/mongoose.h"
#include <assert.h>
#ifndef _WIN32
#include <ifaddrs.h>

struct accept_probe {
    struct mg_addr expected_peer;
    int accepted;
};

static void record_tcp_accept(struct mg_connection *connection, int event, void *data) {
    (void)data;
    if (event != MG_EV_ACCEPT) return;
    struct accept_probe *probe = connection->fn_data;
    if (probe->expected_peer.port && !connection->rem.is_ip6 &&
        connection->rem.addr.ip4 == probe->expected_peer.addr.ip4 &&
        connection->rem.port == probe->expected_peer.port) {
        probe->accepted = 1;
    }
    connection->is_closing = 1;
}

/* Deliberately transport-only: no plaintext application server or payload. */
static void check_tcp_accept(struct mg_mgr *manager, int port, struct accept_probe *probe,
                             struct sockaddr_in target) {
    target.sin_port = htons((uint16_t)port);
    int client = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    assert(client >= 0);
    assert(connect(client, (struct sockaddr *)&target, sizeof(target)) == 0);
    struct sockaddr_in local = {0};
    socklen_t local_size = sizeof(local);
    assert(getsockname(client, (struct sockaddr *)&local, &local_size) == 0);
    assert(local.sin_family == AF_INET && local.sin_addr.s_addr == target.sin_addr.s_addr);
    probe->accepted = 0;
    probe->expected_peer.addr.ip4 = local.sin_addr.s_addr;
    probe->expected_peer.port = local.sin_port;
    for (int i = 0; i < 20 && !probe->accepted; ++i) mg_mgr_poll(manager, 10);
    close(client);
    assert(probe->accepted);
    probe->expected_peer.port = 0;
}

/* Same-host non-loopback acceptance is not external LAN/TLS verification. */
static void check_nonloopback(struct mg_mgr *manager, int port, struct accept_probe *probe) {
    struct ifaddrs *interfaces = NULL;
    if (getifaddrs(&interfaces) != 0) {
        assert(errno == EPERM || errno == EACCES);
        puts("SKIP: sandbox forbids network-interface enumeration");
        return;
    }

    struct sockaddr_in target = {0};
    for (const struct ifaddrs *item = interfaces; item; item = item->ifa_next) {
        if (!item->ifa_addr || item->ifa_addr->sa_family != AF_INET) continue;
        const struct sockaddr_in *candidate = (const struct sockaddr_in *)item->ifa_addr;
        uint32_t ip = ntohl(candidate->sin_addr.s_addr);
        if (!ip || (ip >> 24) == 127) continue;
        target = *candidate;
        break;
    }
    freeifaddrs(interfaces);
    if (!target.sin_family) {
        puts("SKIP: no non-loopback IPv4 address");
        return;
    }
    check_tcp_accept(manager, port, probe, target);
    puts("Non-loopback IPv4 TCP accept verified on same host");
}

#endif

int main(void) {
    struct mg_mgr manager;
    mg_mgr_init(&manager);
#ifndef _WIN32
    struct accept_probe probe = {0};
    const struct mg_connection *http = mg_listen(&manager, "tcp://0.0.0.0:0", record_tcp_accept, &probe);
#else
    const struct mg_connection *http = mg_listen(&manager, "tcp://0.0.0.0:0", NULL, NULL);
#endif
    const struct mg_connection *https = mg_http_listen(&manager, "https://0.0.0.0:0", NULL, NULL);
    assert(http && https);
    int hp=ntohs(http->loc.port),sp=ntohs(https->loc.port);
    assert(hp && sp && hp!=sp);
    lp_pair pair={0};
    assert(lp_set(&pair,"--listen-ipv4","0.0.0.0"));
    assert(lp_set(&pair,"--listen-ipv6","::"));
    char h[128],s[128],h6[128],s6[128];
    lp_urls(&pair,"",0,hp,sp,h,s,h6,s6);
    assert(mg_http_listen(&manager,h6,NULL,NULL));
    assert(mg_http_listen(&manager,s6,NULL,NULL));
#ifndef _WIN32
    struct sockaddr_in loopback = {0};
    loopback.sin_family = AF_INET;
    loopback.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    check_tcp_accept(&manager, hp, &probe, loopback);
    puts("Loopback IPv4 TCP accept verified");
    check_nonloopback(&manager, hp, &probe);
#endif
    int error=0;
    assert(la_probe("127.0.0.1",hp,&error)>0);
    assert(la_probe("::1",hp,&error)>0);
    mg_mgr_free(&manager);
    assert(la_probe("127.0.0.1",hp,&error)==0);
    assert(la_probe("::1",hp,&error)==0);
    puts("Bundled Mongoose: simultaneous wildcard IPv4 + IPv6 TCP binds and release passed");
    return 0;
}
