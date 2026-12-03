/* Real bundled Mongoose sockets, using the same IPv6-only build flag as Android. */
#include "listener_pair.h"
#include "mongoose/mongoose.h"
#include <assert.h>
#ifndef _WIN32
#include <ifaddrs.h>
#include <sys/time.h>
#include "listener_arrival_probe.h"

static void receipt(struct mg_connection *connection,int event,void *data) {
    if (event==MG_EV_HTTP_MSG) ap_reply(connection,(struct mg_http_message *)data);
}

/* Same-host non-loopback route, not a substitute for a second-device LAN test. */
static void check_nonloopback(struct mg_mgr *manager, int port) {
    struct ifaddrs *interfaces=NULL;
    assert(getifaddrs(&interfaces)==0);
    struct sockaddr_in target={0};
    for (struct ifaddrs *item=interfaces;item;item=item->ifa_next) {
        if (!item->ifa_addr || item->ifa_addr->sa_family!=AF_INET) continue;
        struct sockaddr_in *candidate=(struct sockaddr_in *)item->ifa_addr;
        uint32_t ip=ntohl(candidate->sin_addr.s_addr);
        if (!ip || (ip>>24)==127) continue;
        target=*candidate; break;
    }
    freeifaddrs(interfaces);
    if (!target.sin_family) { puts("SKIP: no non-loopback IPv4 address"); return; }
    target.sin_port=htons((uint16_t)port);
    int client=socket(AF_INET,SOCK_STREAM,IPPROTO_TCP); assert(client>=0);
    struct timeval timeout={2,0};
    assert(!setsockopt(client,SOL_SOCKET,SO_RCVTIMEO,&timeout,sizeof(timeout)));
    assert(!connect(client,(struct sockaddr *)&target,sizeof(target)));
    const char request[]="GET /adaway-listener-probe/0123456789abcdef0123456789abcdef HTTP/1.1\r\nHost: test\r\nConnection: close\r\n\r\n";
    assert(send(client,request,sizeof(request)-1,0)==(ssize_t)(sizeof(request)-1));
    for (int i=0;i<20;i++) mg_mgr_poll(manager,10);
    char response[2048]={0}; size_t used=0;
    while (used<sizeof(response)-1) {
        ssize_t n=recv(client,response+used,sizeof(response)-1-used,0);
        if(n<=0) break;
        used+=(size_t)n;
        if(strstr(response,"adaway-listener:0123456789abcdef0123456789abcdef")) break;
    }
    assert(strstr(response,"200 OK"));
    assert(strstr(response,"adaway-listener:0123456789abcdef0123456789abcdef"));
    close(client);
    puts("Non-loopback IPv4 HTTP receipt verified on same host");
}
#endif

int main(void) {
    struct mg_mgr manager;
    mg_mgr_init(&manager);
    #ifndef _WIN32
    struct mg_connection *http=mg_http_listen(&manager,"http://0.0.0.0:0",receipt,NULL);
#else
    struct mg_connection *http=mg_http_listen(&manager,"http://0.0.0.0:0",NULL,NULL);
#endif
     /* NOSONAR(c:S5332): disposable socket fixture, no requests or credentials. */
    struct mg_connection *https=mg_http_listen(&manager,"https://0.0.0.0:0",NULL,NULL);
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
    int error=0;
    assert(la_probe("127.0.0.1",hp,&error)>0);
    assert(la_probe("::1",hp,&error)>0);
#ifndef _WIN32
    check_nonloopback(&manager,hp);
#endif
    mg_mgr_free(&manager);
    assert(la_probe("127.0.0.1",hp,&error)==0);
    assert(la_probe("::1",hp,&error)==0);
    puts("Bundled Mongoose: simultaneous wildcard IPv4 + IPv6 HTTP/TLS listeners and release passed");
    return 0;
}
