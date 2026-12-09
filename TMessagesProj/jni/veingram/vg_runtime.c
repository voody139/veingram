#include "vg_runtime.h"

#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "quickjs/quickjs.h"

struct VgRuntime {
    JSRuntime *rt;
    JSContext *ctx;
    VgHostFn host;
    void *user;
    int64_t deadline_ns; /* 0: none */
    int timed_out;
    int dead;
    int busy;
};

static int64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static char *dup_text(const char *s, size_t n) {
    char *out = malloc(n + 1);
    if (out) {
        memcpy(out, s, n);
        out[n] = 0;
    }
    return out;
}

static int interrupt_handler(JSContext *ctx, void *opaque) {
    VgRuntime *v = opaque;
    (void) ctx;
    if (v->deadline_ns && now_ns() > v->deadline_ns) {
        v->timed_out = 1;
        return 1;
    }
    return 0;
}

static JSValue js_host(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
    VgRuntime *v = JS_GetContextOpaque(ctx);
    (void) this_val;
    if (argc < 1 || !v || !v->host) {
        return JS_ThrowTypeError(ctx, "__vg_host(method, text)");
    }
    size_t method_len = 0, args_len = 0;
    const char *method = JS_ToCStringLen(ctx, &method_len, argv[0]);
    if (!method) {
        return JS_EXCEPTION;
    }
    const char *args = "";
    if (argc > 1 && !JS_IsUndefined(argv[1])) {
        args = JS_ToCStringLen(ctx, &args_len, argv[1]);
        if (!args) {
            JS_FreeCString(ctx, method);
            return JS_EXCEPTION;
        }
    }
    if (method_len > 128 || args_len > VG_MAX_TEXT) {
        if (argc > 1 && !JS_IsUndefined(argv[1])) {
            JS_FreeCString(ctx, args);
        }
        JS_FreeCString(ctx, method);
        return JS_ThrowRangeError(ctx, "host call too large");
    }
    char *result = NULL, *error = NULL;
    size_t result_len = 0;
    int rc = v->host(v->user, method, args, args_len, &result, &result_len, &error);
    if (argc > 1 && !JS_IsUndefined(argv[1])) {
        JS_FreeCString(ctx, args);
    }
    JS_FreeCString(ctx, method);
    if (rc != 0) {
        /* a plain Error, which the script can catch: InternalError is reserved by the engine for uncatchable stops */
        JSValue exc = JS_ThrowPlainError(ctx, "%s", error ? error : "host error");
        free(error);
        free(result);
        return exc;
    }
    free(error);
    if (!result) {
        return JS_NewStringLen(ctx, "", 0);
    }
    if (result_len > VG_MAX_TEXT) {
        free(result);
        return JS_ThrowRangeError(ctx, "host answer too large");
    }
    JSValue out = JS_NewStringLen(ctx, result, result_len);
    free(result);
    return out;
}

