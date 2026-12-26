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
#include <sys/sysinfo.h>
#include <unistd.h>

/*
 * Android bionic API 28 lacks getloadavg(3) (introduced in API 29). Provide a
 * POSIX-compatible shim backed by Linux sysinfo(2) so java.lang.management
 * OperatingSystemMXBean.getSystemLoadAverage() links cleanly under API 28.
 */
int getloadavg(double loadavg[], int nelem) {
    if (loadavg == NULL || nelem <= 0) {
        return -1;
    }
    struct sysinfo si;
    if (sysinfo(&si) != 0) {
        return -1;
    }
    int count = nelem < 3 ? nelem : 3;
    const double scale = (double)(1UL << SI_LOAD_SHIFT);
    for (int i = 0; i < count; ++i) {
        loadavg[i] = (double)si.loads[i] / scale;
    }
    return count;
}

/*
 * Android bionic support archives ship java/net/nio/zip/prefs/extnet without
 * libmanagement_ext.a. Provide POSIX sysconf / fallback implementations for
 * com.sun.management.internal.OperatingSystemImpl native methods so GraalVM
 * AOT links cleanly with -Wl,--no-undefined and reports device RAM / CPUs.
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

int64_t Java_com_sun_management_internal_OperatingSystemImpl_getFreeMemorySize0(
        void *env, void *obj) {
    (void)env;
    (void)obj;
    long avail_pages = sysconf(_SC_AVPHYS_PAGES);
    long page_size = sysconf(_SC_PAGE_SIZE);
    if (avail_pages < 0 || page_size <= 0) {
        return -1;
    }
    return (int64_t)avail_pages * (int64_t)page_size;
}

int32_t Java_com_sun_management_internal_OperatingSystemImpl_getHostOnlineCpuCount0(
        void *env, void *obj) {
    (void)env;
    (void)obj;
    long n = sysconf(_SC_NPROCESSORS_ONLN);
    if (n <= 0) {
        return -1;
    }
    return (int32_t)n;
}

double Java_com_sun_management_internal_OperatingSystemImpl_getCpuLoad0(
        void *env, void *obj) {
    (void)env;
    (void)obj;
    return -1.0;
}

double Java_com_sun_management_internal_OperatingSystemImpl_getSingleCpuLoad0(
        void *env, void *obj, int32_t cpuNum) {
    (void)env;
    (void)obj;
    (void)cpuNum;
    return -1.0;
}
