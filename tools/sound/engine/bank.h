// MouseDroid sound engine: the objects of a SoundBank (bank version 154, Wwise 2024.1) as the
// engine uses them. Read from the player's .bnk files at run time (bank.cpp); the layout follows
// tools/sound/bank.py, the PC reader, which documents where it comes from.
#pragma once
#include <cstdint>
#include <memory>
#include <string>
#include <unordered_map>
#include <vector>

namespace mse {

// Property ids ("prop bundle"), version 154. The full list is in tools/sound/bank.py.
enum Prop : uint8_t {
    P_Volume = 0, P_Pitch = 1, P_LPF = 2, P_HPF = 3, P_BusVolume = 4, P_MakeUpGain = 5, P_Priority = 6,
    P_UserAuxSendVolume0 = 8, P_GameAuxSendVolume = 12,
    P_PriorityDistanceOffset = 57, P_BypassFX = 48, P_BypassAllFX = 49,
    P_OutputBusVolume = 13, P_PlaybackSpeed = 33, P_InitialDelay = 34, P_EnableAttenuation = 43,
    P_MaxNumInstances = 53, P_DelayTime = 58, P_TransitionTime = 59, P_Probability = 60,
    P_Loop = 74, P_AttenuationID = 75,
};

enum HircType : uint8_t {
    H_State = 1, H_Sound = 2, H_Action = 3, H_Event = 4, H_RanSeq = 5, H_Switch = 6, H_ActorMixer = 7,
    H_Bus = 8, H_Layer = 9, H_MusicSegment = 10, H_MusicTrack = 11, H_MusicSwitch = 12, H_MusicRanSeq = 13,
    H_Attenuation = 14, H_AuxBus = 18,
};

enum Curve : uint8_t { C_Log3, C_Sine, C_Log1, C_InvSCurve, C_Linear, C_SCurve, C_Exp1, C_SineRecip, C_Exp3, C_Constant };
enum Scaling : uint8_t { S_None = 0, S_dB = 2, S_Log = 3, S_dBToLin = 4 };

struct Point { float x, y; uint8_t curve; };
float eval_points(const std::vector<Point>& pts, float x);
float fade_shape(int curve, float t);      // 0..1 -> 0..1 along one of Wwise's curve shapes

struct PropVal { uint8_t id; union { float f; int32_t i; }; };
struct RangeVal { uint8_t id; float lo, hi; };

struct Rtpc {
    uint32_t id;          // game parameter (or MIDI/switch/state/modulator) id
    uint8_t type;         // 0 game parameter, 3 state, 4 modulator...
    uint8_t accum;        // 1 exclusive, 2 additive, 3 multiply, 5 maximum...
    uint32_t param;       // property id
    uint8_t scaling;
    std::vector<Point> pts;
};

struct StateProps { uint32_t state; std::vector<std::pair<uint16_t, float>> values; };
struct StateGroupUse { uint32_t group; std::vector<StateProps> states; };

struct Positioning {
    bool override_parent = false;
    bool three_d = false;           // listener-relative routing: 3D positioning
    uint8_t spatialization = 0;     // 0 none, 1 position, 2 position + orientation
    bool enable_attenuation = false;
    bool diffraction = false;       // Spatial Audio diffraction and transmission apply to it
};

struct Node {
    uint32_t id = 0;
    uint8_t type = 0;
    uint32_t parent = 0;
    uint32_t bus = 0;               // override output bus (0: the parent's)
    std::vector<PropVal> props;
    std::vector<RangeVal> ranges;
    Positioning pos;
    std::vector<StateGroupUse> states;
    std::vector<Rtpc> rtpcs;
    uint16_t max_instances = 0;     // playback limit, 0 none
    // Playback-limit flags: bit 0 kill newest (else oldest), 1 go virtual instead of being
    // killed, 2 the limit counts every game object (else per object; inferred from the order
    // of the older byte-per-flag layout and from its use: set on 62 of 82 limited sounds,
    // on almost no unlimited node), 3 ignore the parents' limits.
    uint8_t adv_flags = 0;
    uint8_t prio_flags = 0;         // bit 0 own priority (else the parent's), 1 priority lowered with distance
    // Aux sends: bit 0 own game-defined send setting (else the parent's), 1 use game-defined
    // sends (Spatial Audio room reverb; the order of the older byte-per-flag layout, and used so
    // on 7,448 objects), 2 own user sends, 3 has user sends (aux[]), 4 own reflections bus.
    uint8_t aux_flags = 0;
    uint32_t aux[4] = {};
    struct FxSlot { uint8_t slot; uint32_t id; bool bypass; };
    std::vector<FxSlot> fx;         // effect objects in its slots

