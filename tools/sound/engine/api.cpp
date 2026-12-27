// MouseDroid sound engine: the entry points the game's Wwise C# layer calls (its SWIG
// "CSharp_*" P/Invoke names, as on Android; tools/wwise/pinvoke_map.py remaps the Windows ones).
// Argument kinds follow the game's own P/Invoke declarations. Every other entry point of that
// layer is a generated stub (gen_stubs.py) that answers zero, or success for calls whose effect
// is not modelled (spatial audio geometry, output devices).
#include "engine.h"
#include "util.h"
#include <algorithm>
#include <cstdlib>
#include <unistd.h>

#define API extern "C" __attribute__((visibility("default")))

using namespace mse;
typedef uint32_t u32;
typedef uint64_t u64;
typedef std::lock_guard<std::recursive_mutex> Lock;

static const int AK_Success = 1, AK_Fail = 2;

// ---------------------------------------------------------------- callbacks
// What the game's AkCallbackManager.PostCallbacks walks every frame: a linked list of headers
// (package = the cookie the game passed, i.e. its callback package's hash code), each followed
// by the callback's data. The field order is ours; the game reads it only through the
// accessors below.
struct EventInfo { void* cookie; u64 obj; u32 playing; u32 event; };
struct BankInfo { void* cookie; u64 obj; u32 bank; u32 pad; void* memory; int32_t result; };
// A duration callback's data starts with the event's (the game reads it through both).
struct DurationInfo { EventInfo ev; float duration, estimated; u32 node, media; u32 streaming; };
struct mse::CallbackRec {
    void* package;
    CallbackRec* next;
    u32 type, pad;
    union { EventInfo ev; BankInfo bank; DurationInfo dur; } d;
};
static std::mutex g_cb_mx;
static CallbackRec *g_cb_head, *g_cb_tail, *g_cb_locked;
static const u32 AK_EndOfEvent = 1, AK_Duration = 8, AK_Bank = 0x40000000;

static void cb_push(CallbackRec* r)
{
    std::lock_guard<std::mutex> l(g_cb_mx);
    r->next = nullptr;
    if (g_cb_tail) g_cb_tail->next = r; else g_cb_head = r;
    g_cb_tail = r;
}

void Engine::queue_end_of_event(const Playing& p)
{
    if (!p.cookie) return;
    auto* r = (CallbackRec*)calloc(1, sizeof(CallbackRec));
    r->package = p.cookie; r->type = AK_EndOfEvent;
    r->d.ev = EventInfo{p.cookie, p.obj, p.id, p.event};
    cb_push(r);
}

void Engine::queue_bank_callback(u32 bank, int result, void* cookie)
{
    if (!cookie) return;
    auto* r = (CallbackRec*)calloc(1, sizeof(CallbackRec));
    r->package = cookie; r->type = AK_Bank;
    r->d.bank.cookie = cookie; r->d.bank.obj = kNoObject; r->d.bank.bank = bank; r->d.bank.result = result;
    cb_push(r);
}

void Engine::queue_duration(const Playing& p, u32 node, u32 media, float ms, bool streaming)
{
    if (!p.cookie) return;
    auto* r = (CallbackRec*)calloc(1, sizeof(CallbackRec));
    r->package = p.cookie; r->type = AK_Duration;
    r->d.dur.ev = EventInfo{p.cookie, p.obj, p.id, p.event};
    r->d.dur.duration = r->d.dur.estimated = ms;
    r->d.dur.node = node; r->d.dur.media = media; r->d.dur.streaming = streaming;
    cb_push(r);
}

API float CSharp_AkDurationCallbackInfo_fDuration_get(DurationInfo* d) { return d ? d->duration : 0.f; }
API float CSharp_AkDurationCallbackInfo_fEstimatedDuration_get(DurationInfo* d) { return d ? d->estimated : 0.f; }
API u32 CSharp_AkDurationCallbackInfo_audioNodeID_get(DurationInfo* d) { return d ? d->node : 0; }
API u32 CSharp_AkDurationCallbackInfo_mediaID_get(DurationInfo* d) { return d ? d->media : 0; }
API u32 CSharp_AkDurationCallbackInfo_bStreaming_get(DurationInfo* d) { return d ? d->streaming : 0; }

API int CSharp_AkCallbackSerializer_Init() { return AK_Success; }
API void CSharp_AkCallbackSerializer_Term() {}
API void* CSharp_AkCallbackSerializer_Lock()
{
    std::lock_guard<std::mutex> l(g_cb_mx);
    g_cb_locked = g_cb_head;
    g_cb_head = g_cb_tail = nullptr;
    return g_cb_locked;
}
API void CSharp_AkCallbackSerializer_Unlock()
{
    CallbackRec* r;
    { std::lock_guard<std::mutex> l(g_cb_mx); r = g_cb_locked; g_cb_locked = nullptr; }
    while (r) { CallbackRec* n = r->next; free(r); r = n; }
}
API void* CSharp_AkSerializedCallbackHeader_pPackage_get(CallbackRec* r) { return r ? r->package : nullptr; }
API void* CSharp_AkSerializedCallbackHeader_pNext_get(CallbackRec* r) { return r ? r->next : nullptr; }
API u32 CSharp_AkSerializedCallbackHeader_eType_get(CallbackRec* r) { return r ? r->type : 0; }
API void* CSharp_AkSerializedCallbackHeader_GetData(CallbackRec* r) { return r ? &r->d : nullptr; }
API void* CSharp_AkCallbackInfo_pCookie_get(EventInfo* e) { return e ? e->cookie : nullptr; }
API u64 CSharp_AkCallbackInfo_gameObjID_get(EventInfo* e) { return e ? e->obj : 0; }
API u32 CSharp_AkEventCallbackInfo_playingID_get(EventInfo* e) { return e ? e->playing : 0; }
API u32 CSharp_AkEventCallbackInfo_eventID_get(EventInfo* e) { return e ? e->event : 0; }
API u32 CSharp_AkBankCallbackInfo_bankID_get(BankInfo* b) { return b ? b->bank : 0; }
API void* CSharp_AkBankCallbackInfo_inMemoryBankPtr_get(BankInfo*) { return nullptr; }
API int CSharp_AkBankCallbackInfo_loadResult_get(BankInfo* b) { return b ? b->result : 0; }

