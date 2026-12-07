#ifndef KOMPILE_HARNESS_H
#define KOMPILE_HARNESS_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct __graal_isolate_t graal_isolate_t;
typedef struct __graal_isolatethread_t graal_isolatethread_t;
typedef struct __graal_create_isolate_params_t graal_create_isolate_params_t;

int kmh_abi_version(graal_isolatethread_t* thread);

/*
 * GraalVM CREATE_ISOLATE / ATTACH_THREAD builtins:
 * kmh_create_isolate takes no arguments and returns graal_isolatethread_t* directly.
 */
graal_isolatethread_t* kmh_create_isolate(void);
graal_isolatethread_t* kmh_attach_thread(graal_isolate_t* isolate);
int kmh_detach_thread(graal_isolatethread_t* thread);
int kmh_tear_down_isolate(graal_isolatethread_t* thread);

int kmh_init(
    graal_isolatethread_t* thread,
    const char* user_home,
    const char* work_dir,
    const char* ca_certs_pem);

int kmh_shutdown(graal_isolatethread_t* thread);

char* kmh_call(
    graal_isolatethread_t* thread,
    const char* method,
    const char* params_json);

char* kmh_chat_start(
    graal_isolatethread_t* thread,
    const char* params_json);

char* kmh_chat_poll(
    graal_isolatethread_t* thread,
    const char* turn_id,
    int64_t timeout_ms);

char* kmh_chat_tool_result(
    graal_isolatethread_t* thread,
    const char* turn_id,
    const char* call_id,
    const char* result_json,
    int is_error);

char* kmh_chat_cancel(
    graal_isolatethread_t* thread,
    const char* turn_id);

char* kmh_last_error(graal_isolatethread_t* thread);
void kmh_free(graal_isolatethread_t* thread, char* ptr);

#ifdef __cplusplus
}
#endif

#endif /* KOMPILE_HARNESS_H */
