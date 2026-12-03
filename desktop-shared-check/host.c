/* Mimics a host application (Qt) that has already loaded and used the SYSTEM OpenSSL before loading the Kotlin/Native
   shared library. Usage: host <libktbufcheck.so> <ws-url> <https-base-url> [wss-base-url]
   Order: system libssl -> Kotlin .so -> plain ws:// stream first (the Fedora priming trigger) -> HTTPS unary -> WSS stream. */
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>

typedef int (*check_fn)(const char *);

int main(int argc, char **argv) {
    if (argc < 4) { fprintf(stderr, "usage: host lib ws-url https-url [wss-url]\n"); return 2; }
    const char *wss = argc > 4 ? argv[4] : argv[3];

    void *ssl = dlopen("libssl.so.3", RTLD_NOW | RTLD_GLOBAL);
    if (!ssl) { fprintf(stderr, "dlopen libssl.so.3: %s\n", dlerror()); return 2; }
    void *(*client_method)(void) = dlsym(ssl, "TLS_client_method");
    void *(*ctx_new)(const void *) = dlsym(ssl, "SSL_CTX_new");
    void (*ctx_free)(void *) = dlsym(ssl, "SSL_CTX_free");
    void *ctx = ctx_new(client_method());
    printf("host: system libssl SSL_CTX_new -> %s\n", ctx ? "ok" : "NULL");
    if (ctx) ctx_free(ctx);

    void *lib = dlopen(argv[1], RTLD_NOW);
    if (!lib) { fprintf(stderr, "dlopen %s: %s\n", argv[1], dlerror()); return 2; }
    check_fn stream = (check_fn)dlsym(lib, "ktbuf_check_stream");
    check_fn unary = (check_fn)dlsym(lib, "ktbuf_check_unary");
    if (!stream || !unary) { fprintf(stderr, "missing exports\n"); return 2; }

    int failures = 0, r;
    r = stream(argv[2]); printf("plain ws:// stream: %s\n", r == 0 ? "ok" : "FAIL"); failures += r != 0;
    r = unary(argv[3]);  printf("https unary:        %s\n", r == 0 ? "ok" : "FAIL"); failures += r != 0;
    r = stream(wss);     printf("wss stream:         %s\n", r == 0 ? "ok" : "FAIL"); failures += r != 0;

    ctx = ctx_new(client_method());
    printf("host: system libssl SSL_CTX_new afterwards -> %s\n", ctx ? "ok" : "NULL");
    return failures ? 1 : 0;
}