// ---------------------------------------------------------------- init
static std::string ext_files_dir()
{
    char pkg[256] = "";
    FILE* c = fopen("/proc/self/cmdline", "r");
    if (c) { if (!fgets(pkg, sizeof pkg, c)) pkg[0] = 0; fclose(c); }
    char* colon = strchr(pkg, ':'); if (colon) *colon = 0;
    return std::string("/storage/emulated/0/Android/data/") + pkg + "/files";
}

API int CSharp_Init(void*)
{
    Lock l(g_engine.mx);
    log_open(ext_files_dir());
    g_engine.debug = access((ext_files_dir() + "/sounddebug.txt").c_str(), F_OK) == 0;
    if (!g_engine.initialized) {
        g_engine.initialized = true;
        tracef("MouseDroid sound engine: init");
        if (!output_start()) tracef("output: none yet (the game runs without sound until there is one)");
    }
    return AK_Success;
}
API void CSharp_Term()
{
    output_stop();
    Lock l(g_engine.mx);
    g_engine.initialized = false;
    tracef("term");
}
API int CSharp_IsInitialized() { return g_engine.initialized ? 1 : 0; }
API int CSharp_InitSpatialAudio(void*) { return AK_Success; }
API int CSharp_InitCommunication(void*) { return AK_Success; }
API int CSharp_SetAndroidActivity(void*, void*) { return AK_Success; }
API void CSharp_SetErrorLogger__SWIG_0(u32) {}
API void CSharp_SetErrorLogger__SWIG_1() {}
API int CSharp_RenderAudio__SWIG_0(u32) { return AK_Success; }
API int CSharp_RenderAudio__SWIG_1() { return AK_Success; }
API int CSharp_Suspend__SWIG_0(u32, u32) { output_pause(true); return AK_Success; }
API int CSharp_Suspend__SWIG_1(u32) { output_pause(true); return AK_Success; }
API int CSharp_Suspend__SWIG_2() { output_pause(true); return AK_Success; }
API int CSharp_WakeupFromSuspend__SWIG_0(u32) { output_pause(false); return AK_Success; }
API int CSharp_WakeupFromSuspend__SWIG_1() { output_pause(false); return AK_Success; }
API int CSharp_SetOutputVolume(u64, float v) { Lock l(g_engine.mx); g_engine.master_gain = v; return AK_Success; }
API u64 CSharp_GetOutputID__SWIG_0(u32 shareset, u32 device) { return ((u64)device << 32) | shareset; }
API u64 CSharp_GetOutputID__SWIG_1(const char* shareset, u32 device) { return ((u64)device << 32) | fnv1(shareset); }
API u32 CSharp_GetIDFromString(const char* s) { return fnv1(s); }
API u32 CSharp_GetIDFromString__SWIG_0(const char* s) { return fnv1(s); }

// ---------------------------------------------------------------- paths and banks
API int CSharp_AddBasePath(const char* p) { Lock l(g_engine.mx); if (p) g_engine.base_paths.push_back(p); tracef("base path %s", p ? p : "(null)"); return AK_Success; }
API int CSharp_SetBasePath(const char* p) { Lock l(g_engine.mx); g_engine.base_paths.clear(); if (p) g_engine.base_paths.push_back(p); return AK_Success; }
API int CSharp_SetCurrentLanguage(const char* s) { Lock l(g_engine.mx); if (s) g_engine.language = s; return AK_Success; }
API const char* CSharp_GetCurrentLanguage() { return g_engine.language.c_str(); }

