// MouseDroid sound engine: the engine's state and its playback model.
//
// One mutex (Engine::mx) guards everything here. The game's threads take it in every entry
// point (api.cpp); the mixer thread takes it to work out each voice's parameters for the next
// block and again to retire finished voices, and decodes and mixes in between without it.
#pragma once
#include "bank.h"
#include "decoder.h"
#include "fx.h"
#include <atomic>
#include <deque>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <unordered_map>
#include <vector>

namespace mse {

struct V3 { float x, y, z; };
constexpr uint64_t kNoObject = ~0ull;

struct GameObj {
    uint64_t id = 0;
    std::string name;
    V3 pos{0, 0, 0}, front{0, 0, 1}, top{0, 1, 0};
    bool has_pos = false;
    std::vector<V3> multi;              // SetMultiplePositions: every position (pos is the first)
    uint64_t room = ~0ull;              // Spatial Audio room (all ones: outdoors, as the game sets it)
    float scaling = 1.f;
    std::vector<uint64_t> listeners;    // set by SetListeners; empty: the default listeners
    bool own_listeners = false;
    float out_gain = 1.f;               // SetGameObjectOutputBusVolume
    std::unordered_map<uint32_t, uint32_t> switches;
    std::unordered_map<uint32_t, float> rtpc;
};

struct Engine;
struct Playing;
struct AuxState;                        // fx.h
struct FxBusState;
struct AuxFx;

// Something that plays for a while and ends: a posted event, or a continuous container.
// `live` counts what still runs under it (voices, delayed starts, inner groups).
struct Group {
    Group* parent = nullptr;
    Playing* pl = nullptr;
    int live = 0;
    uint32_t node = 0;                  // the container (for stop matching), 0 for an event
    bool stopped = false;
    virtual ~Group() = default;
    virtual void on_empty(Engine& e) = 0;
    virtual void on_stop(Engine&) {}                 // stopped, by stop_where
    virtual uint64_t object() const { return 0; }    // its game object (stop matching)
};

struct Playing : Group {
    uint32_t id = 0, event = 0;
    uint64_t obj = 0;
    uint32_t flags = 0;
    void* cookie = nullptr;
    double t0 = 0;
    int voices_started = 0;
    std::vector<std::pair<uint32_t, std::string>> externals;   // external sources: cookie -> file
    void on_empty(Engine& e) override;
};

// A continuous random/sequence container: plays its items one after the other.
struct Seq : Group {
    const RanSeq* rs = nullptr;
    std::shared_ptr<Bank> bank;         // keeps rs alive when its bank is unloaded
    uint64_t obj = 0;
    int loops_left = 1;                 // 0: for ever
    int items_left = 0;                 // in this loop
    int transition_ms = 0, fade_ms = 0;
    void on_empty(Engine& e) override;
    bool advance(Engine& e);
    int xfade_ms = 0;                   // crossfade transitions: the next item fades in this long
    uint64_t object() const override { return obj; }
};

struct Timer {
    double t;
    Group* g;                           // holds a reference on it while pending
    uint64_t obj;
    uint32_t node;                      // what it will start (for stop matching), 0 if not a start
    std::function<void(Engine&)> fn;
    bool cancelled = false;
};

struct Fade { double t0 = 0, dur = 0; int curve = C_Linear; float from = 0, to = 1; };

// A value changed by an action (Set Volume, Mute...), moving to its new value over the action's
// transition time.
struct Ramp {
    float from = 0, to = 0; double t0 = 0, dur = 0; int curve = C_Linear;
    float at(double now) const
    {
        if (dur <= 0 || now >= t0 + dur) return to;
        return from + (to - from) * fade_shape(curve, (float)((now - t0) / dur));
    }
    void set(float v, double now, double d, int c) { from = at(now); to = v; t0 = now; dur = d; curve = c; }
};
// What actions changed on one object (sound, container or bus), for one game object or all.
struct Mods { Ramp vol, pitch, lpf, hpf, busvol; Ramp mute{1, 1}; };

struct Voice {
    uint32_t vid = 0;
    const Node* snd = nullptr;          // the sound (or music track) it plays
    std::shared_ptr<Bank> bank;         // keeps the sound's objects alive
    Group* g = nullptr;
    Playing* pl = nullptr;
    uint64_t obj = 0;
    uint32_t media_id = 0;
    // media
    const uint8_t* media = nullptr; size_t media_size = 0;
    std::shared_ptr<void> media_keep;
    const Bank* media_bank = nullptr;
    // settings fixed at the start
    float rnd_db = 0, rnd_cents = 0, rnd_lpf = 0;
    int loops = 1;                      // plays left; 0: for ever
    double start_at = 0;
    Fade fade;                          // current fade (in, or out when stopping)
    bool stopping = false, paused = false, muted = false;
    bool kill = false;                  // to be retired at the next block
    // parameters for the next block (worked out under the lock)
    float gl[8] = {}, gr[8] = {};       // per source channel to left / right
    float ratio = 1.f;                  // source frames per output frame
    float lpf_a = 1.f;                  // one-pole coefficient, 1 = open
    float hpf_a = 0.f;                  // one-pole high-pass coefficient, 0 = open
    bool virt = false;                  // inaudible: not decoded
    bool seek_req = false, seek_rel = false; double seek_val = 0;   // a seek asked for (Seek action, SeekOnEvent)
    // music clips
    bool music = false;                 // never made virtual (layers must stay in step)
    int64_t start_offset = 0;           // source frames to skip at the start (decoded and dropped at once)
    int64_t frames_left = -1;           // source frames still to play, -1 to the end
    std::vector<const ClipAuto*> autos; // the clip's automation (fades, volume, filters)
    double clip_t0 = 0;                 // engine time of the clip's start (automation time 0)
    float prio = 50.f;                  // priority, lowered with distance where the sound says so
    float dist = 0.f;                   // from the listener, last block (debug log)
    bool other_room = false;            // in another Spatial Audio room than the listener (debug log)
    std::vector<uint32_t> vlimits;      // limited objects above it whose losers go virtual
    bool limited = false;               // over such a limit this block: silent (virtual)
    // render state (mixer thread only)
    std::unique_ptr<Decoder> dec;
    bool failed = false, eos = false, done = false;
    int ch = 0, rate = 0;
    std::vector<float> chunk; int chunk_len = 0, chunk_pos = 0;
    float cur[8] = {}, nxt[8] = {};
    double t = 2.0;                     // interpolation position between cur and nxt
    float lpf_z[8] = {}, hpf_z[8] = {};
    float pgl[8] = {}, pgr[8] = {};     // gains of the previous block (ramped)
    // dry and aux sends: the voice is rendered once with gl/gr (pan and its own volume), then
    // goes to the output at dry and to each aux bus at its send gain (ramped from the last block)
    float dry = 1.f, pdry = 1.f;
    struct Send { AuxState* st; float gain, prev; };
    Send sends[6] = {}; int nsends = 0;
    FxBusState* dry_bus = nullptr;      // the first bus up its chain that runs effects (null: the output)
    std::vector<std::unique_ptr<AuxFx>> inserts;    // effects on its own objects, run on this voice
    bool inserts_made = false;
    uint32_t buses[8] = {}; int nbuses = 0;         // its output bus chain (ducking)
    bool r_seek = false, r_seek_rel = false; double r_seek_val = 0;  // seek handed to the mixer
    int64_t seek_skip = 0;              // frames still to decode and drop to reach the seek point
    bool primed = false;
    int64_t src_frames = 0;             // source frames consumed (position)
    int64_t loop_skip = 0;              // frames still to drop after a loop restart
    double virt_frames = 0;
    int64_t decoded_in_loop = 0;
};

struct RandState { std::deque<int> hist; std::vector<int> remaining; int seq = 0; };

// ---- interactive music (music.cpp)
struct MusicCtx;

// The voices of one play of a segment. Its time 0 is engine time t0.
struct SegPlay : Group {
    MusicCtx* ctx = nullptr;
    const Segment* seg = nullptr;
    std::shared_ptr<Bank> bank;         // keeps seg alive when its bank is unloaded
    double t0 = 0;
    void on_empty(Engine& e) override;
    uint64_t object() const override;
};

// One played music object (segment, playlist or switch container) on a game object: walks its
// playlists and switch tree, plays one segment after the other with each entry cue on the
// previous exit cue, and makes the transitions when a state or switch changes.
struct MusicCtx : Group {
    struct ItemState { int loops_done = 0, pos = 0, cur = -1, picked = 0, count = 0; std::deque<int> hist; };
    struct Level {
        const Node* node = nullptr;
        std::shared_ptr<Bank> bank;                            // keeps node alive when its bank is unloaded
        uint32_t child = 0;                                    // switch: the selected child
        bool done = false;                                     // segment: played
        std::map<const PlaylistItem*, ItemState> items;        // playlist: walking state
    };
    uint64_t obj = 0;
    std::vector<Level> stack;
    SegPlay* cur = nullptr;            // the segment whose exit cue comes next
    SegPlay* planned = nullptr;        // the one lined up to follow it
    uint32_t gen = 0;                  // bumped when the plan changes (stale timers ignore themselves)
    bool holding = true;               // its own reference, given up when nothing more will play
    int segments_planned = 0; double window_t = 0;   // runaway guard
    std::map<uint32_t, int> seq_tracks;                        // sequence tracks: next sub-track
    uint64_t object() const override { return obj; }
    void on_empty(Engine& e) override;
    void on_stop(Engine& e) override;
};

struct CallbackRec;                     // api.cpp

struct Engine {
    std::recursive_mutex mx;
    bool initialized = false;
    int out_rate = 48000;
    double now = 0;                     // engine time (seconds of audio rendered)

