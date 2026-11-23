// msetool: the sound engine without the game, for testing on the phone (adb shell).
//
//   msetool decode <in.wem> <out.wav>           one file -> 16-bit WAV, with figures
//   msetool decodeall <folder> [max]            every .wem in a folder (and its banks' media):
//                                               decodes each, reports failures and speed
//   msetool render <base> <seconds> <out.wav> <bank,bank,...> <event> [event...]
//                                               loads Init.bnk and the banks, posts the events
//                                               (names or ids) at t=0 on a game object 2 m in
//                                               front of the listener, renders offline
// An event can be given as name@seconds to post it later, name:x,y,z for a position, and
// name=file to give its external source (a dialogue line: Play_VO_NPC=VO/<cue>.wem). The
// callbacks the game would get (end of event, duration) are printed.
#include "engine.h"
#include "util.h"
#include <dirent.h>
#include <algorithm>
#include <cstdlib>
#include <vector>

using namespace mse;

// the engine's own entry points (api.cpp), as the game calls them
extern "C" {
void* CSharp_AkCallbackSerializer_Lock();
void CSharp_AkCallbackSerializer_Unlock();
void* CSharp_AkSerializedCallbackHeader_pNext_get(void*);
uint32_t CSharp_AkSerializedCallbackHeader_eType_get(void*);
void* CSharp_AkSerializedCallbackHeader_GetData(void*);
uint32_t CSharp_AkEventCallbackInfo_playingID_get(void*);
float CSharp_AkDurationCallbackInfo_fDuration_get(void*);
uint32_t CSharp_AkDurationCallbackInfo_audioNodeID_get(void*);
uint32_t CSharp_AkDurationCallbackInfo_mediaID_get(void*);
uint32_t CSharp_AkDurationCallbackInfo_bStreaming_get(void*);
}

static void write_wav(const char* path, const std::vector<float>& s, int ch, int rate)
{
    FILE* f = fopen(path, "wb");
    if (!f) { printf("cannot write %s\n", path); return; }
    uint32_t data = (uint32_t)(s.size() * 2), riff = 36 + data, fmt = 16, br = rate * ch * 2;
    uint16_t pcm = 1, c = (uint16_t)ch, align = (uint16_t)(ch * 2), bits = 16;
    fwrite("RIFF", 1, 4, f); fwrite(&riff, 4, 1, f); fwrite("WAVEfmt ", 1, 8, f); fwrite(&fmt, 4, 1, f);
    fwrite(&pcm, 2, 1, f); fwrite(&c, 2, 1, f); fwrite(&rate, 4, 1, f); fwrite(&br, 4, 1, f);
    fwrite(&align, 2, 1, f); fwrite(&bits, 2, 1, f); fwrite("data", 1, 4, f); fwrite(&data, 4, 1, f);
    for (float v : s) { int x = (int)lrintf(std::min(std::max(v, -1.f), 1.f) * 32767.f); int16_t y = (int16_t)x; fwrite(&y, 2, 1, f); }
    fclose(f);
}

static bool decode_one(const uint8_t* d, size_t n, std::vector<float>* all, int* ch, int* rate, std::string* why, int64_t* frames)
{
    auto dec = make_decoder(d, n, nullptr, why);
    if (!dec) return false;
    *ch = dec->channels; *rate = dec->rate;
    std::vector<float> buf(4096 * dec->channels);
    int64_t total = 0;
    for (;;) {
        int k = dec->decode(buf.data(), 4096);
        if (k <= 0) break;
        for (int i = 0; i < k * dec->channels; i++)
            if (!std::isfinite(buf[i])) { *why = "non-finite sample"; return false; }
        if (all) all->insert(all->end(), buf.begin(), buf.begin() + k * dec->channels);
        total += k;
    }
    *frames = total;
    if (dec->total >= 0 && total != dec->total) {
        char b[96]; snprintf(b, sizeof b, "decoded %lld frames, header says %lld", (long long)total, (long long)dec->total);
        *why = b;
        return false;
    }
    return true;
}