VgRuntime *vg_create(size_t memory_limit, size_t stack_limit, VgHostFn host, void *user) {
    VgRuntime *v = calloc(1, sizeof(*v));
    if (!v) {
        return NULL;
    }
    v->host = host;
    v->user = user;
    v->rt = JS_NewRuntime();
    if (!v->rt) {
        free(v);
        return NULL;
    }
    if (memory_limit) {
        JS_SetMemoryLimit(v->rt, memory_limit);
    }
    if (stack_limit) {
        JS_SetMaxStackSize(v->rt, stack_limit);
    }
    JS_SetInterruptHandler(v->rt, interrupt_handler, v);

    /* Only what plugin code needs. No std/os module (quickjs-libc is not linked), no WeakRef/FinalizationRegistry,
     * no WebAssembly, no timers: the script can only compute and call __vg_host. */
    JSContext *ctx = JS_NewContextRaw(v->rt);
    if (!ctx || JS_AddIntrinsicBaseObjects(ctx) < 0 || JS_AddIntrinsicEval(ctx) < 0 || JS_AddIntrinsicDate(ctx) < 0
            || JS_AddIntrinsicJSON(ctx) < 0 || JS_AddIntrinsicMapSet(ctx) < 0 || JS_AddIntrinsicTypedArrays(ctx) < 0
            || JS_AddIntrinsicPromise(ctx) < 0 || JS_AddIntrinsicProxy(ctx) < 0) {
        if (ctx) {
            JS_FreeContext(ctx);
        }
        JS_FreeRuntime(v->rt);
        free(v);
        return NULL;
    }
    JS_AddIntrinsicRegExpCompiler(ctx);
    if (JS_AddIntrinsicRegExp(ctx) < 0) {
        JS_FreeContext(ctx);
        JS_FreeRuntime(v->rt);
        free(v);
        return NULL;
    }
    v->ctx = ctx;
    JS_SetContextOpaque(ctx, v);

    JSValue global = JS_GetGlobalObject(ctx);
    /* typed arrays bring SharedArrayBuffer and Atomics along; a plugin runs on one thread and needs neither */
    static const char *const removed[] = {"SharedArrayBuffer", "Atomics"};
    for (size_t i = 0; i < sizeof removed / sizeof *removed; i++) {
        JSAtom atom = JS_NewAtom(ctx, removed[i]);
        JS_DeleteProperty(ctx, global, atom, 0);
        JS_FreeAtom(ctx, atom);
    }
    JS_SetPropertyStr(ctx, global, "__vg_host", JS_NewCFunction(ctx, js_host, "__vg_host", 2));
    JS_FreeValue(ctx, global);
    return v;
}

/* Turns the pending exception into a status and a message, and marks the runtime dead when it cannot be trusted. */
static int take_exception(VgRuntime *v, char **message) {
    JSContext *ctx = v->ctx;
    JSValue exc = JS_GetException(ctx);
    int code = VG_EXCEPTION;
    char *text = NULL;

    if (v->timed_out) {
        v->dead = 1;
        code = VG_TIMEOUT;
        text = dup_text("timed out", 9);
    } else {
        size_t n = 0;
        const char *s = JS_ToCStringLen(ctx, &n, exc);
        if (s) {
            if (n > 4096) {
                n = 4096;
            }
            if (strstr(s, "out of memory")) {
                v->dead = 1;
                code = VG_OOM;
            }
            text = dup_text(s, n);
            JS_FreeCString(ctx, s);
        } else {
            JS_FreeValue(ctx, JS_GetException(ctx));
            text = dup_text("exception", 9);
        }
    }
    JS_FreeValue(ctx, exc);
    if (message) {
        *message = text;
    } else {
        free(text);
    }
    return code;
}

static int fail(char **message, const char *text, int code) {
    if (message) {
        *message = dup_text(text, strlen(text));
    }
    return code;
}

static int begin(VgRuntime *v, int timeout_ms, char **message) {
    if (!v) {
        return fail(message, "no runtime", VG_INVALID);
    }
    if (v->dead) {
        return fail(message, "the runtime was stopped", VG_DEAD);
    }
    if (v->busy) {
        return fail(message, "a call is already running", VG_REFUSED);
    }
    v->busy = 1;
    v->timed_out = 0;
    /* the engine measures stack use from the address it saw at creation; calls arrive from different threads */
    JS_UpdateStackTop(v->rt);
    v->deadline_ns = timeout_ms > 0 ? now_ns() + (int64_t) timeout_ms * 1000000LL : 0;
    return VG_OK;
}

static void end(VgRuntime *v) {
    v->deadline_ns = 0;
    v->busy = 0;
}

int vg_load(VgRuntime *v, const char *source, size_t length, const char *name, int timeout_ms, char **message) {
    if (message) {
        *message = NULL;
    }
    if (!source || length > VG_MAX_TEXT * 4) {
        return fail(message, "bad script", VG_INVALID);
    }
    int rc = begin(v, timeout_ms, message);
    if (rc != VG_OK) {
        return rc;
    }
    char *copy = dup_text(source, length); /* JS_Eval wants a NUL after the text */
    if (!copy) {
        end(v);
        return fail(message, "out of memory", VG_OOM);
    }
    JSValue val = JS_Eval(v->ctx, copy, length, name ? name : "plugin.js", JS_EVAL_TYPE_GLOBAL | JS_EVAL_FLAG_STRICT);
    free(copy);
    if (JS_IsException(val)) {
        rc = take_exception(v, message);
    } else {
        JS_FreeValue(v->ctx, val);
    }
    end(v);
    return rc;
}