    std::vector<std::string> base_paths;
    std::string language = "English(US)";
    std::vector<std::shared_ptr<Bank>> banks;
    std::unordered_map<uint32_t, Node*> nodes;
    std::unordered_map<uint32_t, const Action*> actions;
    std::unordered_map<uint32_t, const Event*> events;
    std::unordered_map<uint32_t, const Attenuation*> attenuations;
    std::unordered_map<uint32_t, const Effect*> effects;
    std::unordered_map<uint32_t, const Modulator*> modulators;
    std::unordered_map<uint32_t, float> duck_db;   // per bus, this block (ducking by other buses)
    struct MediaHit { const Bank* bank; MediaRef ref; };
    std::unordered_map<uint32_t, MediaHit> media;
    std::unordered_map<uint32_t, GameParamDef> param_defs;

    std::unordered_map<uint64_t, GameObj> objs;
    std::vector<uint64_t> default_listeners;
    std::unordered_map<uint32_t, uint32_t> states;     // state group -> state
    std::unordered_map<uint32_t, float> rtpc_global;
    std::map<std::pair<uint32_t, uint64_t>, RandState> rand_state;
    std::map<std::pair<uint32_t, uint64_t>, Mods> mods;   // (object, game object or kNoObject)
    // Spatial Audio, simplified (mixer.cpp): rooms with their walls' transmission loss, and the
    // portals (doorways) between them.
    struct Room { float tl = 1.f; uint32_t reverb_bus = 0; float reverb_level = 1.f; };
    struct Portal { V3 pos{0, 0, 0}, front{0, 0, 1}, top{0, 1, 0}; float hw = 1, hh = 1, hd = 1; bool enabled = true; uint64_t a = 0, b = 0; };
    std::unordered_map<uint64_t, Room> rooms;
    std::unordered_map<uint64_t, Portal> portals;
    EnvCurve env[12];

