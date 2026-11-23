// MouseDroid sound engine: SoundBank reader. Own code; the field order is the one of
// tools/sound/bank.py (the PC reader and dump tool), checked there on all 294 of the game's banks.
#include "bank.h"
#include "util.h"
#include <algorithm>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

namespace mse {

// ---------------------------------------------------------------- curves
float fade_shape(int curve, float t)
{
    if (t <= 0.f) return 0.f;
    if (t >= 1.f) return 1.f;
    const float pi = 3.14159265f;
    switch (curve) {
    case C_Log3: { float u = 1.f - t; return 1.f - u * u * u; }
    case C_Sine: return sinf(t * pi * 0.5f);
    case C_Log1: return (3.f - t) * t * 0.5f;
    case C_InvSCurve: return t <= 0.5f ? 0.5f * sinf(pi * t) : 1.f - 0.5f * sinf(pi - pi * t);
    case C_SCurve: return 0.5f * (1.f - cosf(pi * t));
    case C_Exp1: return (t + 1.f) * t * 0.5f;
    case C_SineRecip: return 1.f - cosf(t * pi * 0.5f);
    case C_Exp3: return t * t * t;
    case C_Constant: return 0.f;
    default: return t;
    }
}

float eval_points(const std::vector<Point>& ps, float x)
{
    if (ps.empty()) return 0.f;
    if (ps.size() == 1 || x <= ps[0].x) return ps[0].y;
    for (size_t i = 0; i + 1 < ps.size(); i++) {
        const Point& a = ps[i];
        const Point& b = ps[i + 1];
        if (x < b.x) {
            if (a.curve == C_Constant || b.x <= a.x) return a.y;
            float t = (x - a.x) / (b.x - a.x);
            return a.y + (b.y - a.y) * fade_shape(a.curve, t);
        }
    }
    return ps.back().y;
}

float Attenuation::max_distance() const
{
    if (use[0] >= 0 && use[0] < (int)curves.size() && !curves[use[0]].pts.empty()) return curves[use[0]].pts.back().x;
    return 0.f;
}

Bank::~Bank()
{
    if (file) munmap((void*)file, file_size);
}

// ---------------------------------------------------------------- shared pieces
static void read_points(Rd& r, std::vector<Point>& out, uint32_t n)
{
    out.resize(n);
    for (auto& p : out) { p.x = r.f32(); p.y = r.f32(); p.curve = (uint8_t)r.u32(); }
}

static void read_props(Rd& r, std::vector<PropVal>& out)
{
    uint8_t n = r.u8();
    out.resize(n);
    for (auto& p : out) p.id = r.u8();
    for (auto& p : out) p.i = r.s32();
}

static void read_ranges(Rd& r, std::vector<RangeVal>* out)
{
    uint8_t n = r.u8();
    std::vector<RangeVal> tmp(n);
    for (auto& p : tmp) p.id = r.u8();
    for (auto& p : tmp) { p.lo = r.f32(); p.hi = r.f32(); }
    if (out) *out = std::move(tmp);
}

static void read_rtpcs(Rd& r, std::vector<Rtpc>* out)
{
    uint16_t n = r.u16();
    std::vector<Rtpc> tmp(n);
    for (auto& e : tmp) {
        e.id = r.u32(); e.type = r.u8(); e.accum = r.u8(); e.param = r.var();
        r.u32();                    // curve id
        e.scaling = r.u8();
        read_points(r, e.pts, r.u16());
    }
    if (out) *out = std::move(tmp);
}

static void read_states(Rd& r, std::vector<StateGroupUse>& out)
{
    uint32_t np = r.var();
    for (uint32_t i = 0; i < np && !r.bad; i++) { r.var(); r.u8(); r.u8(); }
    uint32_t ng = r.var();
    for (uint32_t g = 0; g < ng && !r.bad; g++) {
        StateGroupUse u;
        u.group = r.u32(); r.u8();  // sync type
        uint32_t ns = r.var();
        for (uint32_t s = 0; s < ns && !r.bad; s++) {
            StateProps sp;
            sp.state = r.u32();
            uint16_t n = r.u16();
            std::vector<uint16_t> ids(n);
            for (auto& id : ids) id = r.u16();
            for (auto id : ids) sp.values.push_back({id, r.f32()});
            u.states.push_back(std::move(sp));
        }
        out.push_back(std::move(u));
    }
}

static void read_fx(Rd& r, bool with_override, std::vector<Node::FxSlot>* out = nullptr)
{
    if (with_override) r.u8();
    uint8_t n = r.u8();
    if (!n) return;
    uint8_t all = r.u8();           // bypass all
    for (uint8_t i = 0; i < n && !r.bad; i++) {
        uint8_t slot = r.u8(); uint32_t id = r.u32(); uint8_t b = r.u8();
        if (out) out->push_back(Node::FxSlot{slot, id, (b & 1) || (all & 1)});
    }
}

static void read_metadata(Rd& r, bool with_override)
{
    if (with_override) r.u8();
    uint8_t n = r.u8();
    r.skip((size_t)n * 6);
}

static void read_positioning(Rd& r, Positioning& pos)
{
    uint8_t b = r.u8();
    pos.override_parent = b & 1;
    pos.three_d = (b >> 1) & 1;
    if (!(b & 1)) return;
    if ((b >> 1) & 1) {
        uint8_t b3 = r.u8();
        pos.spatialization = b3 & 3;
        pos.enable_attenuation = (b3 >> 3) & 1;
        pos.diffraction = (b3 >> 7) & 1;
        if ((b >> 5) & 3) {
            r.u8(); r.s32();
            uint32_t nv = r.u32(); r.skip((size_t)nv * 16);
            uint32_t np = r.u32(); r.skip((size_t)np * 8 + (size_t)np * 12);
        }
    }
}

static void read_aux(Rd& r, Node& n)
{
    n.aux_flags = r.u8();
    if ((n.aux_flags >> 3) & 1) for (auto& a : n.aux) a = r.u32();
    r.u32();                        // reflections aux bus
}

static void read_node_base(Rd& r, Node& n)
{
    read_fx(r, true, &n.fx);
    read_metadata(r, true);
    n.bus = r.u32();
    n.parent = r.u32();
    n.prio_flags = r.u8();
    read_props(r, n.props);
    read_ranges(r, &n.ranges);
    read_positioning(r, n.pos);
    read_aux(r, n);
    n.adv_flags = r.u8(); r.u8(); n.max_instances = r.u16(); r.u8(); r.u8();   // advanced settings
    read_states(r, n.states);
    read_rtpcs(r, &n.rtpcs);
}

static void read_children(Rd& r, std::vector<uint32_t>& out)
{
    uint32_t n = r.u32();
    if (n > r.left() / 4) { r.bad = true; return; }
    out.resize(n);
    for (auto& c : out) c = r.u32();
}

static void read_except(Rd& r, Action& a)
{
    uint32_t n = r.var();
    for (uint32_t i = 0; i < n && !r.bad; i++) { uint32_t id = r.u32(); a.except.push_back({id, r.u8() != 0}); }
}

// ---------------------------------------------------------------- music
static void read_source(Rd& r, Source& src)
{
    src.plugin = r.u32(); src.stream = r.u8(); src.id = r.u32(); r.u32();
    src.mem_size = r.u32();
    uint8_t b = r.u8(); src.language = b & 1;
    if ((src.plugin & 0xf) == 2) r.skip(r.u32());
}

static MusicFade read_fade(Rd& r)
{
    MusicFade f; f.time = r.s32(); f.curve = (uint8_t)r.u32(); f.offset = r.s32();
    return f;
}

// After the music flags byte and the node base: children, grid, tempo, meter, stingers.
static void read_music_node(Rd& r, MusicNode& n)
{
    read_children(r, n.children);
    n.grid_period = r.f64(); n.grid_offset = r.f64(); n.tempo = r.f32();
    n.beats = r.u8(); n.beat_value = r.u8(); r.u8();
    uint32_t ns = r.u32();
    r.skip((size_t)ns * 24);        // stingers: not played
}

static void read_rules(Rd& r, TransNode& n)
{
    uint32_t nr = r.u32();
    for (uint32_t i = 0; i < nr && !r.bad; i++) {
        MusicRule m;
        uint32_t c = r.u32(); for (uint32_t k = 0; k < c && !r.bad; k++) m.src.push_back(r.u32());
        c = r.u32(); for (uint32_t k = 0; k < c && !r.bad; k++) m.dst.push_back(r.u32());
        m.src_fade = read_fade(r); m.sync = r.u32(); r.u32(); m.post_exit = r.u8() != 0;
        m.dst_fade = read_fade(r); r.u32(); r.u32(); r.u16(); m.entry_type = r.u16(); m.pre_entry = r.u8() != 0; r.u8();
        m.has_trans = r.u8() != 0;
        if (m.has_trans) {
            m.trans_seg = r.u32(); m.trans_in = read_fade(r); m.trans_out = read_fade(r);
            m.trans_pre = r.u8() != 0; m.trans_post = r.u8() != 0;
        }
        n.rules.push_back(std::move(m));
    }
}

static void read_playlist(Rd& r, PlaylistItem& it, int depth)
{
    it.segment = r.u32(); r.u32();
    uint32_t nc = r.u32();
    it.type = r.s32(); it.loop = r.s16(); r.s16(); r.s16();
    it.weight = r.u32(); it.avoid_repeat = r.u16(); it.use_weight = r.u8() != 0; it.shuffle = r.u8() != 0;
    if (depth > 32 || nc > r.left() / 30) { r.bad = true; return; }
    it.children.resize(nc);
    for (auto& c : it.children) read_playlist(r, c, depth + 1);
}

static std::unique_ptr<Node> read_music(Rd& s, uint8_t t)
{
    switch (t) {
    case H_MusicSegment: {
        auto n = std::make_unique<Segment>();
        s.u8(); read_node_base(s, *n); read_music_node(s, *n);
        n->duration = s.f64();
        uint32_t nm = s.u32();
        bool have_exit = false;
        for (uint32_t i = 0; i < nm && !s.bad; i++) {
            uint32_t id = s.u32(); double pos = s.f64();
            while (s.left() && s.u8()) {}            // name, zero-terminated
            if (id == 43573010) n->entry = pos;      // the entry and exit cues have fixed ids
            else if (id == 1539036744) { n->exit = pos; have_exit = true; }
            else n->user_markers.push_back(pos);
        }
        if (!have_exit) n->exit = n->duration;
        std::sort(n->user_markers.begin(), n->user_markers.end());
        return n;
    }
    case H_MusicTrack: {
        auto n = std::make_unique<Track>();
        uint32_t ns = s.u32();
        for (uint32_t i = 0; i < ns && !s.bad; i++) { Source src; read_source(s, src); n->sources.push_back(src); }
        s.u8();
        uint32_t nc = s.u32();
        for (uint32_t i = 0; i < nc && !s.bad; i++) {
            Clip c; c.sub = s.u32(); c.source = s.u32(); s.u32(); s.u32();
            c.play_at = s.f64(); c.begin_trim = s.f64(); c.end_trim = s.f64(); c.src_duration = s.f64();
            n->clips.push_back(c);
        }
        if (nc) n->subtracks = s.u32();
        uint32_t na = s.u32();
        for (uint32_t i = 0; i < na && !s.bad; i++) {
            ClipAuto a; a.clip = s.u32(); a.type = s.u32(); read_points(s, a.pts, s.u32());
            n->autos.push_back(std::move(a));
        }
        read_node_base(s, *n);
        n->track_type = s.u8();
        if (n->track_type == 3) {
            n->sw_group_type = s.u8(); n->sw_group = s.u32(); n->sw_default = s.u32();
            uint32_t k = s.u32(); for (uint32_t i = 0; i < k && !s.bad; i++) n->sw_assoc.push_back(s.u32());
            read_fade(s); s.u32(); s.u32(); read_fade(s);
        }
        s.s32();                                      // look-ahead
        return n;
    }
    case H_MusicSwitch: {
        auto n = std::make_unique<MusicSwitch>();
        s.u8(); read_node_base(s, *n); read_music_node(s, *n); read_rules(s, *n);
        n->continue_playback = s.u8() != 0;
        uint32_t depth = s.u32();
        if (depth > 64) { s.bad = true; return n; }
        n->args.resize(depth);
        for (auto& a : n->args) a.first = s.u32();
        for (auto& a : n->args) a.second = s.u8();
        uint32_t size = s.u32(); s.u8();          // mode: best match (all of the game's)
        for (uint32_t i = 0; i < size / 12 && !s.bad; i++) {
            MusicSwitch::TreeNode tn; tn.key = s.u32(); tn.v = s.u32(); s.u16(); s.u16();
            n->tree.push_back(tn);
        }
        return n;
    }
    default: {                                     // H_MusicRanSeq
        auto n = std::make_unique<MusicRanSeq>();
        s.u8(); read_node_base(s, *n); read_music_node(s, *n); read_rules(s, *n);
        s.u32();                                  // number of playlist items
        read_playlist(s, n->root, 0);
        return n;
    }
    }
}

// ---------------------------------------------------------------- items
static bool read_action(Rd& r, Action& a)
{
    a.type = r.u16();
    a.target = r.u32();
    a.target_is_bus = r.u8() & 1;
    std::vector<PropVal> props;
    read_props(r, props);
    for (auto& p : props) {
        if (p.id == P_DelayTime) a.delay_ms = p.i;
        else if (p.id == P_TransitionTime) a.transition_ms = p.i;
        else if (p.id == P_Probability) a.probability = p.f;
    }
    std::vector<RangeVal> ranges;
    read_ranges(r, &ranges);
    for (auto& rv : ranges)
        if (rv.id == P_DelayTime) { int32_t lo, hi; memcpy(&lo, &rv.lo, 4); memcpy(&hi, &rv.hi, 4); a.delay_rnd_lo = (float)lo; a.delay_rnd_hi = (float)hi; }
    uint8_t k = a.type >> 8;
    switch (k) {
    case 0x01: case 0x02: case 0x03: case 0x22:
        a.fade_curve = r.u8() & 0x1f;
        if (k != 0x22) a.flags = r.u8();
        read_except(r, a);
        break;
    case 0x04:
        a.fade_curve = r.u8() & 0x1f; r.u32(); r.u32();
        break;
    case 0x06: case 0x07:
        a.fade_curve = r.u8() & 0x1f; read_except(r, a);
        break;
    case 0x08: case 0x09: case 0x0a: case 0x0b: case 0x0c: case 0x0d: case 0x0e: case 0x0f: case 0x20: case 0x30:
        a.fade_curve = r.u8() & 0x1f; a.value_meaning = r.u8();
        a.value = r.f32(); a.value_lo = r.f32(); a.value_hi = r.f32();
        read_except(r, a);
        break;
    case 0x12:
        a.group = r.u32(); a.value_id = r.u32();
        break;
    case 0x13: case 0x14:
        a.fade_curve = r.u8() & 0x1f; r.u8(); a.value_meaning = r.u8();
        a.value = r.f32(); r.f32(); r.f32();
        read_except(r, a);
        break;
    case 0x19:
        a.group = r.u32(); a.value_id = r.u32();
        break;
    case 0x1e:
        a.value_meaning = r.u8(); a.value = r.f32(); a.value_lo = r.f32(); a.value_hi = r.f32(); r.u8(); read_except(r, a);
        break;
    case 0x31: case 0x32:
        r.u8(); r.u8(); r.u32(); r.u8(); read_except(r, a);
        break;
    case 0x33: case 0x34: case 0x35: case 0x36: case 0x37:
        r.u8(); r.u8(); read_except(r, a);
        break;
    default:
        break;
    }
    return !r.bad;
}

static void read_bus(Rd& r, Bus& b)
{
    b.parent = r.u32();
    if (b.parent == 0) r.u32();     // audio device
    read_props(r, b.props);
    read_positioning(r, b.pos);
    read_aux(r, b);
    r.u8(); b.max_instances = r.u16();
    r.u32();                        // channel config
    r.u8(); b.recovery = r.s32(); b.max_duck = r.f32();
    uint32_t nd = r.u32();
    for (uint32_t i = 0; i < nd && !r.bad; i++) {
        Bus::Duck d; d.bus = r.u32(); d.vol = r.f32(); d.fade_out = r.s32(); d.fade_in = r.s32(); r.u8(); r.u8();
        b.ducks.push_back(d);
    }
    read_fx(r, false, &b.fx);
    read_metadata(r, false);
    read_rtpcs(r, &b.rtpcs);
    read_states(r, b.states);
}

static void read_attenuation(Rd& r, Attenuation& a)
{
    r.u8();                         // height spread
    if (r.u8() & 1) {
        a.cone = true;
        a.cone_inside = r.f32(); a.cone_outside = r.f32(); a.cone_volume = r.f32(); a.cone_lpf = r.f32(); r.f32();
    }
    for (auto& u : a.use) u = r.s8();
    uint8_t n = r.u8();
    a.curves.resize(n);
    for (auto& c : a.curves) { c.scaling = r.u8(); read_points(r, c.pts, r.u16()); }
    read_rtpcs(r, nullptr);
}

static void read_stmg(Rd& r, Bank& bank)
{
    r.u16(); r.f32(); r.u16(); r.u16();
    uint32_t n = r.u32();
    for (uint32_t i = 0; i < n && !r.bad; i++) { r.u32(); r.u32(); uint32_t t = r.u32(); r.skip((size_t)t * 12); }
    n = r.u32();
    for (uint32_t i = 0; i < n && !r.bad; i++) { r.u32(); r.u32(); r.u8(); uint32_t t = r.u32(); r.skip((size_t)t * 12); }
    n = r.u32();
    for (uint32_t i = 0; i < n && !r.bad; i++) {
        GameParamDef g;
        g.id = r.u32(); g.def = r.f32(); r.u32(); r.f32(); r.f32(); g.builtin = r.u8();
        bank.game_params.push_back(g);
    }
}

static void read_hirc(Rd& r, Bank& bank)
{
    uint32_t count = r.u32();
    for (uint32_t i = 0; i < count && !r.bad; i++) {
        uint8_t t = r.u8();
        uint32_t size = r.u32();
        if (!r.need(size)) break;
        Rd s(r.p, size);
        r.p += size;
        uint32_t id = s.u32();
        bool exact = true;
        switch (t) {
        case H_Sound: {
            auto n = std::make_unique<Sound>();
            n->id = id; n->type = t;
            n->src.plugin = s.u32(); n->src.stream = s.u8(); n->src.id = s.u32(); s.u32();
            n->src.mem_size = s.u32();
            uint8_t b = s.u8(); n->src.language = b & 1;
            if ((n->src.plugin & 0xf) == 2) {
                uint32_t np = s.u32();
                if (s.need(np)) { n->src.params.assign(s.p, s.p + np); s.p += np; }
            }
            read_node_base(s, *n);
            bank.nodes[id] = std::move(n);
            break;
        }
        case H_Action: {
            Action a; a.id = id;
            read_action(s, a);
            bank.actions[id] = std::move(a);
            break;
        }
        case H_Event: {
            Event e; e.id = id;
            uint32_t n = s.var();
            for (uint32_t k = 0; k < n && !s.bad; k++) e.actions.push_back(s.u32());
            bank.events[id] = std::move(e);
            break;
        }
        case H_RanSeq: {
            auto n = std::make_unique<RanSeq>();
            n->id = id; n->type = t;
            read_node_base(s, *n);
            n->loop = s.u16(); s.u16(); s.u16();
            n->transition_time = s.f32(); s.f32(); s.f32();
            n->avoid_repeat = s.u16(); n->transition_mode = s.u8(); n->random_mode = s.u8(); n->mode = s.u8();
            uint8_t b = s.u8();
            n->using_weight = b & 1; n->reset_each_play = (b >> 1) & 1; n->restart_backward = (b >> 2) & 1;
            n->continuous = (b >> 3) & 1; n->global = (b >> 4) & 1;
            read_children(s, n->children);
            uint16_t np = s.u16();
            for (uint16_t k = 0; k < np && !s.bad; k++) { uint32_t c = s.u32(); n->playlist.push_back({c, s.s32()}); }
            bank.nodes[id] = std::move(n);
            break;
        }
        case H_Switch: {
            auto n = std::make_unique<SwitchCntr>();
            n->id = id; n->type = t;
            read_node_base(s, *n);
            n->group_type = s.u8(); n->group = s.u32(); n->def = s.u32(); n->continuous = s.u8() != 0;
            read_children(s, n->children);
            uint32_t ns = s.u32();
            for (uint32_t k = 0; k < ns && !s.bad; k++) {
                uint32_t sw = s.u32();
                std::vector<uint32_t> nodes;
                read_children(s, nodes);
                n->switches.push_back({sw, std::move(nodes)});
            }
            uint32_t npar = s.u32();
            for (uint32_t k = 0; k < npar && !s.bad; k++) {
                SwitchCntr::Param pr; pr.node = s.u32(); pr.flags = s.u8(); pr.fade_out = s.s32(); pr.fade_in = s.s32();
                n->params.push_back(pr);
            }
            bank.nodes[id] = std::move(n);
            break;
        }
        case H_ActorMixer: case H_Layer: {
            auto n = std::make_unique<Container>();
            n->id = id; n->type = t;
            read_node_base(s, *n);
            read_children(s, n->children);
            if (t == H_Layer) {
                uint32_t nl = s.u32();
                for (uint32_t i = 0; i < nl && !s.bad; i++) {
                    BlendLayer L;
                    s.u32();                                        // layer id
                    read_rtpcs(s, &L.rtpcs);
                    L.xfade_param = s.u32(); s.u8();                // crossfade parameter and its type
                    uint32_t na = s.u32();
                    for (uint32_t k = 0; k < na && !s.bad; k++) {
                        uint32_t child = s.u32();
                        std::vector<Point> pts; read_points(s, pts, s.u32());
                        L.assoc.push_back({child, std::move(pts)});
                    }
                    n->layers.push_back(std::move(L));
                }
                s.u8();                                             // continuous validation
            }
            bank.nodes[id] = std::move(n);
            break;
        }
        case H_MusicSegment: case H_MusicTrack: case H_MusicSwitch: case H_MusicRanSeq: {
            auto n = read_music(s, t);
            n->id = id; n->type = t;
            bank.nodes[id] = std::move(n);
            break;
        }
        case H_Bus: case H_AuxBus: {
            auto n = std::make_unique<Bus>();
            n->id = id; n->type = t;
            read_bus(s, *n);
            bank.nodes[id] = std::move(n);
            break;
        }
        case 19: case 20: case 22: {                          // LFO, envelope, time modulators
            Modulator m; m.id = id; m.type = t;
            uint8_t np = s.u8();
            std::vector<uint8_t> ids(np);
            for (auto& x : ids) x = s.u8();
            for (uint8_t k : ids) {
                uint32_t raw = s.u32(); float f; memcpy(&f, &raw, 4);
                switch (k) {
                case 2: m.depth = f; break;
                case 4: m.freq = f; break;
                case 5: m.waveform = (int)raw; break;
                case 8: m.phase = f; break;
                case 0x11: m.duration = f; break;
                case 0x12: m.loops = (float)(int32_t)raw; break;
                case 0x13: m.rate = f; break;
                case 0x14: m.delay = f; break;
                default: break;
                }
            }
            bank.modulators[id] = m;
            exact = false;
            break;
        }
        case 16: case 17: {                                   // FxShareSet, FxCustom: the plug-in and its block
            Effect fx; fx.id = id; fx.plugin = s.u32();
            if (fx.plugin != 0 && fx.plugin != 0xffffffffu) {
                uint32_t n = s.u32();
                if (s.need(n)) { fx.params.assign(s.p, s.p + n); s.p += n; }
            }
            bank.effects[id] = std::move(fx);
            exact = false;
            break;
        }
        case H_Attenuation: {
            Attenuation a; a.id = id;
            read_attenuation(s, a);
            bank.attenuations[id] = std::move(a);
            break;
        }
        default:
            bank.skipped++;
            exact = false;
            break;
        }
        if (s.bad || (exact && s.left() != 0)) {
            if (bank.errors++ < 5) logf("bank %s: item type %u id %u read wrongly (%zu bytes left%s)",
                                         bank.name.c_str(), t, id, s.left(), s.bad ? ", read past its end" : "");
        }
    }
}

std::shared_ptr<Bank> parse_bank(const uint8_t* data, size_t size, const std::string& name)
{
    auto bank = std::make_shared<Bank>();
    bank->name = name;
    Rd r(data, size);
    const uint8_t* didx = nullptr; uint32_t didx_size = 0;
    const uint8_t* dat = nullptr; uint32_t dat_size = 0;
    while (r.left() >= 8) {
        uint32_t tag = r.u32(), n = r.u32();
        if (!r.need(n)) break;
        Rd c(r.p, n);
        r.p += n;
        switch (tag) {
        case 0x44484b42: {          // BKHD
            uint32_t version = c.u32();
            bank->id = c.u32();
            if (version != 154) { logf("bank %s: version %u is not supported (154 is)", name.c_str(), version); return nullptr; }
            break;
        }
        case 0x58444944: didx = c.p; didx_size = n; break;     // DIDX
        case 0x41544144: dat = c.p; dat_size = n; break;       // DATA
        case 0x43524948: read_hirc(c, *bank); break;           // HIRC
        case 0x474d5453: read_stmg(c, *bank); break;           // STMG
        case 0x53564e45:                                        // ENVS
            bank->envs.resize(12);
            for (auto& e : bank->envs) { e.on = c.u8() != 0; e.scaling = c.u8(); read_points(c, e.pts, c.u16()); }
            if (c.bad) bank->envs.clear();
            break;
        default: break;
        }
    }
    if (didx && dat) {
        Rd d(didx, didx_size);
        while (d.left() >= 12) {
            uint32_t id = d.u32(), off = d.u32(), sz = d.u32();
            if ((uint64_t)off + sz <= dat_size) bank->media[id] = {dat + off, sz};
        }
    }
    return bank;
}

namespace {
struct Mapping {
    void* p = nullptr; size_t n = 0;
    ~Mapping() { if (p) munmap(p, n); }
};
}

std::shared_ptr<void> map_file(const std::string& path, const uint8_t** data, size_t* size)
{
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return nullptr;
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size <= 0) { close(fd); return nullptr; }
    void* m = mmap(nullptr, (size_t)st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (m == MAP_FAILED) return nullptr;
    auto h = std::make_shared<Mapping>();
    h->p = m; h->n = (size_t)st.st_size;
    *data = (const uint8_t*)m; *size = h->n;
    return h;
}

std::shared_ptr<Bank> load_bank_file(const std::string& path)
{
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return nullptr;
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size < 16) { close(fd); return nullptr; }
    void* m = mmap(nullptr, (size_t)st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (m == MAP_FAILED) return nullptr;
    std::string name = path.substr(path.find_last_of('/') + 1);
    auto bank = parse_bank((const uint8_t*)m, (size_t)st.st_size, name);
    if (!bank) { munmap(m, (size_t)st.st_size); return nullptr; }
    bank->file = (const uint8_t*)m;
    bank->file_size = (size_t)st.st_size;
    bank->path = path;
    return bank;
}

}  // namespace mse