static int load(const char* name, u32* out)
{
    Lock l(g_engine.mx);
    u32 id = 0;
    int r = g_engine.load_bank(name ? name : "", &id);
    if (out) *out = id;
    return r;
}
static int load_id(u32 id)
{
    char n[32]; snprintf(n, sizeof n, "%u", id);
    return load(n, nullptr);
}
static int load_async(const char* name, void* cookie, u32* out)
{
    u32 id = 0;
    int r = load(name, &id);
    if (out) *out = id;
    Lock l(g_engine.mx);
    g_engine.queue_bank_callback(id, r, cookie);
    return AK_Success;
}
API int CSharp_LoadBank__SWIG_0(const char* n, u32* out, u32) { return load(n, out); }
API int CSharp_LoadBank__SWIG_1(const char* n, u32* out) { return load(n, out); }
API int CSharp_LoadBank__SWIG_2(u32 id, u32) { return load_id(id); }
API int CSharp_LoadBank__SWIG_3(u32 id) { return load_id(id); }
API int CSharp_LoadBank__SWIG_4(const char* n, void*, void* cookie, u32* out, u32) { return load_async(n, cookie, out); }
API int CSharp_LoadBank__SWIG_5(const char* n, void*, void* cookie, u32* out) { return load_async(n, cookie, out); }
API int CSharp_LoadBank__SWIG_6(u32 id, void*, void* cookie, u32) { int r = load_id(id); Lock l(g_engine.mx); g_engine.queue_bank_callback(id, r, cookie); return AK_Success; }
API int CSharp_LoadBank__SWIG_7(u32 id, void*, void* cookie) { return CSharp_LoadBank__SWIG_6(id, nullptr, cookie, 0); }
static u32 bank_id_of(const char* n)
{
    std::string s = n ? n : "";
    if (s.size() > 4 && s.compare(s.size() - 4, 4, ".bnk") == 0) s.resize(s.size() - 4);
    return fnv1(s.c_str());
}
static int unload(u32 id, void* cookie)
{
    Lock l(g_engine.mx);
    int r = g_engine.unload_bank(id);
    if (cookie) g_engine.queue_bank_callback(id, r, cookie);
    return AK_Success;
}
API int CSharp_UnloadBank__SWIG_0(const char* n, void*, u32) { return unload(bank_id_of(n), nullptr); }
API int CSharp_UnloadBank__SWIG_1(const char* n, void*) { return unload(bank_id_of(n), nullptr); }
API int CSharp_UnloadBank__SWIG_2(u32 id, void*, u32) { return unload(id, nullptr); }
API int CSharp_UnloadBank__SWIG_3(u32 id, void*) { return unload(id, nullptr); }
API int CSharp_UnloadBank__SWIG_4(const char* n, void*, void*, void* cookie, u32) { return unload(bank_id_of(n), cookie); }
API int CSharp_UnloadBank__SWIG_5(const char* n, void*, void*, void* cookie) { return unload(bank_id_of(n), cookie); }
API int CSharp_UnloadBank__SWIG_6(u32 id, void*, void*, void* cookie, u32) { return unload(id, cookie); }
API int CSharp_UnloadBank__SWIG_7(u32 id, void*, void*, void* cookie) { return unload(id, cookie); }
API int CSharp_ClearBanks()
{
    Lock l(g_engine.mx);
    while (!g_engine.banks.empty()) g_engine.unload_bank(g_engine.banks.back()->id);
    return AK_Success;
}

// ---------------------------------------------------------------- game objects and listeners
API int CSharp_RegisterGameObjInternal(u64 id) { Lock l(g_engine.mx); g_engine.obj(id); return AK_Success; }
API int CSharp_RegisterGameObjInternal_WithName(u64 id, const char* name) { Lock l(g_engine.mx); g_engine.obj(id).name = name ? name : ""; return AK_Success; }
API int CSharp_UnregisterGameObjInternal(u64 id)
{
    Lock l(g_engine.mx);
    g_engine.stop_all(id);
    // keep the object while its voices fade; only its settings are dropped
    auto it = g_engine.objs.find(id);
    if (it != g_engine.objs.end()) { it->second.switches.clear(); it->second.rtpc.clear(); }
    return AK_Success;
}
API int CSharp_UnregisterAllGameObj() { Lock l(g_engine.mx); g_engine.stop_all(kNoObject); return AK_Success; }
API int CSharp_SetObjectPosition(u64 id, V3 pos, V3 front, V3 top)
{
    Lock l(g_engine.mx);
    GameObj& o = g_engine.obj(id);
    o.pos = pos; o.front = front; o.top = top; o.has_pos = true;
    o.multi.clear();
    return AK_Success;
}
// The game's position array (its own C# layout): per position the front and top vectors as
// floats, then the position as doubles; 48 bytes.
static int set_multi(u64 id, const uint8_t* buf, u32 n)
{
    Lock l(g_engine.mx);
    GameObj& o = g_engine.obj(id);
    o.multi.clear();
    for (u32 i = 0; buf && i < n && i < 256; i++) {
        const uint8_t* e = buf + 48 * (size_t)i;
        float f[6]; double p[3];
        memcpy(f, e, sizeof f); memcpy(p, e + 24, sizeof p);
        V3 pos{(float)p[0], (float)p[1], (float)p[2]};
        if (i == 0) { o.pos = pos; o.front = V3{f[0], f[1], f[2]}; o.top = V3{f[3], f[4], f[5]}; o.has_pos = true; }
        o.multi.push_back(pos);
    }
    return AK_Success;
}
API int CSharp_SetMultiplePositions__SWIG_0(u64 id, const uint8_t* b, uint16_t n, int, int) { return set_multi(id, b, n); }
API int CSharp_SetMultiplePositions__SWIG_1(u64 id, const uint8_t* b, uint16_t n, int) { return set_multi(id, b, n); }
API int CSharp_SetMultiplePositions__SWIG_2(u64 id, const uint8_t* b, uint16_t n) { return set_multi(id, b, n); }
API int CSharp_SetScalingFactor(u64 id, float f) { Lock l(g_engine.mx); g_engine.obj(id).scaling = f; return AK_Success; }
API int CSharp_AddDefaultListener(u64 id)
{
    Lock l(g_engine.mx);
    auto& v = g_engine.default_listeners;
    v.erase(std::remove(v.begin(), v.end(), id), v.end());
    v.push_back(id);
    return AK_Success;
}
API int CSharp_RemoveDefaultListener(u64 id)
{
    Lock l(g_engine.mx);
    auto& v = g_engine.default_listeners;
    v.erase(std::remove(v.begin(), v.end(), id), v.end());
    return AK_Success;
}
API int CSharp_SetDefaultListeners(const u64* ids, u32 n)
{
    Lock l(g_engine.mx);
    g_engine.default_listeners.assign(ids, ids + (ids ? n : 0));
    return AK_Success;
}
API int CSharp_SetListeners(u64 em, const u64* ids, u32 n)
{
    Lock l(g_engine.mx);
    GameObj& o = g_engine.obj(em);
    o.listeners.assign(ids, ids + (ids ? n : 0));
    o.own_listeners = true;
    return AK_Success;
}
API int CSharp_AddListener(u64 em, u64 li)
{
    Lock l(g_engine.mx);
    GameObj& o = g_engine.obj(em);
    o.own_listeners = true;
    if (std::find(o.listeners.begin(), o.listeners.end(), li) == o.listeners.end()) o.listeners.push_back(li);
    return AK_Success;
}
API int CSharp_RemoveListener(u64 em, u64 li)
{
    Lock l(g_engine.mx);
    GameObj& o = g_engine.obj(em);
    o.listeners.erase(std::remove(o.listeners.begin(), o.listeners.end(), li), o.listeners.end());
    return AK_Success;
}
// ---------------------------------------------------------------- Spatial Audio rooms and portals
// The game builds these settings objects through accessors (layouts ours, in a zeroed block, so
// the generated stubs for the other accessors stay harmless).
struct RoomParams { float tl; uint32_t reverb_bus; float reverb_level; };
struct Xform { V3 pos, front, top; };
struct Extent { float hw, hh, hd; };
API void* CSharp_new_AkRoomParams() { auto* p = (RoomParams*)calloc(1, 4096); p->tl = 1.f; p->reverb_level = 1.f; return p; }
API void CSharp_AkRoomParams_ReverbAuxBus_set(RoomParams* p, u32 v) { if (p) p->reverb_bus = v; }
API u32 CSharp_AkRoomParams_ReverbAuxBus_get(RoomParams* p) { return p ? p->reverb_bus : 0; }
API void CSharp_AkRoomParams_ReverbLevel_set(RoomParams* p, float v) { if (p) p->reverb_level = v; }
API float CSharp_AkRoomParams_ReverbLevel_get(RoomParams* p) { return p ? p->reverb_level : 0.f; }
API void CSharp_AkRoomParams_TransmissionLoss_set(RoomParams* p, float v) { if (p) p->tl = v; }
API float CSharp_AkRoomParams_TransmissionLoss_get(RoomParams* p) { return p ? p->tl : 0.f; }
API void* CSharp_new_AkTransform() { auto* x = (Xform*)calloc(1, 4096); x->front = V3{0, 0, 1}; x->top = V3{0, 1, 0}; return x; }
API void CSharp_AkTransform_Set__SWIG_0(Xform* x, V3 pos, V3 front, V3 top) { if (x) { x->pos = pos; x->front = front; x->top = top; } }
API void CSharp_AkTransform_Set__SWIG_1(Xform* x, float px, float py, float pz, float fx, float fy, float fz, float tx, float ty, float tz)
{ if (x) { x->pos = V3{px, py, pz}; x->front = V3{fx, fy, fz}; x->top = V3{tx, ty, tz}; } }
API void* CSharp_new_AkExtent__SWIG_0() { return calloc(1, 4096); }
API void* CSharp_new_AkExtent__SWIG_1(float hw, float hh, float hd) { auto* e = (Extent*)calloc(1, 4096); *e = Extent{hw, hh, hd}; return e; }