    std::unordered_map<uint32_t, Playing*> playing;
    uint32_t next_playing = 1, next_voice = 1;
    std::vector<Voice*> voices;
    std::vector<Timer> timers;
    float master_gain = 1.f;
    bool debug = false;                 // <ext files>/sounddebug.txt: the loudest voices every 5 s in the log
    double debug_next = 0;
    std::atomic<bool> suspended{false};

    // ---- banks
    int load_bank(const std::string& name, uint32_t* out_id);   // AKRESULT
    int unload_bank(uint32_t id);
    void reindex();
    std::string find_file(const std::string& name) const;

    // ---- objects
    Node* node(uint32_t id) const { auto i = nodes.find(id); return i == nodes.end() ? nullptr : i->second; }
    GameObj& obj(uint64_t id);
    bool is_under(uint32_t node_id, uint32_t target) const;
    float rtpc_value(uint32_t id, uint64_t obj, bool* found = nullptr) const;
    uint32_t switch_of(uint64_t obj, uint32_t group) const;

    // ---- playback
    uint32_t post_event(uint32_t event, uint64_t obj, uint32_t flags, void* cookie, uint32_t forced_id = 0,
                        std::vector<std::pair<uint32_t, std::string>>* externals = nullptr);
    void run_action(const Action& a, Playing* pl, uint64_t obj, Group* g);
    void start_node(uint32_t id, Group* g, uint64_t obj, int fade_ms, int fade_curve, int depth = 0);
    void start_sound(const Sound* s, Group* g, uint64_t obj, int fade_ms, int fade_curve);
    // Playback limits at a start; false: do not start. Limits whose losers go virtual are
    // listed in *vlimits and applied every block instead (apply_virtual_limits).
    bool make_room(const Sound* s, Group* g, uint64_t obj, std::vector<uint32_t>* vlimits);
    void apply_virtual_limits();
    void set_mod(const Action& a, uint64_t obj);                // Set/Reset Volume, Pitch, LPF, HPF, Bus Volume, Mute
    void seek_where(const std::function<bool(const Voice&)>& match, bool relative, double value);
    int pick_child(const RanSeq& rs, uint64_t obj);
    void stop_where(const std::function<bool(const Voice&)>& voice_match,
                    const std::function<bool(const Group&, uint64_t)>& group_match,
                    int fade_ms, int curve);
    void stop_target(uint32_t target, uint64_t obj, const std::vector<std::pair<uint32_t, bool>>* except,
                     bool all, int fade_ms, int curve);
    void stop_playing(uint32_t playing_id, int fade_ms, int curve);
    void stop_all(uint64_t obj);
    void pause_where(uint32_t target, uint64_t obj, bool all, bool pause, uint32_t playing_id = 0, uint32_t event = 0);
    void add_timer(double delay_s, Group* g, uint64_t obj, uint32_t node, std::function<void(Engine&)> fn);
    std::set<Group*> live_groups;      // continuous containers and music, for stop matching
    std::shared_ptr<Bank> node_owner(uint32_t id) const;
    // A source's bytes: its loose file (Media/<id>.wem) when streamed, else the bank's copy.
    bool media_for(const Source& src, const uint8_t** data, size_t* size, std::shared_ptr<void>* keep, const Bank** mb);

