/* Host-side test of the plugin runtime: build and run with test/run.sh (needs gcc and the quickjs submodule). */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "../vg_runtime.h"

static int failures = 0;
static int checks = 0;

#define CHECK(cond, ...)                                                                                          \
    do {                                                                                                          \
        checks++;                                                                                                 \
        if (!(cond)) {                                                                                            \
            failures++;                                                                                           \
            printf("FAIL line %d: %s  ", __LINE__, #cond);                                                        \
            printf(__VA_ARGS__);                                                                                  \
            printf("\n");                                                                                         \
        }                                                                                                         \
    } while (0)

static double ms_since(struct timespec a) {
    struct timespec b;
    clock_gettime(CLOCK_MONOTONIC, &b);
    return (b.tv_sec - a.tv_sec) * 1000.0 + (b.tv_nsec - a.tv_nsec) / 1e6;
}

static char last_method[64];
static int host_calls = 0;
static VgRuntime *reentrant_target = NULL;
static int reentrant_rc = -1;

static int host(void *user, const char *method, const char *args, size_t n, char **result, size_t *result_length,
        char **error) {
    (void) user;
    host_calls++;
    snprintf(last_method, sizeof last_method, "%s", method);
    if (strcmp(method, "echo") == 0) {
        *result = malloc(n + 6);
        memcpy(*result, "echo:", 5);
        memcpy(*result + 5, args, n);
        (*result)[n + 5] = 0;
        *result_length = n + 5;
        return 0;
    }
    if (strcmp(method, "fail") == 0) {
        *error = strdup("denied by host");
        return 1;
    }
    if (strcmp(method, "reenter") == 0) {
        char *msg = NULL;
        reentrant_rc = vg_call(reentrant_target, "f", "x", 1, 100, NULL, NULL, &msg);
        vg_free(msg);
        *result = NULL;
        return 0;
    }
    *error = strdup("unknown method");
    return 1;
}

static VgRuntime *make(size_t mem, size_t stack) {
    VgRuntime *rt = vg_create(mem, stack, host, NULL);
    CHECK(rt != NULL, "create");
    return rt;
}

static int load(VgRuntime *rt, const char *src, int timeout, char **msg) {
    return vg_load(rt, src, strlen(src), "test.js", timeout, msg);
}

static int call(VgRuntime *rt, const char *fn, const char *arg, int timeout, char **res, char **msg) {
    return vg_call(rt, fn, arg, strlen(arg), timeout, res, NULL, msg);
}

static void test_basic(void) {
    VgRuntime *rt = make(16 << 20, 512 << 10);
    char *msg = NULL, *res = NULL;
    CHECK(load(rt, "function hello(s){ return 'hi ' + s; } function nothing(){}", 1000, &msg) == VG_OK, "%s", msg ? msg : "");
    CHECK(call(rt, "hello", "there", 1000, &res, &msg) == VG_OK && res && strcmp(res, "hi there") == 0, "got %s", res ? res : "null");
    vg_free(res);
    res = NULL;
    CHECK(call(rt, "nothing", "", 1000, &res, &msg) == VG_OK && res == NULL, "undefined gives no text");
    CHECK(call(rt, "missing", "", 1000, &res, &msg) == VG_EXCEPTION, "missing function");
    vg_free(msg);
    msg = NULL;
    CHECK(load(rt, "function bad(){ return 42; }", 1000, &msg) == VG_OK, "load");
    CHECK(call(rt, "bad", "", 1000, &res, &msg) == VG_EXCEPTION && strstr(msg, "text"), "non-text result refused");
    vg_free(msg);
    msg = NULL;
    CHECK(load(rt, "function (", 1000, &msg) == VG_EXCEPTION && msg, "syntax error is an exception");
    vg_free(msg);
    msg = NULL;
    CHECK(load(rt, "function thrower(){ throw new Error('boom'); }", 1000, &msg) == VG_OK, "load");
    CHECK(call(rt, "thrower", "", 1000, &res, &msg) == VG_EXCEPTION && strstr(msg, "boom"), "js error text");
    vg_free(msg);
    CHECK(!vg_is_dead(rt), "an ordinary exception does not kill the runtime");
    vg_destroy(rt);
}

static void test_promises(void) {
    VgRuntime *rt = make(16 << 20, 512 << 10);
    char *msg = NULL, *res = NULL;
    CHECK(load(rt, "async function a(s){ await null; return s + '!'; }"
                   "async function r(){ await null; throw new Error('late'); }"
                   "function p(){ return new Promise(function(){}); }", 1000, &msg) == VG_OK, "load");
    CHECK(call(rt, "a", "x", 1000, &res, &msg) == VG_OK && res && strcmp(res, "x!") == 0, "async result");
    vg_free(res);
    res = NULL;
    CHECK(call(rt, "r", "", 1000, &res, &msg) == VG_EXCEPTION && strstr(msg, "late"), "rejection");
    vg_free(msg);
    msg = NULL;
    CHECK(call(rt, "p", "", 1000, &res, &msg) == VG_EXCEPTION && strstr(msg, "settle"), "pending promise refused");
    vg_free(msg);
    vg_destroy(rt);
}

static void test_timeout(void) {
    VgRuntime *rt = make(16 << 20, 512 << 10);
    char *msg = NULL, *res = NULL;
    CHECK(load(rt, "function spin(){ while(true){} } function ok(){ return 'ok'; }", 1000, &msg) == VG_OK, "load");
    struct timespec t0;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    int rc = call(rt, "spin", "", 150, &res, &msg);
    double took = ms_since(t0);
    CHECK(rc == VG_TIMEOUT, "rc=%d", rc);
    CHECK(took < 1000, "stopped after %.0f ms", took);
    vg_free(msg);
    msg = NULL;
    CHECK(vg_is_dead(rt), "dead after a timeout");
    CHECK(call(rt, "ok", "", 1000, &res, &msg) == VG_DEAD, "later calls refused");
    vg_free(msg);
    vg_destroy(rt);

    /* a script that tries to swallow the interruption */
    rt = make(16 << 20, 512 << 10);
    msg = NULL;
    CHECK(load(rt, "function stubborn(){ for(;;){ try { while(true){} } catch(e) {} } }", 1000, &msg) == VG_OK, "load");
    clock_gettime(CLOCK_MONOTONIC, &t0);
    rc = call(rt, "stubborn", "", 150, &res, &msg);
    CHECK(rc == VG_TIMEOUT && ms_since(t0) < 1000, "try/catch cannot swallow the stop, rc=%d", rc);
    vg_free(msg);
    vg_destroy(rt);

    /* load itself is under the deadline */
    rt = make(16 << 20, 512 << 10);
    msg = NULL;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    rc = load(rt, "while(true){}", 150, &msg);
    CHECK(rc == VG_TIMEOUT && ms_since(t0) < 1000, "load deadline, rc=%d", rc);
    vg_free(msg);
    vg_destroy(rt);
}

static void test_regex_and_builtin_loops(void) {
    const char *scripts[] = {
        "function f(){ return /(a+)+b/.test('a'.repeat(40)) ? 'y' : 'n'; }",
        "function f(){ var a = new Array(1e6).fill(0); for(;;){ a.sort(function(x,y){ return 0; }); } }",
        "function f(){ var s = 'x'.repeat(1<<20); for(;;){ s.split('').join('').replace(/x/g, 'xx'); s = s.slice(0, 1<<20); } }",
    };
    for (int i = 0; i < 3; i++) {
        VgRuntime *rt = make(64 << 20, 512 << 10);
        char *msg = NULL, *res = NULL;
        CHECK(load(rt, scripts[i], 1000, &msg) == VG_OK, "load %d", i);
        struct timespec t0;
        clock_gettime(CLOCK_MONOTONIC, &t0);
        int rc = call(rt, "f", "", 200, &res, &msg);
        double took = ms_since(t0);
        CHECK(rc == VG_TIMEOUT || rc == VG_OOM, "script %d rc=%d after %.0f ms", i, rc, took);
        CHECK(took < 3000, "script %d stopped after %.0f ms", i, took);
        vg_free(msg);
        vg_destroy(rt);
    }
}

static void test_memory(void) {
    VgRuntime *rt = make(8 << 20, 512 << 10);
    char *msg = NULL, *res = NULL;
    CHECK(load(rt, "function bomb(){ var a=[]; for(;;){ a.push(new Array(1000).fill(1)); } }"
                   "function str(){ var s='x'; for(;;){ s = s + s; } }", 1000, &msg) == VG_OK, "load");
    int rc = call(rt, "bomb", "", 5000, &res, &msg);
    CHECK(rc == VG_OOM, "array bomb rc=%d %s", rc, msg ? msg : "");
    vg_free(msg);
    msg = NULL;
    CHECK(vg_is_dead(rt), "dead after out of memory");
    vg_destroy(rt);

    rt = make(8 << 20, 512 << 10);
    CHECK(load(rt, "function str(){ var s='x'; for(;;){ s = s + s; } }", 1000, &msg) == VG_OK, "load");
    rc = call(rt, "str", "", 5000, &res, &msg);
    CHECK(rc == VG_OOM || rc == VG_EXCEPTION, "string bomb rc=%d %s", rc, msg ? msg : "");
    vg_free(msg);
    vg_destroy(rt);
}

static void test_stack(void) {
    VgRuntime *rt = make(16 << 20, 256 << 10);
    char *msg = NULL, *res = NULL;
    CHECK(load(rt, "function deep(n){ return deep(n+1); }", 1000, &msg) == VG_OK, "load");
    int rc = call(rt, "deep", "0", 5000, &res, &msg);
    CHECK(rc == VG_EXCEPTION && msg && strstr(msg, "stack"), "stack overflow is an exception: rc=%d %s", rc, msg ? msg : "");
    vg_free(msg);
    CHECK(!vg_is_dead(rt), "stack overflow does not kill the runtime");
    vg_destroy(rt);
}

static void test_host(void) {
    VgRuntime *rt = make(16 << 20, 512 << 10);
    char *msg = NULL, *res = NULL;
    CHECK(load(rt, "function e(s){ return __vg_host('echo', s); }"
                   "function f(){ try { __vg_host('fail', ''); return 'no'; } catch (x) { return String(x); } }"
                   "function big(){ return __vg_host('echo', 'y'.repeat(2<<20)); }"
                   "function wrong(){ return __vg_host(); }", 1000, &msg) == VG_OK, "load");
    CHECK(call(rt, "e", "abc", 1000, &res, &msg) == VG_OK && strcmp(res, "echo:abc") == 0, "echo");
    CHECK(strcmp(last_method, "echo") == 0, "method passed");
    vg_free(res);
    res = NULL;
    CHECK(call(rt, "f", "", 1000, &res, &msg) == VG_OK && res && strstr(res, "denied by host"), "host error is catchable in js: %s %s", res ? res : "", msg ? msg : "");
    vg_free(msg);
    msg = NULL;
    vg_free(res);
    res = NULL;
    CHECK(call(rt, "big", "", 1000, &res, &msg) == VG_EXCEPTION, "oversized host call refused");
    vg_free(msg);
    msg = NULL;
    CHECK(call(rt, "wrong", "", 1000, &res, &msg) == VG_EXCEPTION, "bad host call refused");
    vg_free(msg);
    msg = NULL;
    vg_free(res);
    vg_destroy(rt);
}

static void test_reentrancy(void) {
    VgRuntime *rt = make(16 << 20, 512 << 10);
    char *msg = NULL, *res = NULL;
    reentrant_target = rt;
    CHECK(load(rt, "function f(){ return 'inner'; } function outer(){ __vg_host('reenter', ''); return 'done'; }", 1000, &msg) == VG_OK, "load");
    CHECK(call(rt, "outer", "", 1000, &res, &msg) == VG_OK && strcmp(res, "done") == 0, "outer call completes");
    CHECK(reentrant_rc == VG_REFUSED, "a call from inside a host callback is refused: %d", reentrant_rc);
    vg_free(res);
    vg_destroy(rt);
}

static void test_no_ambient_authority(void) {
    VgRuntime *rt = make(16 << 20, 512 << 10);
    char *msg = NULL, *res = NULL;
    const char *names[] = {"std", "os", "require", "process", "print", "console", "setTimeout", "setInterval", "fetch",
        "XMLHttpRequest", "WebAssembly", "WeakRef", "FinalizationRegistry", "SharedArrayBuffer", "Atomics", "module",
        "scriptArgs", "globalThis.std"};
    char script[4096] = "function probe(){ var r=[]; ";
    for (size_t i = 0; i < sizeof names / sizeof *names; i++) {
        strcat(script, "r.push(typeof ");
        strcat(script, names[i]);
        strcat(script, "); ");
    }
    strcat(script, "return r.join(','); }");
    CHECK(load(rt, script, 1000, &msg) == VG_OK, "load %s", msg ? msg : "");
    CHECK(call(rt, "probe", "", 1000, &res, &msg) == VG_OK && res, "probe");
    if (res) {
        char *p = res;
        int count = 0;
        char *tok = strtok(p, ",");
        while (tok) {
            if (strcmp(tok, "undefined") != 0) {
                printf("  exposed global #%d: %s\n", count, tok);
            }
            CHECK(strcmp(tok, "undefined") == 0, "global #%d is %s", count, tok);
            count++;
            tok = strtok(NULL, ",");
        }
        CHECK(count == (int) (sizeof names / sizeof *names), "probed %d", count);
    }
    vg_free(res);
    vg_destroy(rt);
}

static void test_isolation_between_runtimes(void) {
    VgRuntime *a = make(16 << 20, 512 << 10);
    VgRuntime *b = make(16 << 20, 512 << 10);
    char *msg = NULL, *res = NULL;
    CHECK(load(a, "var secret = 'A'; function get(){ return secret; }", 1000, &msg) == VG_OK, "load a");
    CHECK(load(b, "function get(){ return typeof secret; }", 1000, &msg) == VG_OK, "load b");
    CHECK(call(b, "get", "", 1000, &res, &msg) == VG_OK && strcmp(res, "undefined") == 0, "no shared globals");
    vg_free(res);
    vg_destroy(a);
    vg_destroy(b);
}

static void test_many_cycles(void) {
    /* create, run, kill by timeout, destroy: repeatedly, to let a leak or crash show up under ASan */
    for (int i = 0; i < 30; i++) {
        VgRuntime *rt = make(8 << 20, 256 << 10);
        char *msg = NULL, *res = NULL;
        load(rt, "function f(){ var a=[]; for(;;) a.push({x:a.length}); } function g(){ return 'g'; }", 1000, &msg);
        int rc = call(rt, "f", "", 30, &res, &msg);
        CHECK(rc == VG_TIMEOUT || rc == VG_OOM, "cycle %d rc=%d", i, rc);
        vg_free(msg);
        vg_destroy(rt);
    }
}

#include <pthread.h>

struct thread_job {
    VgRuntime *rt;
    int rc;
    char *res;
};

static void *thread_main(void *arg) {
    struct thread_job *j = arg;
    char *msg = NULL;
    j->rc = call(j->rt, "f", "t", 1000, &j->res, &msg);
    vg_free(msg);
    return NULL;
}

static void test_other_thread(void) {
    /* created on this thread, called from another: the stack check must follow the calling thread */
    VgRuntime *rt = make(16 << 20, 512 << 10);
    char *msg = NULL;
    CHECK(load(rt, "function f(s){ return s + '!'; }", 1000, &msg) == VG_OK, "load");
    struct thread_job job = {rt, -1, NULL};
    pthread_t t;
    pthread_create(&t, NULL, thread_main, &job);
    pthread_join(t, NULL);
    CHECK(job.rc == VG_OK && job.res && strcmp(job.res, "t!") == 0, "call from another thread: rc=%d", job.rc);
    vg_free(job.res);
    vg_destroy(rt);
}

int main(void) {
    test_other_thread();
    test_basic();
    test_promises();
    test_timeout();
    test_regex_and_builtin_loops();
    test_memory();
    test_stack();
    test_host();
    test_reentrancy();
    test_no_ambient_authority();
    test_isolation_between_runtimes();
    test_many_cycles();
    printf("%d checks, %d failures\n", checks, failures);
    return failures ? 1 : 0;
}