int vg_call(VgRuntime *v, const char *function, const char *argument, size_t argument_length, int timeout_ms,
        char **result, size_t *result_length, char **message) {
    if (result) {
        *result = NULL;
    }
    if (result_length) {
        *result_length = 0;
    }
    if (message) {
        *message = NULL;
    }
    if (!function || !argument || argument_length > VG_MAX_TEXT) {
        return fail(message, "bad call", VG_INVALID);
    }
    int rc = begin(v, timeout_ms, message);
    if (rc != VG_OK) {
        return rc;
    }
    JSContext *ctx = v->ctx;
    JSValue global = JS_GetGlobalObject(ctx);
    JSValue fn = JS_GetPropertyStr(ctx, global, function);
    JS_FreeValue(ctx, global);
    if (JS_IsException(fn)) {
        rc = take_exception(v, message);
        end(v);
        return rc;
    }
    if (!JS_IsFunction(ctx, fn)) {
        JS_FreeValue(ctx, fn);
        end(v);
        return fail(message, "not a function", VG_EXCEPTION);
    }
    JSValue arg = JS_NewStringLen(ctx, argument, argument_length);
    JSValue val = JS_Call(ctx, fn, JS_UNDEFINED, 1, &arg);
    JS_FreeValue(ctx, arg);
    JS_FreeValue(ctx, fn);

    if (!JS_IsException(val)) {
        /* let the promise jobs the call started run, under the same deadline */
        for (;;) {
            JSContext *job_ctx;
            int jr = JS_ExecutePendingJob(v->rt, &job_ctx);
            if (jr == 0) {
                break;
            }
            if (jr < 0) {
                JS_FreeValue(ctx, val);
                val = JS_EXCEPTION;
                break;
            }
        }
    }
    if (!JS_IsException(val) && JS_IsObject(val)) {
        JSPromiseStateEnum st = JS_PromiseState(ctx, val);
        if (st == JS_PROMISE_FULFILLED) {
            JSValue settled = JS_PromiseResult(ctx, val);
            JS_FreeValue(ctx, val);
            val = settled;
        } else if (st == JS_PROMISE_REJECTED) {
            JSValue reason = JS_PromiseResult(ctx, val);
            JS_FreeValue(ctx, val);
            JS_Throw(ctx, reason);
            val = JS_EXCEPTION;
        } else if (st == JS_PROMISE_PENDING) {
            JS_FreeValue(ctx, val);
            end(v);
            return fail(message, "the promise did not settle during the call", VG_EXCEPTION);
        }
    }
    if (JS_IsException(val)) {
        rc = take_exception(v, message);
    } else if (JS_IsUndefined(val)) {
        /* no answer */
        JS_FreeValue(ctx, val);
    } else if (JS_IsString(val)) {
        size_t n = 0;
        const char *s = JS_ToCStringLen(ctx, &n, val);
        if (!s) {
            rc = take_exception(v, message);
        } else if (n > VG_MAX_TEXT) {
            rc = fail(message, "the answer is too large", VG_EXCEPTION);
        } else if (result) {
            *result = dup_text(s, n);
            if (result_length) {
                *result_length = n;
            }
        }
        if (s) {
            JS_FreeCString(ctx, s);
        }
        JS_FreeValue(ctx, val);
    } else {
        JS_FreeValue(ctx, val);
        rc = fail(message, "the function must return text", VG_EXCEPTION);
    }
    end(v);
    return rc;
}

size_t vg_memory_used(VgRuntime *v) {
    JSMemoryUsage usage;
    if (!v || !v->rt) {
        return 0;
    }
    JS_ComputeMemoryUsage(v->rt, &usage);
    return (size_t) usage.malloc_size;
}

int vg_is_dead(VgRuntime *v) {
    return v == NULL || v->dead;
}

void vg_free(void *pointer) {
    free(pointer);
}

void vg_destroy(VgRuntime *v) {
    if (!v) {
        return;
    }
    JS_FreeContext(v->ctx);
    JS_FreeRuntime(v->rt);
    free(v);
}
