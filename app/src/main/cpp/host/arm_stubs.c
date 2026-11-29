// Stubs so the static ARM test binary links without libdl/liblog.
#include <stddef.h>
void* dlopen(const char* f, int m) { (void)f; (void)m; return NULL; }
char* dlerror(void) { return "static"; }
void* dlsym(void* h, const char* s) { (void)h; (void)s; return NULL; }
int dlclose(void* h) { (void)h; return 0; }
int dladdr(const void* a, void* i) { (void)a; (void)i; return 0; }
int __android_log_print(int p, const char* t, const char* f, ...) { (void)p; (void)t; (void)f; return 0; }
