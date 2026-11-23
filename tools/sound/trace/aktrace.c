// libaktrace.so: logs every sound call of the game and passes it on. See gen_trace.py.
//
// Output, in the app's external files folder:
//   soundtrace.txt         one line per call:  <ms> <thread> name(args) = result
//   soundtrace_counts.txt  calls per entry point, rewritten every few seconds
// A function called very often (positions, game parameters, the per-frame render call) is
// written in full for its first calls, then only the first few times per distinct pair of
// leading arguments (so every game object and every parameter id still shows up).
#include "aktrace.h"
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define TAG "aktrace"
#define EXPORT __attribute__((visibility("default")))
#define VERBOSE_CALLS 300      // every call of a function is written until it has been called this often
#define PER_KEY 3              // after that: this many per distinct (function, arg0, arg1)
#define KEYS (1 << 16)

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static FILE* g_out;
static char g_dir[PATH_MAX];
static void* g_real;
static uint32_t* g_calls;                 // per function
static uint64_t g_key[KEYS]; static uint8_t g_seen[KEYS];
static uint64_t g_t0, g_last_counts, g_last_flush, g_skipped;
static int g_sync;                       // soundtrace.sync exists: a line before every call too, flushed at once (to find a crash)

static uint64_t now_ms(void)
{
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static void write_counts(void)
{
    char path[PATH_MAX]; snprintf(path, sizeof path, "%s/soundtrace_counts.txt", g_dir);
    FILE* f = fopen(path, "w");
    if (!f) return;
    fprintf(f, "# calls per entry point after %llu ms (%llu lines not written to soundtrace.txt)\n",
            (unsigned long long)(now_ms() - g_t0), (unsigned long long)g_skipped);
    for (int i = 0; i < akt_count; i++)
        if (g_calls[i]) fprintf(f, "%u\t%s\t%s\n", g_calls[i], akt_fns[i].name, akt_real[i] ? "" : "(not in the real library)");
    fclose(f);
}

__attribute__((constructor)) static void akt_init(void)
{
    g_t0 = now_ms();
    g_calls = calloc(akt_count, sizeof *g_calls);
    // <external files> of this app: /storage/emulated/0/Android/data/<package>/files
    char pkg[256] = "";
    FILE* c = fopen("/proc/self/cmdline", "r");
    if (c) { if (!fgets(pkg, sizeof pkg, c)) pkg[0] = 0; fclose(c); }
    char* colon = strchr(pkg, ':'); if (colon) *colon = 0;
    snprintf(g_dir, sizeof g_dir, "/storage/emulated/0/Android/data/%s/files", pkg);
    char path[PATH_MAX]; snprintf(path, sizeof path, "%s/soundtrace.txt", g_dir);
    g_out = fopen(path, "w");
    if (g_out) setvbuf(g_out, NULL, _IOFBF, 1 << 16);
    snprintf(path, sizeof path, "%s/soundtrace.sync", g_dir);
    g_sync = access(path, F_OK) == 0;
    snprintf(path, sizeof path, "%s/soundtrace.txt", g_dir);

    // The real library: libAkReal.so in the folder this library was loaded from.
    Dl_info me; char real[PATH_MAX] = "", self[PATH_MAX] = "";
    if (dladdr(&akt_init, &me) && me.dli_fname && realpath(me.dli_fname, self))
    {
        char* slash = strrchr(self, '/'); if (slash) *slash = 0;
        snprintf(real, sizeof real, "%s/libAkReal.so", self);
        if (access(real, R_OK) == 0) g_real = dlopen(real, RTLD_NOW | RTLD_LOCAL);
    }
    int found = 0;
    for (int i = 0; i < akt_count; i++)
        if (g_real && (akt_real[i] = dlsym(g_real, akt_fns[i].name))) found++;
    __android_log_print(ANDROID_LOG_INFO, TAG, "trace to %s (%s); real library %s: %d of %d entry points%s%s",
                        path, g_out ? "open" : "CANNOT OPEN", real, found, akt_count,
                        g_real ? "" : " -- not loaded: ", g_real ? "" : (dlerror() ?: "no such file"));
    if (g_out)
        fprintf(g_out, "# aktrace: real library %s, %d of %d entry points\n", g_real ? real : "none (every call returns 0)", found, akt_count);
}

// The VM calls this in the library it loaded; the real one has its own.
EXPORT jint JNI_OnLoad(JavaVM* vm, void* reserved)
{
    jint (*real)(JavaVM*, void*) = g_real ? dlsym(g_real, "JNI_OnLoad") : NULL;
    jint v = real ? real(vm, reserved) : JNI_VERSION_1_6;
    __android_log_print(ANDROID_LOG_INFO, TAG, "JNI_OnLoad -> %#x%s", v, real ? "" : " (no real library)");
    return v;
}

static int readable(const void* p) { return (uintptr_t)p > 0x10000; }

static float as_float(uint64_t raw) { float f; uint32_t u = (uint32_t)raw; memcpy(&f, &u, 4); return f; }
static double as_double(uint64_t raw) { double d; memcpy(&d, &raw, 8); return d; }

static int format(char* buf, int cap, int idx, const struct akt_regs* r, int with_result)
{
    const struct akt_fn* f = &akt_fns[idx];
    int n = snprintf(buf, cap, "%s(", f->name), xi = 0, di = 0;
    for (const char* s = f->sig; *s && n < cap - 96; s++)
    {
        if (s != f->sig) buf[n++] = ',', buf[n++] = ' ';
        uint64_t x = xi < 8 ? r->x[xi] : 0;
        switch (*s)
        {
            case 'i': n += snprintf(buf + n, cap - n, "%u", (uint32_t)x); xi++; break;
            case 'q': n += snprintf(buf + n, cap - n, "%llu", (unsigned long long)x); xi++; break;
            case 'p': n += snprintf(buf + n, cap - n, x ? "@%llx" : "null", (unsigned long long)x); xi++; break;
            case 's':
                if (readable((void*)x)) n += snprintf(buf + n, cap - n, "\"%.200s\"", (const char*)x);
                else n += snprintf(buf + n, cap - n, "null");
                xi++; break;
            case 'o': case 'O': case 'F':
                if (!with_result || !readable((void*)x)) n += snprintf(buf + n, cap - n, x ? "out" : "null");
                else if (*s == 'o') n += snprintf(buf + n, cap - n, "out %u", *(uint32_t*)x);
                else if (*s == 'O') n += snprintf(buf + n, cap - n, "out %llu", (unsigned long long)*(uint64_t*)x);
                else n += snprintf(buf + n, cap - n, "out %g", *(float*)x);
                xi++; break;
            case 'f': n += snprintf(buf + n, cap - n, "%g", di < 8 ? as_float(r->d[di]) : 0); di++; break;
            case 'd': n += snprintf(buf + n, cap - n, "%g", di < 8 ? as_double(r->d[di]) : 0); di++; break;
            case 'V':
                if (di + 3 <= 8) n += snprintf(buf + n, cap - n, "(%g %g %g)", as_float(r->d[di]), as_float(r->d[di + 1]), as_float(r->d[di + 2]));
                di += 3; break;
            case 'W':
                if (di + 3 <= 8) n += snprintf(buf + n, cap - n, "(%g %g %g)", as_double(r->d[di]), as_double(r->d[di + 1]), as_double(r->d[di + 2]));
                di += 3; break;
        }
    }
    n += snprintf(buf + n, cap - n, ")");
    if (with_result)
        switch (f->ret)
        {
            case 'v': break;
            case 'i': n += snprintf(buf + n, cap - n, " = %u", (uint32_t)r->rx[0]); break;
            case 'q': n += snprintf(buf + n, cap - n, " = %llu", (unsigned long long)r->rx[0]); break;
            case 'f': n += snprintf(buf + n, cap - n, " = %g", as_float(r->rd[0])); break;
            case 'd': n += snprintf(buf + n, cap - n, " = %g", as_double(r->rd[0])); break;
            case 'V': n += snprintf(buf + n, cap - n, " = (%g %g %g)", as_float(r->rd[0]), as_float(r->rd[1]), as_float(r->rd[2])); break;
            default: n += snprintf(buf + n, cap - n, r->rx[0] ? " = @%llx" : " = null", (unsigned long long)r->rx[0]); break;
        }
    return n;
}

// Is this call written out? Called with the lock held.
static int wanted(int idx, const struct akt_regs* r)
{
    uint32_t calls = ++g_calls[idx];
    if (calls <= VERBOSE_CALLS) return 1;
    uint64_t k = ((uint64_t)idx * 0x9E3779B97F4A7C15ull) ^ (r->x[0] * 0xC2B2AE3D27D4EB4Full) ^ (r->x[1] * 0x165667B19E3779F9ull) ^ r->d[0];
    k |= 1;
    for (uint32_t h = (uint32_t)(k >> 40) & (KEYS - 1), probes = 0; probes < 64; h = (h + 1) & (KEYS - 1), probes++)
    {
        if (g_key[h] == k) { if (g_seen[h] >= PER_KEY) break; g_seen[h]++; return 1; }
        if (!g_key[h]) { g_key[h] = k; g_seen[h] = 1; return 1; }
    }
    g_skipped++;
    return 0;
}

static void emit(int idx, const struct akt_regs* r, int with_result)
{
    char line[1400];
    pthread_mutex_lock(&g_lock);
    uint64_t t = now_ms();
    // A call is counted once: on the way out, or on the way in when there is no way out.
    if (g_out && wanted(idx, r))
    {
        format(line, sizeof line, idx, r, with_result);
        fprintf(g_out, "%llu\t%d\t%s\n", (unsigned long long)(t - g_t0), gettid(), line);
    }
    if (g_sync || t - g_last_flush > 500) { if (g_out) fflush(g_out); g_last_flush = t; }
    if (t - g_last_counts > 5000) { write_counts(); g_last_counts = t; }
    pthread_mutex_unlock(&g_lock);
}

void* akt_enter(int idx, struct akt_regs* r)
{
    if (g_sync && g_out)
    {
        char line[1400];
        pthread_mutex_lock(&g_lock);
        format(line, sizeof line, idx, r, 0);
        fprintf(g_out, "%llu\t%d\t> %s\n", (unsigned long long)(now_ms() - g_t0), gettid(), line);
        fflush(g_out);
        pthread_mutex_unlock(&g_lock);
    }
    return akt_real[idx];
}
// Output capture for comparing with the built-in engine: when <ext files>/soundcapture.txt
// exists (it holds a number of seconds), Wwise's own output capture records its final mix to
// <ext files>/capture_wwise.wav from Init for that long.
static uint64_t g_cap_end;
static int g_cap_on;
static void capture_check(int idx)
{
    const char* name = akt_fns[idx].name;
    if (!g_cap_on && !g_cap_end && !strcmp(name, "CSharp_Init"))
    {
        char path[PATH_MAX]; snprintf(path, sizeof path, "%s/soundcapture.txt", g_dir);
        FILE* f = fopen(path, "r");
        if (!f) { g_cap_end = 1; return; }
        int secs = 0; if (fscanf(f, "%d", &secs) != 1 || secs <= 0) secs = 120;
        fclose(f);
        int (*start)(const char*) = g_real ? dlsym(g_real, "CSharp_StartOutputCapture") : NULL;
        snprintf(path, sizeof path, "capture_wwise.wav");     // a full path is not opened: Wwise resolves the name itself
        int r = start ? start(path) : -1;
        g_cap_on = 1; g_cap_end = now_ms() + (uint64_t)secs * 1000;
        __android_log_print(ANDROID_LOG_INFO, TAG, "output capture to %s for %d s: %d", path, secs, r);
    }
    else if (g_cap_on && now_ms() > g_cap_end)
    {
        int (*stop)(void) = dlsym(g_real, "CSharp_StopOutputCapture");
        int r = stop ? stop() : -1;
        g_cap_on = 0;
        __android_log_print(ANDROID_LOG_INFO, TAG, "output capture stopped: %d", r);
    }
}

void akt_leave(int idx, struct akt_regs* r) { emit(idx, r, 1); capture_check(idx); }
void* akt_enter_tail(int idx, struct akt_regs* r) { emit(idx, r, 0); return akt_real[idx]; }