static int g_room_logged = 0;
API int CSharp_SetRoom(u64 id, RoomParams* p, u64, const char* name)
{
    Lock l(g_engine.mx);
    Engine::Room& r = g_engine.rooms[id];
    r.tl = p ? p->tl : 1.f; r.reverb_bus = p ? p->reverb_bus : 0; r.reverb_level = p ? p->reverb_level : 1.f;
    if (g_room_logged++ < 100) tracef("room %llu %s: transmission loss %.2f, reverb bus %u at %.2f", (unsigned long long)id, name ? name : "",
                                      r.tl, r.reverb_bus, r.reverb_level);
    return AK_Success;
}
API int CSharp_RemoveRoom(u64 id) { Lock l(g_engine.mx); g_engine.rooms.erase(id); return AK_Success; }
API int CSharp_SetRoomPortal(u64 id, u64 front_room, u64 back_room, const Xform* x, const Extent* e, u32 enabled, const char* name)
{
    Lock l(g_engine.mx);
    Engine::Portal& p = g_engine.portals[id];
    if (x) { p.pos = x->pos; p.front = x->front; p.top = x->top; }
    if (e) { p.hw = e->hw; p.hh = e->hh; p.hd = e->hd; }
    p.enabled = enabled & 0xff; p.a = front_room; p.b = back_room;
    if (g_room_logged++ < 100)
        tracef("portal %llu %s: rooms %llu / %llu, at (%.1f %.1f %.1f), half size %.1f x %.1f, %s", (unsigned long long)id, name ? name : "",
               (unsigned long long)front_room, (unsigned long long)back_room, p.pos.x, p.pos.y, p.pos.z, p.hw, p.hh, p.enabled ? "open" : "closed");
    return AK_Success;
}
API int CSharp_RemovePortal(u64 id) { Lock l(g_engine.mx); g_engine.portals.erase(id); return AK_Success; }
API int CSharp_SetGameObjectInRoom(u64 o, u64 room) { Lock l(g_engine.mx); g_engine.obj(o).room = room; return AK_Success; }

API int CSharp_SetGameObjectOutputBusVolume(u64 em, u64, float v) { Lock l(g_engine.mx); g_engine.obj(em).out_gain = v; return AK_Success; }

