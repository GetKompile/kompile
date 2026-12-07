/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
#include <stdint.h>
#include <unistd.h>

/*
 * Android bionic support archives ship java/net/nio/zip/prefs/extnet without
 * libmanagement_ext.a. Provide the POSIX sysconf implementation for
 * com.sun.management.internal.OperatingSystemImpl.getTotalMemorySize0 so
 * GraalVM AOT links cleanly with -Wl,--no-undefined and reports device RAM.
 */
int64_t Java_com_sun_management_internal_OperatingSystemImpl_getTotalMemorySize0(
        void *env, void *obj) {
    (void)env;
    (void)obj;
    long pages = sysconf(_SC_PHYS_PAGES);
    long page_size = sysconf(_SC_PAGE_SIZE);
    if (pages <= 0 || page_size <= 0) {
        return -1;
    }
    return (int64_t)pages * (int64_t)page_size;
}
