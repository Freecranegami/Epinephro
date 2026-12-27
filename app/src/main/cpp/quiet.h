// Put in front of every C and C++ file (see CMakeLists.txt): at the "Light" diagnostics level (LAS_LIGHT=1) only
// errors reach Android's log.
#pragma once
#include <android/log.h>
#include <stdlib.h>

static inline int las_quiet(void) {
    static int q = -1;
    if (q < 0) {
        const char *e = getenv("LAS_LIGHT");
        if (!e) return 0;              /* not set yet: ask again next time */
        q = *e == '1';
    }
    return q;
}
#define __android_log_print(prio, ...) \
    ((prio) < ANDROID_LOG_ERROR && las_quiet() ? 0 : __android_log_print((prio), __VA_ARGS__))
