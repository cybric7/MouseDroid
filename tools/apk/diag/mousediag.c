// mousediag -- native backtraces of the game's own threads, on demand.
//
// Without root there is no debuggerd and no simpleperf for an app, so a hang
// is otherwise a black screen and two threads at 100%. Diag.dumpThreads()
// signals every thread of the process in turn; each one unwinds itself in the
// signal handler and logs its frames as module + offset under tag MouseDiag.
// Symbolise them on the PC against the unstripped libraries.
#include <jni.h>
#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <unwind.h>

#define TAG "MouseDiag"
#define MAX_FRAMES 40

struct frames { uintptr_t pc[MAX_FRAMES]; int n; };

static _Unwind_Reason_Code collect(struct _Unwind_Context* ctx, void* arg)
{
    struct frames* f = (struct frames*)arg;
    uintptr_t pc = _Unwind_GetIP(ctx);
    if (pc && f->n < MAX_FRAMES) f->pc[f->n++] = pc;
    return f->n < MAX_FRAMES ? _URC_NO_REASON : _URC_END_OF_STACK;
}

static void on_signal(int sig, siginfo_t* info, void* uc)
{
    (void)sig; (void)info; (void)uc;
    struct frames f; f.n = 0;
    _Unwind_Backtrace(collect, &f);
    char name[32] = "?";
    char path[64];
    snprintf(path, sizeof path, "/proc/self/task/%d/comm", (int)gettid());
    FILE* c = fopen(path, "r");
    if (c) { if (fgets(name, sizeof name, c)) name[strcspn(name, "\n")] = 0; fclose(c); }
    __android_log_print(ANDROID_LOG_INFO, TAG, "--- thread %d \"%s\" (%d frames)", (int)gettid(), name, f.n);
    for (int i = 0; i < f.n; i++)
    {
        Dl_info d;
        if (dladdr((void*)f.pc[i], &d) && d.dli_fname)
        {
            const char* mod = strrchr(d.dli_fname, '/');
            mod = mod ? mod + 1 : d.dli_fname;
            __android_log_print(ANDROID_LOG_INFO, TAG, "  #%02d %s+0x%lx %s", i, mod,
                (unsigned long)(f.pc[i] - (uintptr_t)d.dli_fbase), d.dli_sname ? d.dli_sname : "");
        }
        else
            __android_log_print(ANDROID_LOG_INFO, TAG, "  #%02d 0x%lx", i, (unsigned long)f.pc[i]);
    }
}

JNIEXPORT void JNICALL Java_dev_mousedroid_shell_Diag_dumpThreads(JNIEnv* env, jclass cls, jstring filter)
{
    (void)cls;
    const char* want = filter ? (*env)->GetStringUTFChars(env, filter, NULL) : NULL;
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_sigaction = on_signal;
    sa.sa_flags = SA_SIGINFO | SA_RESTART;
    sigaction(SIGUSR2, &sa, NULL);
    DIR* d = opendir("/proc/self/task");
    if (!d) return;
    struct dirent* e;
    pid_t self = gettid();
    while ((e = readdir(d)))
    {
        int tid = atoi(e->d_name);
        if (tid <= 0 || tid == self) continue;
        if (want && *want)
        {
            char path[64], name[32] = "";
            snprintf(path, sizeof path, "/proc/self/task/%d/comm", tid);
            FILE* c = fopen(path, "r");
            if (c) { if (fgets(name, sizeof name, c)) name[strcspn(name, "\n")] = 0; fclose(c); }
            if (!strstr(want, name) || !*name) continue;
        }
        syscall(SYS_tgkill, getpid(), tid, SIGUSR2);
        usleep(100000);
    }
    closedir(d);
    if (want) (*env)->ReleaseStringUTFChars(env, filter, want);
}