static int cmd_decode(const char* in, const char* out)
{
    const uint8_t* d; size_t n;
    auto keep = map_file(in, &d, &n);
    if (!keep) { printf("cannot read %s\n", in); return 1; }
    WemInfo w; parse_wem(d, n, w);
    std::vector<float> s; int ch = 0, rate = 0; std::string why; int64_t frames = 0;
    double t = now_s();
    bool ok = decode_one(d, n, &s, &ch, &rate, &why, &frames);
    double dt = now_s() - t;
    float peak = 0; double rms = 0;
    for (float v : s) { peak = std::max(peak, fabsf(v)); rms += (double)v * v; }
    rms = s.empty() ? 0 : sqrt(rms / s.size());
    printf("%s: format %#06x, %d ch, %d Hz, %lld frames (%.2f s), decoded in %.1f ms (%.0fx), peak %.3f, rms %.4f, loop %s %u-%u%s%s\n",
           in, w.format, ch, rate, (long long)frames, rate ? (double)frames / rate : 0, dt * 1000,
           dt > 0 && rate ? frames / (double)rate / dt : 0, peak, rms, w.loop ? "yes" : "no", w.loop_start, w.loop_end,
           ok ? "" : ", FAILED: ", ok ? "" : why.c_str());
    if (!s.empty()) write_wav(out, s, ch, rate);
    return ok ? 0 : 1;
}

static int cmd_decodeall(const char* dir, int max)
{
    DIR* dp = opendir(dir);
    if (!dp) { printf("cannot open %s\n", dir); return 1; }
    std::vector<std::string> files;
    while (dirent* e = readdir(dp)) files.push_back(e->d_name);
    closedir(dp);
    std::sort(files.begin(), files.end());
    int ok = 0, bad = 0, count = 0;
    double audio = 0, spent = 0;
    auto one = [&](const std::string& label, const uint8_t* d, size_t n) {
        int ch, rate; std::string why; int64_t frames = 0;
        WemInfo w;
        if (!parse_wem(d, n, w)) { bad++; printf("FAIL %s: not RIFF\n", label.c_str()); return; }
        double t = now_s();
        bool good = decode_one(d, n, nullptr, &ch, &rate, &why, &frames);
        spent += now_s() - t;
        if (good) { ok++; audio += rate ? (double)frames / rate : 0; }
        else { bad++; printf("FAIL %s (format %#06x, %d ch): %s\n", label.c_str(), w.format, w.channels, why.c_str()); }
    };
    for (auto& f : files) {
        if (max && count >= max) break;
        std::string p = std::string(dir) + "/" + f;
        if (f.size() > 4 && f.compare(f.size() - 4, 4, ".wem") == 0) {
            const uint8_t* d; size_t n;
            auto keep = map_file(p, &d, &n);
            if (keep) { one(f, d, n); count++; }
        } else if (f.size() > 4 && f.compare(f.size() - 4, 4, ".bnk") == 0) {
            auto b = load_bank_file(p);
            if (!b) continue;
            for (auto& kv : b->media) {
                if (max && count >= max) break;
                one(f + ":" + std::to_string(kv.first), kv.second.data, kv.second.size);
                count++;
            }
        }
    }
    printf("%d decoded, %d failed; %.1f s of audio in %.1f s (%.0fx real time)\n", ok, bad, audio, spent, spent > 0 ? audio / spent : 0);
    return bad ? 1 : 0;
}

