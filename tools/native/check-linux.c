// The two Libbulletjme 23.2.0 queries below are constants. Neither dereferences JNI arguments.
#include <dlfcn.h>
#include <gnu/libc-version.h>
#include <jni.h>
#include <stdio.h>
#include <string.h>

typedef jboolean (JNICALL *Query)(JNIEnv *, jclass);

int main(int argc, char **argv) {
    if (argc != 2 || strcmp(gnu_get_libc_version(), "2.28") != 0) {
        fprintf(stderr, "Expected the private glibc 2.28 loader and one library path\n");
        return 2;
    }
    void *lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        fprintf(stderr, "%s\n", dlerror());
        return 1;
    }
    Query dp = (Query)dlsym(lib, "Java_com_jme3_bullet_util_NativeLibrary_isDoublePrecision");
    Query mt = (Query)dlsym(lib, "Java_com_jme3_bullet_util_NativeLibrary_isThreadSafe");
    if (!dp || !mt || dp(NULL, NULL) != JNI_TRUE || mt(NULL, NULL) != JNI_FALSE) {
        fprintf(stderr, "Expected a single-threaded double-precision Libbulletjme\n");
        return 1;
    }
    if (!dlsym(lib, "Java_com_jme3_bullet_RotaryGraph_abi")
            || !dlsym(lib, "Java_com_jme3_bullet_RotaryGraph_configure")
            || !dlsym(lib, "Java_com_jme3_bullet_RotaryGraph_submit")
            || !dlsym(lib, "Java_com_jme3_bullet_RotaryGraph_collect")) {
        fprintf(stderr, "Missing rotary JNI functions\n");
        return 1;
    }
    printf("glibc=%s dlopen=OK double=true mt=false rotary=true\n", gnu_get_libc_version());
    return 0;
}