    // ---- music (music.cpp)
    void start_music(const Node* n, Group* g, uint64_t obj, int fade_ms, int fade_curve);
    void music_changed();               // a state or switch changed: transitions
    void switches_changed();            // ... and continuous switch containers re-evaluate
    double node_seconds(uint32_t id);   // a sound's length (all its loops), -1 if unknown or for ever
    uint32_t music_next_segment(MusicCtx& m, size_t level);
    uint32_t music_select(const MusicSwitch& sw, uint64_t obj) const;
    SegPlay* music_play_segment(MusicCtx& m, uint32_t seg, double entry_at, bool pre_entry, double from_seg_ms,
                                const MusicFade* fade_in, double fade_at = -1);
    void music_plan_next(MusicCtx& m);
    void music_transition(MusicCtx& m, size_t level, uint32_t new_child);
    void music_end_segment(MusicCtx& m, SegPlay* sp, double at, const MusicFade& fade);
    void release(Group* g);
    void finish_playing(Playing* p);

    // ---- mixing (mixer.cpp)
    void update_voice(Voice& v);       // under the lock: parameters for the next block
    void mix(float* out, int frames);  // one block, stereo interleaved

    // ---- callbacks (api.cpp)
    void queue_end_of_event(const Playing& p);
    void queue_bank_callback(uint32_t bank, int result, void* cookie);
    void queue_duration(const Playing& p, uint32_t node, uint32_t media, float ms, bool streaming);
};

extern Engine g_engine;

// Output (output.cpp): AAudio, fed by a mixer thread.
bool output_start();
void output_stop();
void output_pause(bool pause);

// The engine's log file, beside the game's data (tracef writes to it).
void log_open(const std::string& dir);

}  // namespace mse