static int cmd_render(int argc, char** argv)
{
    const char* base = argv[0];
    double secs = atof(argv[1]);
    const char* out = argv[2];
    std::string banks = argv[3];
    Engine& e = g_engine;
    log_open(".");
    e.out_rate = 48000;
    e.base_paths.push_back(base);
    uint32_t id;
    e.load_bank("Init.bnk", &id);
    for (size_t p = 0; p <= banks.size();) {
        size_t c = banks.find(',', p);
        if (c == std::string::npos) c = banks.size();
        if (c > p) e.load_bank(banks.substr(p, c - p), &id);
        p = c + 1;
    }
    const uint64_t L = 1, O = 2;
    GameObj& lo = e.obj(L); lo.has_pos = true;
    GameObj& eo = e.obj(O); eo.has_pos = true; eo.pos = V3{0, 0, 2};
    e.default_listeners.push_back(L);
    if (const char* rt = getenv("MSE_RTPC")) {         // name:value, a global game parameter
        std::string s = rt; size_t c = s.find(':');
        if (c != std::string::npos) e.rtpc_global[fnv1(s.substr(0, c).c_str())] = (float)atof(s.c_str() + c + 1);
    }
    if (const char* rb = getenv("MSE_ROOM_BUS")) {     // both in one room with this reverb bus
        Engine::Room& r = e.rooms[1];
        r.tl = 1.f; r.reverb_bus = (uint32_t)strtoul(rb, nullptr, 10); r.reverb_level = 1.f;
        lo.room = eo.room = 1;
    }
    struct Post { uint32_t ev; double at; bool moved; V3 pos; std::string name, ext; };
    std::vector<Post> posts;
    for (int i = 4; i < argc; i++) {
        std::string a = argv[i];
        Post p{0, 0, false, {0, 0, 2}, a, ""};
        size_t eq = a.find('=');
        if (eq != std::string::npos) { p.ext = a.substr(eq + 1); a = a.substr(0, eq); }
        size_t at = a.find('@'), colon = a.find(':');
        if (colon != std::string::npos) {
            p.moved = true;
            sscanf(a.c_str() + colon + 1, "%f,%f,%f", &p.pos.x, &p.pos.y, &p.pos.z);
            a = a.substr(0, colon);
        }
        if (at != std::string::npos && at < a.size()) { p.at = atof(a.c_str() + at + 1); a = a.substr(0, at); }
        p.ev = (a[0] >= '0' && a[0] <= '9') ? (uint32_t)strtoul(a.c_str(), nullptr, 10) : fnv1(a.c_str());
        p.name = a;
        posts.push_back(p);
    }
    std::vector<float> mixbuf;
    float block[1024];
    size_t next = 0;
    std::sort(posts.begin(), posts.end(), [](const Post& a, const Post& b) { return a.at < b.at; });
    for (int64_t f = 0; f < (int64_t)(secs * 48000); f += 512) {
        while (next < posts.size() && posts[next].at <= e.now) {
            std::lock_guard<std::recursive_mutex> l(e.mx);
            if (posts[next].moved) e.obj(O).pos = posts[next].pos;
            std::vector<std::pair<uint32_t, std::string>> ext;
            if (!posts[next].ext.empty()) ext.push_back({fnv1("External_Source"), posts[next].ext});
            uint32_t pid = e.post_event(posts[next].ev, O, 1 | 8, (void*)(uintptr_t)(next + 1), 0, ext.empty() ? nullptr : &ext);
            printf("%.2f s: post %s (%u) -> playing %u\n", e.now, posts[next].name.c_str(), posts[next].ev, pid);
            next++;
        }
        e.mix(block, 512);
        if (getenv("MSE_VOICES") && f % 48000 == 0) {          // each second: what every voice gets
            std::lock_guard<std::recursive_mutex> l(e.mx);
            for (Voice* v : e.voices)
                printf("%.2f s: voice %u media %u%s: starts %.3f, at frame %lld, gain L %.3f R %.3f, ratio %.4f, lpf_a %.3f, hpf_a %.4f, fade %.2f%s%s\n",
                       e.now, v->vid, v->media_id, v->music ? " (music)" : "", v->start_at, (long long)v->src_frames, v->gl[0], v->gr[0], v->ratio, v->lpf_a,
                       v->hpf_a, v->fade.to, v->virt ? ", virtual" : "", v->stopping ? ", stopping" : "");
        }
        // the callbacks the game would receive
        for (void* r = CSharp_AkCallbackSerializer_Lock(); r; r = CSharp_AkSerializedCallbackHeader_pNext_get(r)) {
            uint32_t t = CSharp_AkSerializedCallbackHeader_eType_get(r);
            void* d = CSharp_AkSerializedCallbackHeader_GetData(r);
            if (t == 8) printf("%.2f s: callback duration %.0f ms (sound %u, media %u, streaming %u)\n", e.now,
                               CSharp_AkDurationCallbackInfo_fDuration_get(d), CSharp_AkDurationCallbackInfo_audioNodeID_get(d),
                               CSharp_AkDurationCallbackInfo_mediaID_get(d), CSharp_AkDurationCallbackInfo_bStreaming_get(d));
            else printf("%.2f s: callback type %#x, playing %u\n", e.now, t, CSharp_AkEventCallbackInfo_playingID_get(d));
        }
        CSharp_AkCallbackSerializer_Unlock();
        mixbuf.insert(mixbuf.end(), block, block + 1024);
    }
    float peak = 0; double rms = 0;
    for (float v : mixbuf) { peak = std::max(peak, fabsf(v)); rms += (double)v * v; }
    printf("rendered %.1f s: peak %.3f, rms %.4f, %zu voices still playing, %zu events still playing\n", secs, peak,
           sqrt(rms / std::max<size_t>(1, mixbuf.size())), e.voices.size(), e.playing.size());
    write_wav(out, mixbuf, 2, 48000);
    return 0;
}

int main(int argc, char** argv)
{
    if (argc >= 4 && !strcmp(argv[1], "decode")) return cmd_decode(argv[2], argv[3]);
    if (argc >= 3 && !strcmp(argv[1], "decodeall")) return cmd_decodeall(argv[2], argc > 3 ? atoi(argv[3]) : 0);
    if (argc >= 7 && !strcmp(argv[1], "render")) return cmd_render(argc - 2, argv + 2);
    printf("usage: see the top of msetool.cpp\n");
    return 2;
}