// ---------------------------------------------------------------- external sources
// The game fills these through the accessors below (the layout is ours) and hands an array of
// them to PostEvent; the array's stride is GetSizeOf. Used by the dialogue player.
struct ExtSrc { u32 cookie, codec; char* file; void* mem; u32 mem_size, file_id; };
static void ext_set_file(ExtSrc* e, const char* s)
{
    if (!e) return;
    free(e->file);
    e->file = s ? strdup(s) : nullptr;
}
static ExtSrc* ext_new() { return (ExtSrc*)calloc(1, sizeof(ExtSrc)); }
API int CSharp_AkExternalSourceInfo_GetSizeOf() { return (int)sizeof(ExtSrc); }
API void* CSharp_new_AkExternalSourceInfo__SWIG_0() { return ext_new(); }
API void* CSharp_new_AkExternalSourceInfo__SWIG_1(void* mem, u32 size, u32 cookie, u32 codec)
{ ExtSrc* e = ext_new(); e->mem = mem; e->mem_size = size; e->cookie = cookie; e->codec = codec; return e; }
API void* CSharp_new_AkExternalSourceInfo__SWIG_2(const char* file, u32 cookie, u32 codec)
{ ExtSrc* e = ext_new(); ext_set_file(e, file); e->cookie = cookie; e->codec = codec; return e; }
API void* CSharp_new_AkExternalSourceInfo__SWIG_3(u32 id, u32 cookie, u32 codec)
{ ExtSrc* e = ext_new(); e->file_id = id; e->cookie = cookie; e->codec = codec; return e; }
API void CSharp_delete_AkExternalSourceInfo(ExtSrc* e) { if (e) { free(e->file); free(e); } }
API void CSharp_AkExternalSourceInfo_Clear(ExtSrc* e) { if (e) memset(e, 0, sizeof *e); }   // on fresh, uninitialised memory
API void CSharp_AkExternalSourceInfo_Clone(ExtSrc* d, const ExtSrc* s)
{
    if (!d || !s) return;
    char* keep = d->file;
    *d = *s;
    d->file = nullptr;
    free(keep);
    ext_set_file(d, s->file);
}
API void CSharp_AkExternalSourceInfo_iExternalSrcCookie_set(ExtSrc* e, u32 v) { if (e) e->cookie = v; }
API u32 CSharp_AkExternalSourceInfo_iExternalSrcCookie_get(ExtSrc* e) { return e ? e->cookie : 0; }
API void CSharp_AkExternalSourceInfo_idCodec_set(ExtSrc* e, u32 v) { if (e) e->codec = v; }
API u32 CSharp_AkExternalSourceInfo_idCodec_get(ExtSrc* e) { return e ? e->codec : 0; }
API void CSharp_AkExternalSourceInfo_szFile_set(ExtSrc* e, const char* s) { ext_set_file(e, s); }
API const char* CSharp_AkExternalSourceInfo_szFile_get(ExtSrc* e) { return e ? e->file : nullptr; }
API void CSharp_AkExternalSourceInfo_pInMemory_set(ExtSrc* e, void* p) { if (e) e->mem = p; }
API void* CSharp_AkExternalSourceInfo_pInMemory_get(ExtSrc* e) { return e ? e->mem : nullptr; }
API void CSharp_AkExternalSourceInfo_uiMemorySize_set(ExtSrc* e, u32 v) { if (e) e->mem_size = v; }
API u32 CSharp_AkExternalSourceInfo_uiMemorySize_get(ExtSrc* e) { return e ? e->mem_size : 0; }
API void CSharp_AkExternalSourceInfo_idFile_set(ExtSrc* e, u32 v) { if (e) e->file_id = v; }
API u32 CSharp_AkExternalSourceInfo_idFile_get(ExtSrc* e) { return e ? e->file_id : 0; }

// ---------------------------------------------------------------- events
static u32 post(u32 ev, u64 obj, u32 flags, void* cookie, u32 forced = 0, u32 n_ext = 0, const void* ext = nullptr)
{
    std::vector<std::pair<u32, std::string>> externals;
    const ExtSrc* e = (const ExtSrc*)ext;
    for (u32 i = 0; e && i < n_ext && i < 64; i++) {
        if (e[i].file) externals.push_back({e[i].cookie, e[i].file});
        else if (e[i].file_id) externals.push_back({e[i].cookie, std::to_string(e[i].file_id) + ".wem"});
        // in-memory external sources (pInMemory) are not used by the game
    }
    Lock l(g_engine.mx);
    return g_engine.post_event(ev, obj, flags, cookie, forced, externals.empty() ? nullptr : &externals);
}
API u32 CSharp_PostEvent__SWIG_0(u32 ev, u64 obj, u32 flags, void*, void* cookie, u32 n, void* x, u32 pid) { return post(ev, obj, flags, cookie, pid, n, x); }
API u32 CSharp_PostEvent__SWIG_1(u32 ev, u64 obj, u32 flags, void*, void* cookie, u32 n, void* x) { return post(ev, obj, flags, cookie, 0, n, x); }
API u32 CSharp_PostEvent__SWIG_2(u32 ev, u64 obj, u32 flags, void*, void* cookie) { return post(ev, obj, flags, cookie); }
API u32 CSharp_PostEvent__SWIG_3(u32 ev, u64 obj) { return post(ev, obj, 0, nullptr); }
API u32 CSharp_PostEvent__SWIG_4(const char* ev, u64 obj, u32 flags, void*, void* cookie, u32 n, void* x, u32 pid) { return post(fnv1(ev), obj, flags, cookie, pid, n, x); }
API u32 CSharp_PostEvent__SWIG_5(const char* ev, u64 obj, u32 flags, void*, void* cookie, u32 n, void* x) { return post(fnv1(ev), obj, flags, cookie, 0, n, x); }
API u32 CSharp_PostEvent__SWIG_6(const char* ev, u64 obj, u32 flags, void*, void* cookie) { return post(fnv1(ev), obj, flags, cookie); }
API u32 CSharp_PostEvent__SWIG_7(const char* ev, u64 obj) { return post(fnv1(ev), obj, 0, nullptr); }
API int CSharp_PostTrigger__SWIG_0(u32, u64) { return AK_Success; }
API int CSharp_PostTrigger__SWIG_1(const char*, u64) { return AK_Success; }

