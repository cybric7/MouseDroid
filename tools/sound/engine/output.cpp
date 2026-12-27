// MouseDroid sound engine: output through AAudio, a mixer thread, logging.
//
// The mixer thread renders blocks of 512 frames into a ring of eight (85 ms); AAudio's callback
// only copies out of the ring, so decoding never runs on the audio device's thread. The Fold's
// AAudio asks for 1920 frames per callback: a ring of four blocks (2048 frames) was nearly
// emptied by every callback and ran dry whenever the mixer was late.
#include "engine.h"
#include "util.h"
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <pthread.h>
#include <sys/resource.h>
#include <atomic>
#include <thread>
#include <time.h>
#include <unistd.h>

namespace mse {

// ---------------------------------------------------------------- logging
static FILE* g_log;
static std::mutex g_log_mx;
static double g_t0 = now_s();

double now_s()
{
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec + t.tv_nsec * 1e-9;
}

void logf(const char* fmt, ...)
{
    va_list ap; va_start(ap, fmt);
    __android_log_vprint(ANDROID_LOG_INFO, "mousesound", fmt, ap);
    va_end(ap);
}

void tracef(const char* fmt, ...)
{
    char buf[1024];
    va_list ap; va_start(ap, fmt);
    vsnprintf(buf, sizeof buf, fmt, ap);
    va_end(ap);
    __android_log_write(ANDROID_LOG_INFO, "mousesound", buf);
    std::lock_guard<std::mutex> l(g_log_mx);
    if (g_log) { fprintf(g_log, "%9.3f %s\n", now_s() - g_t0, buf); fflush(g_log); }
}

static std::string g_dir;

void log_open(const std::string& dir)
{
    std::lock_guard<std::mutex> l(g_log_mx);
    if (g_log) return;
    g_dir = dir;
    g_log = fopen((dir + "/mousesound_log.txt").c_str(), "w");
}

// ---------------------------------------------------------------- ring and mixer thread
static const int kBlock = 512, kRing = 8;
static float g_ring[kRing][kBlock * 2];
static std::atomic<int> g_write{0}, g_read{0};     // blocks
static int g_read_off = 0;                         // frames into the block being read
static std::atomic<bool> g_run{false};
static std::thread g_mixer;
static std::atomic<bool> g_paused{false};
static std::atomic<int64_t> g_short{0}, g_short_frames{0};   // callbacks the ring could not fill

// Output capture, for comparing with Wwise's: when <ext files>/soundcapture.txt exists (it holds
// a number of seconds), the final mix goes to <ext files>/capture_builtin.wav for that long,
// as 16-bit stereo. The header is brought up to date every second, so a killed game still
// leaves a readable file.
static FILE* g_cap;
static int64_t g_cap_frames, g_cap_limit;

static void cap_header()
{
    uint32_t data = (uint32_t)(g_cap_frames * 4), riff = 36 + data, fmt = 16, rate = 48000, br = rate * 4;
    uint16_t pcm = 1, ch = 2, align = 4, bits = 16;
    long pos = ftell(g_cap);
    fseek(g_cap, 0, SEEK_SET);
    fwrite("RIFF", 1, 4, g_cap); fwrite(&riff, 4, 1, g_cap); fwrite("WAVEfmt ", 1, 8, g_cap); fwrite(&fmt, 4, 1, g_cap);
    fwrite(&pcm, 2, 1, g_cap); fwrite(&ch, 2, 1, g_cap); fwrite(&rate, 4, 1, g_cap); fwrite(&br, 4, 1, g_cap);
    fwrite(&align, 2, 1, g_cap); fwrite(&bits, 2, 1, g_cap); fwrite("data", 1, 4, g_cap); fwrite(&data, 4, 1, g_cap);
    if (pos > 44) fseek(g_cap, pos, SEEK_SET);
    fflush(g_cap);
}

static void cap_open()
{
    FILE* f = fopen((g_dir + "/soundcapture.txt").c_str(), "r");
    if (!f) return;
    int secs = 0; if (fscanf(f, "%d", &secs) != 1 || secs <= 0) secs = 120;
    fclose(f);
    g_cap = fopen((g_dir + "/capture_builtin.wav").c_str(), "wb");
    if (!g_cap) return;
    g_cap_frames = 0; g_cap_limit = (int64_t)secs * 48000;
    cap_header();
    tracef("output: capturing %d s to capture_builtin.wav", secs);
}

static void cap_write(const float* b, int frames)
{
    int16_t s[kBlock * 2];
    for (int i = 0; i < frames * 2; i++) s[i] = (int16_t)lrintf(std::min(std::max(b[i], -1.f), 1.f) * 32767.f);
    fwrite(s, 4, frames, g_cap);
    g_cap_frames += frames;
    if (g_cap_frames % 48000 < frames) cap_header();
    if (g_cap_frames >= g_cap_limit) { cap_header(); fclose(g_cap); g_cap = nullptr; tracef("output: capture done"); }
}

// ---------------------------------------------------------------- the stream
// It belongs to the mixer thread; the other threads only leave notes for it (g_paused, g_broken).
// When its device goes away (a headset is unplugged) it is closed and another one opened, again
// and again until there is a device. In the background it is paused and none is opened.
static const double kRetry = 0.5;                  // seconds between two tries
static AAudioStream* g_stream;
static bool g_stream_paused = false;               // what the stream was last told
static double g_next_try = 0;
static bool g_no_device = false;                   // the last try failed (for the log: told once)
static std::atomic<AAudioStream*> g_broken{nullptr};   // the stream AAudio reported an error for

static bool open_stream();

static void close_stream()
{
    if (g_stream) AAudioStream_close(g_stream);
    g_stream = nullptr;
}

static void tend_stream()
{
    bool pause = g_paused;
    AAudioStream* broken = g_broken.exchange(nullptr);
    if (g_stream && broken == g_stream) close_stream();
    if (g_stream && pause != g_stream_paused) {
        aaudio_result_t r = pause ? AAudioStream_requestPause(g_stream) : AAudioStream_requestStart(g_stream);
        g_stream_paused = pause;
        if (!pause && r != AAUDIO_OK) close_stream();    // its device went away in the background
    }
    if (!g_stream && !pause && now_s() >= g_next_try) open_stream();
}

static void mixer_loop()
{
    pthread_setname_np(pthread_self(), "mousesound mix");
    int pr = setpriority(PRIO_PROCESS, 0, -16);            // Android's "audio" thread priority
    tracef("output: mixer thread priority %s (nice %d)", pr == 0 ? "raised" : "not raised", getpriority(PRIO_PROCESS, 0));
    int64_t reported = 0; double last = now_s();
    while (g_run) {
        tend_stream();
        if (now_s() - last > 10) {
            last = now_s();
            int64_t n = g_short;
            if (n != reported) {
                reported = n;
                tracef("output: %lld callbacks short so far (%lld frames of silence), AAudio xruns %d", (long long)n,
                       (long long)g_short_frames.load(), g_stream ? AAudioStream_getXRunCount(g_stream) : -1);
            }
        }
        if (g_paused || g_write - g_read >= kRing) { usleep(1000); continue; }
        int w = g_write % kRing;
        g_engine.mix(g_ring[w], kBlock);
        if (g_cap) cap_write(g_ring[w], kBlock);
        g_write++;
    }
}

static aaudio_data_callback_result_t data_cb(AAudioStream*, void*, void* audio, int32_t frames)
{
    float* out = (float*)audio;
    int done = 0;
    while (done < frames) {
        if (g_read >= g_write) {                         // underrun
            memset(out + done * 2, 0, sizeof(float) * 2 * (frames - done));
            if (!g_paused) { g_short++; g_short_frames += frames - done; }
            break;
        }
        int r = g_read % kRing;
        int n = std::min(frames - done, kBlock - g_read_off);
        memcpy(out + done * 2, g_ring[r] + g_read_off * 2, sizeof(float) * 2 * n);
        done += n; g_read_off += n;
        if (g_read_off == kBlock) { g_read_off = 0; g_read++; }
    }
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void error_cb(AAudioStream*, void*, aaudio_result_t err);

static bool open_stream()
{
    g_next_try = now_s() + kRetry;
    AAudioStreamBuilder* b = nullptr;
    if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return false;
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setSampleRate(b, 48000);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_NONE);
    AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_GAME);
    AAudioStreamBuilder_setContentType(b, AAUDIO_CONTENT_TYPE_SONIFICATION);
    AAudioStreamBuilder_setDataCallback(b, data_cb, nullptr);
    AAudioStreamBuilder_setErrorCallback(b, error_cb, nullptr);
    aaudio_result_t r = AAudioStreamBuilder_openStream(b, &g_stream);
    AAudioStreamBuilder_delete(b);
    if (r == AAUDIO_OK) r = AAudioStream_requestStart(g_stream);
    else g_stream = nullptr;
    if (r != AAUDIO_OK) {
        if (!g_no_device) tracef("output: cannot open a stream: %s, trying again", AAudio_convertResultToText(r));
        g_no_device = true;
        close_stream();
        return false;
    }
    g_no_device = false; g_stream_paused = false;
    g_engine.out_rate = AAudioStream_getSampleRate(g_stream);
    tracef("output: AAudio %d Hz, %d channels, burst %d frames", AAudioStream_getSampleRate(g_stream),
           AAudioStream_getChannelCount(g_stream), AAudioStream_getFramesPerBurst(g_stream));
    return true;
}

static void error_cb(AAudioStream* s, void*, aaudio_result_t err)
{
    // Called on an AAudio thread; the stream may not be closed from here.
    logf("AAudio: stream error %s, reopening", AAudio_convertResultToText(err));
    g_broken = s;
}

bool output_start()
{
    if (g_run) return true;
    g_broken = nullptr;
    bool ok = open_stream();                         // else the mixer thread tries again
    cap_open();
    g_run = true;
    g_mixer = std::thread(mixer_loop);
    return ok;
}

void output_stop()
{
    if (!g_run) return;
    g_run = false;
    if (g_mixer.joinable()) g_mixer.join();
    if (g_stream) AAudioStream_requestStop(g_stream);
    close_stream();
}

void output_pause(bool pause)
{
    if (g_paused == pause) return;
    g_paused = pause;
    tracef("output: %s", pause ? "suspended" : "resumed");
}

}  // namespace mse
