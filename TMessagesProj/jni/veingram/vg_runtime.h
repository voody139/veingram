/* Veingram plugin runtime: one QuickJS engine per plugin, with a memory limit, a stack limit and a deadline per call.
 *
 * This code runs only in the isolated plugin process (VeingramPluginService): no files, no network, no accounts.
 * The script sees the language and one host function, __vg_host(method, argumentsText) -> text. Everything that
 * crosses the boundary is text, and everything the script hands back is treated as untrusted by the caller.
 *
 * Rules:
 * - One thread at a time per runtime. A call made from inside a host callback is refused (VG_REFUSED).
 * - After VG_TIMEOUT or VG_OOM the runtime is dead (VG_DEAD for every later call): the script's state cannot be
 *   trusted after it was cut off, so the owner destroys it and starts the plugin again.
 * - Strings returned through `message` and `result` belong to the caller: free them with vg_free. */
#ifndef VG_RUNTIME_H
#define VG_RUNTIME_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

enum {
    VG_OK = 0,
    VG_EXCEPTION = 1,
    VG_TIMEOUT = 2,
    VG_OOM = 3,
    VG_DEAD = 4,
    VG_REFUSED = 5,
    VG_INVALID = 6,
};

#define VG_MAX_TEXT (1024 * 1024)

typedef struct VgRuntime VgRuntime;

/* The host side of __vg_host. Return 0 and set *result (malloc'd, or NULL for no text) to answer; return non-zero and
 * set *error (malloc'd) to make the script's call throw. Runs on the calling thread, inside a call, under its deadline. */
typedef int (*VgHostFn)(void *user, const char *method, const char *args, size_t args_length,
        char **result, size_t *result_length, char **error);

/* memory_limit and stack_limit in bytes; NULL on failure. */
VgRuntime *vg_create(size_t memory_limit, size_t stack_limit, VgHostFn host, void *user);

/* Runs a script (a plugin's entry file) as strict global code. timeout_ms <= 0 means no deadline. */
int vg_load(VgRuntime *rt, const char *source, size_t length, const char *name, int timeout_ms, char **message);

/* Calls the global function `function` with one text argument and drains the promise jobs it started. The function
 * must return text, undefined, or a promise that settles to one of them before the call ends. */
int vg_call(VgRuntime *rt, const char *function, const char *argument, size_t argument_length, int timeout_ms,
        char **result, size_t *result_length, char **message);

size_t vg_memory_used(VgRuntime *rt);
int vg_is_dead(VgRuntime *rt);
void vg_free(void *pointer);
void vg_destroy(VgRuntime *rt);

#ifdef __cplusplus
}
#endif

#endif