// Stop / pause / resume what an event started.
static int action_on_event(u32 ev, u32 type, u64 obj, int ms, int curve, u32 pid)
{
    Lock l(g_engine.mx);
    Engine& e = g_engine;
    if (type == 0) {
        std::vector<u32> ids;
        for (auto& kv : e.playing)
            if (kv.second->event == ev && (obj == kNoObject || kv.second->obj == obj) && (!pid || kv.first == pid)) ids.push_back(kv.first);
        for (u32 id : ids) e.stop_playing(id, ms, curve);
    } else if (type == 1 || type == 2) {
        e.pause_where(0, obj, true, type == 1, pid, ev);
    }
    return AK_Success;
}
API int CSharp_ExecuteActionOnEvent__SWIG_0(u32 ev, u32 t, u64 o, u32 ms, u32 c, u32 pid) { return action_on_event(ev, t, o, ms, c, pid); }
API int CSharp_ExecuteActionOnEvent__SWIG_1(u32 ev, u32 t, u64 o, u32 ms, u32 c) { return action_on_event(ev, t, o, ms, c, 0); }
API int CSharp_ExecuteActionOnEvent__SWIG_2(u32 ev, u32 t, u64 o, u32 ms) { return action_on_event(ev, t, o, ms, C_Linear, 0); }
API int CSharp_ExecuteActionOnEvent__SWIG_3(u32 ev, u32 t, u64 o) { return action_on_event(ev, t, o, 0, C_Linear, 0); }
API int CSharp_ExecuteActionOnEvent__SWIG_4(u32 ev, u32 t) { return action_on_event(ev, t, kNoObject, 0, C_Linear, 0); }
API int CSharp_ExecuteActionOnEvent__SWIG_5(const char* ev, u32 t, u64 o, u32 ms, u32 c, u32 pid) { return action_on_event(fnv1(ev), t, o, ms, c, pid); }
API int CSharp_ExecuteActionOnEvent__SWIG_6(const char* ev, u32 t, u64 o, u32 ms, u32 c) { return action_on_event(fnv1(ev), t, o, ms, c, 0); }
API int CSharp_ExecuteActionOnEvent__SWIG_7(const char* ev, u32 t, u64 o, u32 ms) { return action_on_event(fnv1(ev), t, o, ms, C_Linear, 0); }
API int CSharp_ExecuteActionOnEvent__SWIG_8(const char* ev, u32 t, u64 o) { return action_on_event(fnv1(ev), t, o, 0, C_Linear, 0); }
API int CSharp_ExecuteActionOnEvent__SWIG_9(const char* ev, u32 t) { return action_on_event(fnv1(ev), t, kNoObject, 0, C_Linear, 0); }

// Seek what an event plays on a game object (cutscenes keep their audio in step with this).
static int seek_on_event(u32 ev, u64 obj, bool relative, double value, u32 pid)
{
    Lock l(g_engine.mx);
    g_engine.seek_where([&](const Voice& v) {
        return v.pl && v.pl->event == ev && (obj == kNoObject || v.obj == obj) && (!pid || v.pl->id == pid);
    }, relative, value);
    return AK_Success;
}
API int CSharp_SeekOnEvent__SWIG_0(u32 ev, u64 o, int32_t ms, u32, u32 pid) { return seek_on_event(ev, o, false, ms, pid); }
API int CSharp_SeekOnEvent__SWIG_1(u32 ev, u64 o, int32_t ms, u32) { return seek_on_event(ev, o, false, ms, 0); }
API int CSharp_SeekOnEvent__SWIG_2(u32 ev, u64 o, int32_t ms) { return seek_on_event(ev, o, false, ms, 0); }
API int CSharp_SeekOnEvent__SWIG_3(const char* ev, u64 o, int32_t ms, u32, u32 pid) { return seek_on_event(fnv1(ev), o, false, ms, pid); }
API int CSharp_SeekOnEvent__SWIG_4(const char* ev, u64 o, int32_t ms, u32) { return seek_on_event(fnv1(ev), o, false, ms, 0); }
API int CSharp_SeekOnEvent__SWIG_5(const char* ev, u64 o, int32_t ms) { return seek_on_event(fnv1(ev), o, false, ms, 0); }
API int CSharp_SeekOnEvent__SWIG_6(u32 ev, u64 o, float pct, u32, u32 pid) { return seek_on_event(ev, o, true, pct, pid); }
API int CSharp_SeekOnEvent__SWIG_7(u32 ev, u64 o, float pct, u32) { return seek_on_event(ev, o, true, pct, 0); }
API int CSharp_SeekOnEvent__SWIG_8(u32 ev, u64 o, float pct) { return seek_on_event(ev, o, true, pct, 0); }
API int CSharp_SeekOnEvent__SWIG_9(const char* ev, u64 o, float pct, u32, u32 pid) { return seek_on_event(fnv1(ev), o, true, pct, pid); }
API int CSharp_SeekOnEvent__SWIG_10(const char* ev, u64 o, float pct, u32) { return seek_on_event(fnv1(ev), o, true, pct, 0); }
API int CSharp_SeekOnEvent__SWIG_11(const char* ev, u64 o, float pct) { return seek_on_event(fnv1(ev), o, true, pct, 0); }