    const PropVal* prop(uint8_t id) const { for (auto& p : props) if (p.id == id) return &p; return nullptr; }
    float propf(uint8_t id, float def = 0.f) const { auto p = prop(id); return p ? p->f : def; }
    int32_t propi(uint8_t id, int32_t def = 0) const { auto p = prop(id); return p ? p->i : def; }
    virtual ~Node() = default;
};

struct Source {
    uint32_t plugin = 0;            // codec: 0x00010001 PCM, 0x00020001 ADPCM, 0x00040001 Vorbis, 0x0013/14/15 Opus
    uint8_t stream = 0;             // 0 in bank, 1 prefetch + stream, 2 stream
    uint32_t id = 0;                // media id
    uint32_t mem_size = 0;
    bool language = false;
    std::vector<uint8_t> params;    // a source plug-in's settings (Silence, Sine, Tone Generator)
};

struct Sound : Node { Source src; };

struct RanSeq : Node {
    uint16_t loop = 1;              // 0: loop for ever
    float transition_time = 0;      // seconds
    uint16_t avoid_repeat = 0;
    uint8_t transition_mode = 0;    // 0 disabled, 1/2 crossfade, 3 delay, 4 sample accurate, 5 trigger rate
    uint8_t random_mode = 0;        // 0 normal, 1 shuffle
    uint8_t mode = 0;               // 0 random, 1 sequence
    bool using_weight = false, reset_each_play = false, restart_backward = false, continuous = false, global = false;
    std::vector<uint32_t> children;
    std::vector<std::pair<uint32_t, int32_t>> playlist;    // (child, weight)
};

struct SwitchCntr : Node {
    bool continuous = false;        // re-evaluated while playing ("continuous validation")
    struct Param { uint32_t node; uint8_t flags; int32_t fade_out, fade_in; };   // flags: 1 first only, 2 continue to play
    std::vector<Param> params;
    uint8_t group_type = 0;         // 0 switch, 1 state
    uint32_t group = 0, def = 0;
    std::vector<uint32_t> children;
    std::vector<std::pair<uint32_t, std::vector<uint32_t>>> switches;
};

// A blend track of a layer (blend) container: RTPC curves on the children it holds, and per
// child a crossfade curve (gain 0..1) by the crossfade parameter.
struct BlendLayer {
    std::vector<Rtpc> rtpcs;
    uint32_t xfade_param = 0;
    std::vector<std::pair<uint32_t, std::vector<Point>>> assoc;    // (child, crossfade curve)
};
struct Container : Node { std::vector<uint32_t> children; std::vector<BlendLayer> layers; };   // layer (blend) container, actor-mixer

struct Bus : Node {                                               // parent = parent bus (0: master)
    // Ducking: while this bus plays, the target buses go down by vol dB (reached in fade_out ms,
    // back in fade_in ms after the recovery time)
    struct Duck { uint32_t bus; float vol; int32_t fade_out, fade_in; };
    std::vector<Duck> ducks;
    float max_duck = -96.f;         // the most this bus is ducked by all others together
    int32_t recovery = 0;
};

// LFO and time modulators (RTPC curves of type 4 read them).
struct Modulator {
    uint32_t id = 0; uint8_t type = 0;   // 19 LFO, 20 envelope, 22 time
    float depth = 100, freq = 1, phase = 0; int waveform = 0;
    float duration = 1, loops = 1, rate = 1, delay = 0;
};

// ---- interactive music (times in milliseconds unless said otherwise)
struct MusicFade { int32_t time = 0, offset = 0; uint8_t curve = C_Linear; };

struct MusicNode : Node {
    std::vector<uint32_t> children;
    double grid_period = 0, grid_offset = 0;
    float tempo = 120.f;
    uint8_t beats = 4, beat_value = 4;      // time signature
    double beat_ms() const { return tempo > 0 ? 60000.0 / tempo * 4.0 / (beat_value ? beat_value : 4) : 500.0; }
    double bar_ms() const { return beat_ms() * (beats ? beats : 4); }
};

struct Segment : MusicNode {
    double duration = 0, entry = 0, exit = 0;     // the entry and exit cues
    std::vector<double> user_markers;             // the other cues, in time order
};

// A clip: its source is placed at segment time play_at and is heard from play_at + begin_trim
// to play_at + src_duration + end_trim, repeating when the clip is longer than the source.
struct Clip { uint32_t sub = 0, source = 0; double play_at = 0, begin_trim = 0, end_trim = 0, src_duration = 0; };
struct ClipAuto { uint32_t clip = 0, type = 0; std::vector<Point> pts; };   // type 0 volume, 1 LPF, 2 HPF, 3 fade-in, 4 fade-out

struct Track : Node {
    std::vector<Source> sources;
    std::vector<Clip> clips;
    uint32_t subtracks = 1;
    std::vector<ClipAuto> autos;
    uint8_t track_type = 0;                       // 0 normal, 1 random, 2 sequence, 3 switch
    uint8_t sw_group_type = 0;                    // switch tracks: 0 switch, 1 state
    uint32_t sw_group = 0, sw_default = 0;
    std::vector<uint32_t> sw_assoc;               // switch value per sub-track
};

struct MusicRule {
    std::vector<uint32_t> src, dst;               // 0xffffffff: any
    MusicFade src_fade; uint32_t sync = 0; bool post_exit = true;
    MusicFade dst_fade; uint16_t entry_type = 0; bool pre_entry = true;
    bool has_trans = false; uint32_t trans_seg = 0; MusicFade trans_in, trans_out; bool trans_pre = false, trans_post = false;
};
// Sync types of a rule's source side.
enum MusicSync : uint32_t { MS_Immediate, MS_NextGrid, MS_NextBar, MS_NextBeat, MS_NextMarker, MS_NextUserMarker,
                            MS_EntryMarker, MS_ExitMarker, MS_ExitNever, MS_LastExitPosition };

struct TransNode : MusicNode { std::vector<MusicRule> rules; };

struct MusicSwitch : TransNode {
    bool continue_playback = false;
    std::vector<std::pair<uint32_t, uint8_t>> args;   // (group, 0 switch / 1 state), one per tree level
    struct TreeNode { uint32_t key, v; };
    std::vector<TreeNode> tree;                        // node 0 is the root; children are runs of the array
};

struct PlaylistItem {
    uint32_t segment = 0;                         // a leaf: the segment it plays; 0 for a group
    int32_t type = -1;                            // groups: 0 continuous sequence, 1 step sequence, 2 continuous random, 3 step random
    int16_t loop = 1;                             // 0: for ever
    uint32_t weight = 0;
    uint16_t avoid_repeat = 0;
    bool use_weight = false, shuffle = false;
    std::vector<PlaylistItem> children;
};

struct MusicRanSeq : TransNode { PlaylistItem root; };

struct Action {
    uint32_t id = 0;
    uint16_t type = 0;              // high byte: kind (1 stop, 4 play...), low byte: scope
    uint32_t target = 0;
    bool target_is_bus = false;
    int32_t delay_ms = 0, transition_ms = 0;
    float probability = 100.f;
    float delay_rnd_lo = 0, delay_rnd_hi = 0;
    uint8_t fade_curve = C_Linear;
    std::vector<std::pair<uint32_t, bool>> except;
    uint32_t group = 0, value_id = 0;     // set switch / set state: group and switch/state
    uint8_t value_meaning = 0;            // set game parameter / property: 0 default, 1 independent, 2 offset
                                          // seek: 1 relative to the duration (value 0..1), 0 milliseconds
    float value = 0, value_lo = 0, value_hi = 0;   // value and its random range
    uint8_t flags = 0;
};

struct Event { uint32_t id = 0; std::vector<uint32_t> actions; };

struct Attenuation {
    uint32_t id = 0;
    int8_t use[19] = {};            // curve index per curve type (0 volume dry, 3 LPF, 4 HPF, 5 spread), -1 none
    struct C { uint8_t scaling; std::vector<Point> pts; };
    std::vector<C> curves;
    bool cone = false;
    float cone_inside = 360, cone_outside = 360, cone_volume = 0, cone_lpf = 0;
    float max_distance() const;
};

struct GameParamDef { uint32_t id; float def; uint8_t builtin; };

// An effect object (FxShareSet / FxCustom): the plug-in and its parameter block.
struct Effect { uint32_t id = 0, plugin = 0; std::vector<uint8_t> params; };

// The project's obstruction, occlusion, diffraction and transmission curves (Init.bnk, ENVS):
// volume, LPF, HPF of each, by 0..100. Attenuation curve slots 7..18 holding -2 use these.
struct EnvCurve { bool on = false; uint8_t scaling = 0; std::vector<Point> pts; };

struct MediaRef { const uint8_t* data; uint32_t size; };

// One loaded bank: its file (mapped), its objects and its media.
struct Bank {
    uint32_t id = 0;
    std::string name, path;
    const uint8_t* file = nullptr;
    size_t file_size = 0;
    std::unordered_map<uint32_t, std::unique_ptr<Node>> nodes;      // sounds, containers, buses
    std::unordered_map<uint32_t, Action> actions;
    std::unordered_map<uint32_t, Event> events;
    std::unordered_map<uint32_t, Attenuation> attenuations;
    std::unordered_map<uint32_t, Effect> effects;
    std::unordered_map<uint32_t, Modulator> modulators;
    std::unordered_map<uint32_t, MediaRef> media;
    std::vector<GameParamDef> game_params;
    std::vector<EnvCurve> envs;                                     // 12 when the bank has them
    int skipped = 0, errors = 0;
    ~Bank();
};

// A whole file mapped read-only; the bytes live as long as the returned handle. Null if unreadable.
std::shared_ptr<void> map_file(const std::string& path, const uint8_t** data, size_t* size);

// Reads a bank file. Null (and a log line) when the file is missing or not version 154.
std::shared_ptr<Bank> load_bank_file(const std::string& path);
std::shared_ptr<Bank> parse_bank(const uint8_t* data, size_t size, const std::string& name);

}  // namespace mse