API void CSharp_StopAll__SWIG_0(u64 obj) { Lock l(g_engine.mx); g_engine.stop_all(obj); }
API void CSharp_StopAll__SWIG_1() { Lock l(g_engine.mx); g_engine.stop_all(kNoObject); }
API void CSharp_StopPlayingID__SWIG_0(u32 pid, u32 ms, u32 curve) { Lock l(g_engine.mx); g_engine.stop_playing(pid, (int)ms, (int)curve); }
API void CSharp_StopPlayingID__SWIG_1(u32 pid, u32 ms) { Lock l(g_engine.mx); g_engine.stop_playing(pid, (int)ms, C_Linear); }
API void CSharp_StopPlayingID__SWIG_2(u32 pid) { Lock l(g_engine.mx); g_engine.stop_playing(pid, 0, C_Linear); }

API int CSharp_GetPlayingIDsFromGameObject(u64 obj, u32* io_n, u32* out)
{
    Lock l(g_engine.mx);
    u32 cap = io_n ? *io_n : 0, n = 0, total = 0;
    for (auto& kv : g_engine.playing) {
        if (kv.second->obj != obj) continue;
        total++;
        if (out && n < cap) out[n++] = kv.first;
    }
    if (io_n) *io_n = cap ? n : total;
    return AK_Success;
}
API u32 CSharp_GetEventIDFromPlayingID(u32 pid) { Lock l(g_engine.mx); auto it = g_engine.playing.find(pid); return it == g_engine.playing.end() ? 0 : it->second->event; }
API u64 CSharp_GetGameObjectFromPlayingID(u32 pid) { Lock l(g_engine.mx); auto it = g_engine.playing.find(pid); return it == g_engine.playing.end() ? kNoObject : it->second->obj; }
API void CSharp_CancelEventCallback(u32 pid) { Lock l(g_engine.mx); auto it = g_engine.playing.find(pid); if (it != g_engine.playing.end()) it->second->flags = 0; }
API void CSharp_CancelEventCallbackCookie(void* c) { Lock l(g_engine.mx); for (auto& kv : g_engine.playing) if (kv.second->cookie == c) kv.second->flags = 0; }
API void CSharp_CancelEventCallbackGameObject(u64 o) { Lock l(g_engine.mx); for (auto& kv : g_engine.playing) if (kv.second->obj == o) kv.second->flags = 0; }
API int CSharp_GetSourcePlayPosition__SWIG_0(u32 pid, int32_t* ms, u32)
{
    Lock l(g_engine.mx);
    for (Voice* v : g_engine.voices)
        if (v->pl && v->pl->id == pid && v->rate > 0) { if (ms) *ms = (int32_t)(v->src_frames * 1000 / v->rate); return AK_Success; }
    return AK_Fail;
}
API int CSharp_GetSourcePlayPosition__SWIG_1(u32 pid, int32_t* ms) { return CSharp_GetSourcePlayPosition__SWIG_0(pid, ms, 1); }

// ---------------------------------------------------------------- states, switches, game parameters
API int CSharp_SetState__SWIG_0(u32 g, u32 s)
{
    Lock l(g_engine.mx);
    auto it = g_engine.states.find(g);
    if (it != g_engine.states.end() && it->second == s) return AK_Success;
    g_engine.states[g] = s;
    g_engine.music_changed();
    return AK_Success;
}
API int CSharp_SetState__SWIG_1(const char* g, const char* s) { return CSharp_SetState__SWIG_0(fnv1(g), fnv1(s)); }
API int CSharp_GetState__SWIG_0(u32 g, u32* out)
{
    Lock l(g_engine.mx);
    auto it = g_engine.states.find(g);
    if (out) *out = it == g_engine.states.end() ? 0 : it->second;
    return AK_Success;
}
API int CSharp_GetState__SWIG_1(const char* g, u32* out) { return CSharp_GetState__SWIG_0(fnv1(g), out); }
API int CSharp_SetSwitch__SWIG_0(u32 g, u32 s, u64 o)
{
    Lock l(g_engine.mx);
    auto& sw = g_engine.obj(o).switches;
    auto it = sw.find(g);
    if (it != sw.end() && it->second == s) return AK_Success;
    sw[g] = s;
    g_engine.music_changed();
    return AK_Success;
}
API int CSharp_SetSwitch__SWIG_1(const char* g, const char* s, u64 o) { return CSharp_SetSwitch__SWIG_0(fnv1(g), fnv1(s), o); }
API int CSharp_GetSwitch__SWIG_0(u32 g, u64 o, u32* out) { Lock l(g_engine.mx); if (out) *out = g_engine.switch_of(o, g); return AK_Success; }
API int CSharp_GetSwitch__SWIG_1(const char* g, u64 o, u32* out) { return CSharp_GetSwitch__SWIG_0(fnv1(g), o, out); }

static int set_rtpc(u32 id, float v, u64 o)
{
    Lock l(g_engine.mx);
    if (o == kNoObject) g_engine.rtpc_global[id] = v;
    else g_engine.obj(o).rtpc[id] = v;
    return AK_Success;
}
static int reset_rtpc(u32 id, u64 o)
{
    Lock l(g_engine.mx);
    if (o == kNoObject) g_engine.rtpc_global.erase(id);
    else g_engine.obj(o).rtpc.erase(id);
    return AK_Success;
}
static u64 obj_of(u32 pid)
{
    Lock l(g_engine.mx);
    auto it = g_engine.playing.find(pid);
    return it == g_engine.playing.end() ? kNoObject - 1 : it->second->obj;
}
API int CSharp_SetRTPCValue__SWIG_0(u32 id, float v, u64 o, u32, u32, u32) { return set_rtpc(id, v, o); }
API int CSharp_SetRTPCValue__SWIG_1(u32 id, float v, u64 o, u32, u32) { return set_rtpc(id, v, o); }
API int CSharp_SetRTPCValue__SWIG_2(u32 id, float v, u64 o, u32) { return set_rtpc(id, v, o); }
API int CSharp_SetRTPCValue__SWIG_3(u32 id, float v, u64 o) { return set_rtpc(id, v, o); }
API int CSharp_SetRTPCValue__SWIG_4(u32 id, float v) { return set_rtpc(id, v, kNoObject); }
API int CSharp_SetRTPCValue__SWIG_5(const char* n, float v, u64 o, u32, u32, u32) { return set_rtpc(fnv1(n), v, o); }
API int CSharp_SetRTPCValue__SWIG_6(const char* n, float v, u64 o, u32, u32) { return set_rtpc(fnv1(n), v, o); }
API int CSharp_SetRTPCValue__SWIG_7(const char* n, float v, u64 o, u32) { return set_rtpc(fnv1(n), v, o); }
API int CSharp_SetRTPCValue__SWIG_8(const char* n, float v, u64 o) { return set_rtpc(fnv1(n), v, o); }
API int CSharp_SetRTPCValue__SWIG_9(const char* n, float v) { return set_rtpc(fnv1(n), v, kNoObject); }
// By playing id: applied to the event's game object (all its sounds, not only that event's).
API int CSharp_SetRTPCValueByPlayingID__SWIG_0(u32 id, float v, u32 pid, u32, u32, u32) { return set_rtpc(id, v, obj_of(pid)); }
API int CSharp_SetRTPCValueByPlayingID__SWIG_1(u32 id, float v, u32 pid, u32, u32) { return set_rtpc(id, v, obj_of(pid)); }
API int CSharp_SetRTPCValueByPlayingID__SWIG_2(u32 id, float v, u32 pid, u32) { return set_rtpc(id, v, obj_of(pid)); }
API int CSharp_SetRTPCValueByPlayingID__SWIG_3(u32 id, float v, u32 pid) { return set_rtpc(id, v, obj_of(pid)); }
API int CSharp_SetRTPCValueByPlayingID__SWIG_4(const char* n, float v, u32 pid, u32, u32, u32) { return set_rtpc(fnv1(n), v, obj_of(pid)); }
API int CSharp_SetRTPCValueByPlayingID__SWIG_5(const char* n, float v, u32 pid, u32, u32) { return set_rtpc(fnv1(n), v, obj_of(pid)); }
API int CSharp_SetRTPCValueByPlayingID__SWIG_6(const char* n, float v, u32 pid, u32) { return set_rtpc(fnv1(n), v, obj_of(pid)); }
API int CSharp_SetRTPCValueByPlayingID__SWIG_7(const char* n, float v, u32 pid) { return set_rtpc(fnv1(n), v, obj_of(pid)); }
API int CSharp_ResetRTPCValue__SWIG_0(u32 id, u64 o, u32, u32, u32) { return reset_rtpc(id, o); }
API int CSharp_ResetRTPCValue__SWIG_1(u32 id, u64 o, u32, u32) { return reset_rtpc(id, o); }
API int CSharp_ResetRTPCValue__SWIG_2(u32 id, u64 o, u32) { return reset_rtpc(id, o); }
API int CSharp_ResetRTPCValue__SWIG_3(u32 id, u64 o) { return reset_rtpc(id, o); }
API int CSharp_ResetRTPCValue__SWIG_4(u32 id) { return reset_rtpc(id, kNoObject); }
API int CSharp_ResetRTPCValue__SWIG_5(const char* n, u64 o, u32, u32, u32) { return reset_rtpc(fnv1(n), o); }
API int CSharp_ResetRTPCValue__SWIG_6(const char* n, u64 o, u32, u32) { return reset_rtpc(fnv1(n), o); }
API int CSharp_ResetRTPCValue__SWIG_7(const char* n, u64 o, u32) { return reset_rtpc(fnv1(n), o); }
API int CSharp_ResetRTPCValue__SWIG_8(const char* n, u64 o) { return reset_rtpc(fnv1(n), o); }
API int CSharp_ResetRTPCValue__SWIG_9(const char* n) { return reset_rtpc(fnv1(n), kNoObject); }
API int CSharp_GetRTPCValue__SWIG_0(u32 id, u64 o, u32, float* out, int32_t* type)
{
    Lock l(g_engine.mx);
    float v = g_engine.rtpc_value(id, o);
    if (out) *out = v;
    if (type) *type = o == kNoObject ? 0 : 1;
    return AK_Success;
}
API int CSharp_GetRTPCValue__SWIG_1(const char* n, u64 o, u32 p, float* out, int32_t* type) { return CSharp_GetRTPCValue__SWIG_0(fnv1(n), o, p, out, type); }

// ---------------------------------------------------------------- settings objects
// The game builds Wwise's settings structures through new_/get/set accessors and hands them
// to Init. None of their values matter here, so every new_ gets a zeroed block of memory and
// the accessors are stubs (gen_stubs.py).
extern "C" __attribute__((visibility("hidden"))) void* mse_blob_new() { return calloc(1, 4096); }
extern "C" __attribute__((visibility("hidden"))) void mse_blob_free(void* p) { free(p); }
