// MouseDroid sound engine: voice parameters and mixing.
//
// Per block (under the lock): the voice's volume (its objects' Volume, Make-Up Gain and Output
// Bus Volume, random ranges, states, RTPC curves; then the output bus chain), pitch, low-pass,
// distance attenuation from its attenuation curves, and a stereo pan from the listener. Then
// (without the lock) decode, resample (linear), filter (one-pole low-pass) and mix.
#include "engine.h"
#include "fx.h"
#include "util.h"
#include <algorithm>

namespace mse {

static const int kChunk = 1024;

// The value an RTPC curve reads: a game parameter, or a built-in (distance, azimuth).
static float rtpc_x(const Engine& e, const Rtpc& r, uint64_t obj, float dist, float azim)
{
    auto d = e.param_defs.find(r.id);
    if (d != e.param_defs.end()) {
        if (d->second.builtin == 1) return dist;
        if (d->second.builtin == 2) return azim;
    }
    return e.rtpc_value(r.id, obj);
}

struct Acc { float db = 0, lin = 1, cents = 0, lpf = 0, hpf = 0; };

static void apply_param(Acc& a, uint32_t param, uint8_t scaling, float y)
{
    switch (param) {
    case P_Volume: case P_BusVolume: case P_MakeUpGain: case P_OutputBusVolume:
        if (scaling == S_dB) a.lin *= std::max(0.f, y + 1.f);  // stored as gain - 1
        else a.db += y;
        break;
    case P_Pitch: a.cents += y; break;
    case P_LPF: a.lpf += y; break;
    case P_HPF: a.hpf += y; break;
    default: break;
    }
}

// What Set Volume / Pitch / LPF / HPF / Bus Volume and Mute actions changed on this object, for
// this game object and for all.
static void apply_mods(const Engine& e, uint32_t id, uint64_t obj, Acc& a)
{
    for (int pass = 0; pass < 2; pass++) {
        uint64_t k = pass == 0 ? obj : kNoObject;
        if (pass == 1 && obj == kNoObject) break;
        auto it = e.mods.find({id, k});
        if (it == e.mods.end()) continue;
        const Mods& m = it->second;
        a.db += m.vol.at(e.now) + m.busvol.at(e.now);
        a.cents += m.pitch.at(e.now);
        a.lpf += m.lpf.at(e.now);
        a.hpf += m.hpf.at(e.now);
        a.lin *= std::max(0.f, m.mute.at(e.now));
    }
}

// Seconds since the voice being worked out started (time modulators read it).
static double g_vt = 0;

// A modulator's value for an RTPC curve: a time modulator gives the seconds into its duration
// (looped or held at the end), an LFO 0..1 along its wave, an envelope 0..1 over its attack.
static float modulator_x(const Engine& e, uint32_t id)
{
    auto it = e.modulators.find(id);
    if (it == e.modulators.end()) return 0.f;
    const Modulator& m = *it->second;
    double t = std::max(0.0, g_vt - m.delay);
    if (m.type == 22) {
        double d = std::max(1e-3f, m.duration);
        t *= m.rate > 0 ? m.rate : 1.f;
        if (m.loops == 0 || t < d * m.loops) return (float)fmod(t, d);
        return (float)d;                                                             // held at its end
    }
    if (m.type == 19) {
        double ph = t * m.freq + m.phase / 360.0;
        float w;
        switch (m.waveform) {
        case 1: w = (float)(1.0 - fabs(fmod(ph, 1.0) * 2 - 1)) * 2 - 1; break;      // triangle
        case 2: w = fmod(ph, 1.0) < 0.5 ? 1.f : -1.f; break;                         // square
        case 3: w = (float)(fmod(ph, 1.0) * 2 - 1); break;                           // saw
        default: w = sinf((float)(6.2831853 * ph)); break;
        }
        return 0.5f + 0.5f * w * std::min(m.depth, 100.f) / 100.f;
    }
    return (float)std::min(1.0, t / std::max(0.01f, m.duration));
}

static void apply_node(const Engine& e, const Node& n, uint64_t obj, Acc& a, float dist, float azim, bool bus)
{
    a.db += n.propf(P_Volume);
    if (bus) {
        a.db += n.propf(P_BusVolume);
        if (!e.duck_db.empty()) { auto d = e.duck_db.find(n.id); if (d != e.duck_db.end()) a.db += d->second; }
    }
    else a.db += n.propf(P_MakeUpGain) + n.propf(P_OutputBusVolume);
    a.cents += n.propf(P_Pitch);
    a.lpf += n.propf(P_LPF);
    a.hpf += n.propf(P_HPF);
    if (!e.mods.empty()) apply_mods(e, n.id, obj, a);
    for (auto& su : n.states) {
        auto st = e.states.find(su.group);
        if (st == e.states.end()) continue;
        for (auto& sp : su.states)
            if (sp.state == st->second)
                for (auto& pv : sp.values) apply_param(a, pv.first, S_None, pv.second);
    }
    for (auto& r : n.rtpcs) {
        if (r.type != 0 && r.type != 4) continue;
        float x = r.type == 4 ? modulator_x(e, r.id) : rtpc_x(e, r, bus ? kNoObject : obj, dist, azim);
        apply_param(a, r.param, r.scaling, eval_points(r.pts, x));
    }
}

static float fade_at(const Fade& f, double t)
{
    if (f.dur <= 0) return f.to;
    float u = (float)((t - f.t0) / f.dur);
    u = std::min(std::max(u, 0.f), 1.f);
    return f.from + (f.to - f.from) * fade_shape(f.curve, u);
}

// ---- Spatial Audio, simplified. Emitter and listener in different rooms: the sound takes the
// louder of two ways. Through the walls: the rooms' transmission loss (the larger of the two,
// outdoors 0) on the transmission curves (volume, LPF, HPF by 0..100). Around: through one or two
// open portals, the path's length on the distance curves and its bend (0..180 degrees as
// 0..100) on the diffraction curves, panned from the first portal. Wwise works out real paths
// with its geometry, mixes several, and reverberates them in the rooms; none of that is done.
static V3 sub(V3 a, V3 b) { return V3{a.x - b.x, a.y - b.y, a.z - b.z}; }
static float dot(V3 a, V3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
static float len(V3 a) { return sqrtf(dot(a, a)); }
static V3 cross(V3 a, V3 b) { return V3{a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x}; }

static V3 portal_point(const Engine::Portal& p, V3 from)        // the opening's nearest point
{
    V3 r = cross(p.top, p.front);
    float rl = len(r), ul = len(p.top);
    if (rl < 1e-4f || ul < 1e-4f) return p.pos;
    r = V3{r.x / rl, r.y / rl, r.z / rl};
    V3 u{p.top.x / ul, p.top.y / ul, p.top.z / ul};
    V3 d = sub(from, p.pos);
    float cr = std::min(std::max(dot(d, r), -p.hw), p.hw), cu = std::min(std::max(dot(d, u), -p.hh), p.hh);
    return V3{p.pos.x + r.x * cr + u.x * cu, p.pos.y + r.y * cr + u.y * cu, p.pos.z + r.z * cr + u.z * cu};
}

static float bend(V3 in, V3 out)                                   // 0..100: 0 straight on, 100 turned back
{
    float a = len(in), b = len(out);
    if (a < 1e-3f || b < 1e-3f) return 0.f;
    float c = std::min(std::max(dot(in, out) / (a * b), -1.f), 1.f);
    return acosf(c) * (100.f / 3.14159265f);
}

static void room_path(const Engine& e, const Attenuation& t, const GameObj& em, const GameObj& li, float dist,
               float& att_dist, float& lin, float& lpf, float& hpf, float& pan)
{
    auto slot = [&](int k, float x, float& y, uint8_t& scaling) -> bool {
        int i = t.use[k];
        if (i >= 0 && i < (int)t.curves.size()) { y = eval_points(t.curves[i].pts, x); scaling = t.curves[i].scaling; return true; }
        if (i == -2 && k >= 7 && e.env[k - 7].on && !e.env[k - 7].pts.empty()) {
            y = eval_points(e.env[k - 7].pts, x); scaling = e.env[k - 7].scaling; return true;
        }
        return false;
    };
    auto gain_of = [&](int k, float x) {
        float y; uint8_t sc;
        if (!slot(k, x, y, sc)) return 1.f;
        return sc == S_dB ? std::max(0.f, y + 1.f) : db_to_lin(y);
    };
    auto value_of = [&](int k, float x) { float y; uint8_t sc; return slot(k, x, y, sc) ? y : 0.f; };
    auto tl_of = [&](uint64_t r) { auto it = e.rooms.find(r); return it == e.rooms.end() ? 0.f : it->second.tl; };
    // through the walls
    float tl = std::max(tl_of(em.room), tl_of(li.room)) * 100.f;
    float wall = gain_of(0, dist) * gain_of(16, tl);
    // around, through portals (one, or two with a room between)
    float best = -1, best_len = 0, best_bend = 0;
    V3 best_first{0, 0, 0};
    for (auto& kv : e.portals) {
        const Engine::Portal& p = kv.second;
        if (!p.enabled || (p.a != li.room && p.b != li.room)) continue;
        uint64_t next = p.a == li.room ? p.b : p.a;
        V3 p1 = portal_point(p, li.pos);
        auto consider = [&](float path, float bnd) {
            bnd = std::min(bnd, 100.f);
            float g = gain_of(0, path) * gain_of(13, bnd);
            if (g > best) { best = g; best_len = path; best_bend = bnd; best_first = p1; }
        };
        if (next == em.room) {
            consider(len(sub(p1, li.pos)) + len(sub(em.pos, p1)), bend(sub(p1, li.pos), sub(em.pos, p1)));
            continue;
        }
        for (auto& kv2 : e.portals) {
            const Engine::Portal& q = kv2.second;
            if (&q == &p || !q.enabled) continue;
            if (!((q.a == next && q.b == em.room) || (q.b == next && q.a == em.room))) continue;
            V3 p2 = portal_point(q, p1);
            consider(len(sub(p1, li.pos)) + len(sub(p2, p1)) + len(sub(em.pos, p2)),
                     bend(sub(p1, li.pos), sub(p2, p1)) + bend(sub(p2, p1), sub(em.pos, p2)));
        }
    }
    if (best > wall) {
        att_dist = best_len;
        lin *= gain_of(13, best_bend);
        lpf += value_of(14, best_bend);
        hpf += value_of(15, best_bend);
        V3 d = sub(best_first, li.pos);
        const V3& f = li.front; const V3& u = li.top;
        V3 r{u.y * f.z - u.z * f.y, u.z * f.x - u.x * f.z, u.x * f.y - u.y * f.x};
        float x = dot(d, r), z = dot(d, f);
        if (fabsf(x) + fabsf(z) > 1e-4f) pan = sinf(atan2f(x, z));
    } else {
        lin *= gain_of(16, tl);
        lpf += value_of(17, tl);
        hpf += value_of(18, tl);
    }
}

// ---- aux buses: one AuxState per aux bus that has an effect this engine can run (made on the
// first send to it; a bus without one gets null and its sends are dropped).
static std::unordered_map<uint32_t, AuxState*> g_aux;

static AuxState* aux_state(Engine& e, uint32_t bus)
{
    auto it = g_aux.find(bus);
    if (it != g_aux.end()) return it->second;
    AuxState* st = nullptr;
    const Node* n = e.node(bus);
    if (n)
        for (const Node::FxSlot& sl : n->fx) {
            if (sl.bypass) continue;
            auto f = e.effects.find(sl.id);
            if (f == e.effects.end()) continue;
            std::unique_ptr<AuxFx> fx = make_fx(*f->second, e.out_rate);
            if (!fx) continue;
            st = new AuxState;
            st->bus = bus; st->fx = std::move(fx);
            tracef("aux bus %u: effect %#x", bus, f->second->plugin);
            break;
        }
    g_aux[bus] = st;
    return st;
}

// ---- effect buses: a bus with effects this engine runs gets a submix; voices below it are
// mixed into it, its effects run, and it goes on to the next effect bus up or to the output.
static std::unordered_map<uint32_t, FxBusState*> g_fxbus;
static std::vector<FxBusState*> g_fxbus_order;      // deepest first

static FxBusState* fxbus_state(Engine& e, uint32_t bus)
{
    auto it = g_fxbus.find(bus);
    if (it != g_fxbus.end()) return it->second;
    g_fxbus[bus] = nullptr;                          // (also guards a parent loop)
    const Node* n = e.node(bus);
    if (!n || n->type != H_Bus) return nullptr;
    FxBusState* st = nullptr;
    for (const Node::FxSlot& sl : n->fx) {
        auto f = e.effects.find(sl.id);
        if (f == e.effects.end()) continue;
        std::unique_ptr<AuxFx> fx = make_insert_fx(*f->second, e.out_rate);
        if (!fx) continue;
        if (!st) { st = new FxBusState; st->bus = bus; }
        st->tail = std::max(st->tail, fx->tail);
        st->slots.push_back(FxBusState::Slot{sl.slot, std::move(fx), sl.bypass, sl.bypass});
        tracef("effect bus %u: slot %u effect %#x%s", bus, sl.slot, f->second->plugin, sl.bypass ? " (bypassed)" : "");
    }
    if (st) {
        int depth = 0;
        for (uint32_t p = n->parent; p && depth < 20; depth++) {
            const Node* pn = e.node(p);
            if (!pn) break;
            if (!st->up) st->up = fxbus_state(e, p);
            p = pn->parent;
        }
        st->depth = depth;
        g_fxbus_order.push_back(st);
        std::sort(g_fxbus_order.begin(), g_fxbus_order.end(), [](FxBusState* a, FxBusState* b) { return a->depth > b->depth; });
    }
    g_fxbus[bus] = st;
    return st;
}

// Render-side copies of what update_voice works out (read by the mixer without the lock).
struct VoiceBlock { float f0, f1; int start_off; bool seek, seek_rel; double seek_val; };
static std::unordered_map<const Voice*, VoiceBlock> g_vb;

void Engine::update_voice(Voice& v)
{
    g_vt = std::max(0.0, now - v.start_at);
    float block = 512.f / out_rate;
    // listener and geometry
    const GameObj* em = nullptr;
    auto eo = objs.find(v.obj);
    if (eo != objs.end()) em = &eo->second;
    const GameObj* li = nullptr;
    uint64_t lid = kNoObject;
    if (em && em->own_listeners && !em->listeners.empty()) lid = em->listeners[0];
    else if (!default_listeners.empty()) lid = default_listeners.back();
    auto lo = objs.find(lid);
    if (lo != objs.end()) li = &lo->second;
    float dist = 0, azim = 0, pan = 0;
    if (em && li && em->has_pos && li->has_pos) {
        // Several positions (SetMultiplePositions): the nearest one. Wwise sums them as separate
        // sources; nearest-only is quieter where two are about as close.
        V3 ep = em->pos;
        float best = 1e30f;
        for (const V3& p : em->multi) {
            float dd = (p.x - li->pos.x) * (p.x - li->pos.x) + (p.y - li->pos.y) * (p.y - li->pos.y) + (p.z - li->pos.z) * (p.z - li->pos.z);
            if (dd < best) { best = dd; ep = p; }
        }
        V3 d{ep.x - li->pos.x, ep.y - li->pos.y, ep.z - li->pos.z};
        dist = sqrtf(d.x * d.x + d.y * d.y + d.z * d.z) / std::max(em->scaling, 1e-3f);
        const V3& f = li->front; const V3& u = li->top;
        V3 r{u.y * f.z - u.z * f.y, u.z * f.x - u.x * f.z, u.x * f.y - u.y * f.x};   // right = up x front (left-handed)
        float x = d.x * r.x + d.y * r.y + d.z * r.z, z = d.x * f.x + d.y * f.y + d.z * f.z;
        if (fabsf(x) + fabsf(z) > 1e-4f) { azim = atan2f(x, z) * 57.29578f; pan = sinf(atan2f(x, z)); }
    }
    // the sound's objects, up to the top of its hierarchy
    Acc a;
    a.db = v.rnd_db; a.cents = v.rnd_cents; a.lpf = v.rnd_lpf;
    uint32_t bus = 0, att_id = 0;
    const Node* posn = nullptr;
    const Node* prion = nullptr;        // where the priority is set: the first that overrides its parent, or the top
    bool att_done = false;
    int depth = 0;
    const Node* below = nullptr;        // the chain's previous node (a child of n)
    float game_db = 0, user_db[4] = {};
    const Node* gamen = nullptr;        // decides whether game-defined (room) sends are used
    const Node* usern = nullptr;        // holds the user-defined sends
    for (const Node* n = v.snd; n && depth < 40; below = n, n = n->parent ? node(n->parent) : nullptr, depth++) {
        if (!prion && ((n->prio_flags & 1) || !n->parent)) prion = n;
        if (!gamen && ((n->aux_flags & 1) || !n->parent)) gamen = n;
        if (!usern && ((n->aux_flags & 4) || !n->parent)) usern = n;
        game_db += n->propf(P_GameAuxSendVolume);
        for (int k = 0; k < 4; k++) user_db[k] += n->propf(P_UserAuxSendVolume0 + k);
        apply_node(*this, *n, v.obj, a, dist, azim, false);
        if (n->type == H_Layer && below) {
            // blend tracks holding the child this voice comes from: their RTPCs and crossfade
            for (const BlendLayer& L : static_cast<const Container*>(n)->layers)
                for (auto& as : L.assoc) {
                    if (as.first != below->id) continue;
                    for (auto& r : L.rtpcs)
                        if (r.type == 0) apply_param(a, r.param, r.scaling, eval_points(r.pts, rtpc_x(*this, r, v.obj, dist, azim)));
                    if (L.xfade_param && !as.second.empty()) {
                        Rtpc xr; xr.id = L.xfade_param;
                        a.lin *= std::min(std::max(eval_points(as.second, rtpc_x(*this, xr, v.obj, dist, azim)), 0.f), 1.f);
                    }
                    break;
                }
        }
        if (!bus && n->bus) bus = n->bus;
        if (!att_done) {
            if (const PropVal* p = n->prop(P_AttenuationID)) { att_id = (uint32_t)p->i; att_done = true; }
        }
        if (!posn && n->pos.override_parent) { posn = n; att_done = true; }
    }
    Acc ba;                             // the output bus chain: the dry path only
    Acc below_fx;                       // the part of it below the first effect bus
    v.dry_bus = nullptr; v.nbuses = 0;
    for (int d = 0; bus && d < 20; d++) {
        const Node* b = node(bus);
        if (!b) break;
        if (v.nbuses < 8) v.buses[v.nbuses++] = bus;
        if (!v.dry_bus) v.dry_bus = fxbus_state(*this, bus);
        apply_node(*this, *b, v.obj, ba, dist, azim, true);    // bus RTPCs read global values (in apply_node)
        if (!v.dry_bus) apply_node(*this, *b, v.obj, below_fx, dist, azim, true);
        bus = b->parent;
    }
    a.cents += ba.cents; a.lpf += ba.lpf; a.hpf += ba.hpf;
    if (v.dry_bus) ba = below_fx;       // the effect bus carries the rest of the chain's volume
    // positioning
    float spread = 0;
    bool three_d = posn && posn->pos.three_d;
    bool panned = three_d && posn->pos.spatialization != 0;
    float max_dist = 0;
    float att_dry = 1.f, att_game = 1.f, att_user = 1.f, room_lin = 1.f;
    if (three_d && posn->pos.enable_attenuation && att_id) {
        auto at = attenuations.find(att_id);
        if (at != attenuations.end()) {
            const Attenuation& t = *at->second;
            max_dist = t.max_distance();
            float att_dist = dist;
            if (posn->pos.diffraction && em && li && em->has_pos && li->has_pos && em->room != li->room &&
                (!rooms.empty() || !portals.empty()))
                room_path(*this, t, *em, *li, dist, att_dist, room_lin, a.lpf, a.hpf, pan);
            auto curve = [&](int k, float def) -> std::pair<bool, float> {
                int i = t.use[k];
                if (i < 0 || i >= (int)t.curves.size()) return {false, def};
                return {true, eval_points(t.curves[i].pts, att_dist)};
            };
            auto vol_of = [&](int k) {
                auto c = curve(k, 0.f);
                if (!c.first) return k == 0 ? 1.f : att_dry;           // no wet curve: as the dry one
                return t.curves[t.use[k]].scaling == S_dB ? std::max(0.f, c.second + 1.f) : db_to_lin(c.second);
            };
            att_dry = vol_of(0); att_game = vol_of(1); att_user = vol_of(2);
            auto lp = curve(3, 0.f); if (lp.first) a.lpf += lp.second;
            auto hp = curve(4, 0.f); if (hp.first) a.hpf += hp.second;
            auto sp = curve(5, 0.f); if (sp.first) spread = std::min(std::max(sp.second / 100.f, 0.f), 1.f);
            if (t.cone && em && li && em->has_pos && li->has_pos) {
                // cone: outside the inner angle the sound turns down and duller, fully at the outer one
                V3 d{li->pos.x - em->pos.x, li->pos.y - em->pos.y, li->pos.z - em->pos.z};
                const V3& f = em->front;
                float dl = sqrtf(d.x * d.x + d.y * d.y + d.z * d.z), fl = sqrtf(f.x * f.x + f.y * f.y + f.z * f.z);
                if (dl > 1e-3f && fl > 1e-3f) {
                    float c = std::min(std::max((d.x * f.x + d.y * f.y + d.z * f.z) / (dl * fl), -1.f), 1.f);
                    float ang = acosf(c) * 57.29578f, in = t.cone_inside / 2, out = std::max(t.cone_outside / 2, in + 0.01f);
                    float k = ang <= in ? 0.f : ang >= out ? 1.f : (ang - in) / (out - in);
                    a.db += k * t.cone_volume; a.lpf += k * t.cone_lpf;
                }
            }
        }
    }
    // a music clip's automation: volume (dB), LPF, HPF, fade-in and fade-out (gain 0..1), by
    // seconds from the clip's start
    if (!v.autos.empty()) {
        float t = (float)(now - v.clip_t0);
        for (const ClipAuto* ca : v.autos) {
            float y = eval_points(ca->pts, t);
            switch (ca->type) {
            case 0: a.db += y; break;
            case 1: a.lpf += y; break;
            case 2: a.hpf += y; break;
            default: a.lin *= std::min(std::max(y, 0.f), 1.f); break;
            }
        }
    }
    v.dist = dist;
    if (!v.inserts_made) {               // effects on its own objects (EQ, compressor, distortion...)
        v.inserts_made = true;
        for (const Node* n = v.snd; n; n = n->parent ? node(n->parent) : nullptr)
            for (const Node::FxSlot& sl : n->fx) {
                if (sl.bypass) continue;
                auto f = effects.find(sl.id);
                if (f == effects.end()) continue;
                if (auto fx = make_insert_fx(*f->second, out_rate)) v.inserts.push_back(std::move(fx));
            }
    }
    v.other_room = posn && posn->pos.diffraction && em && li && em->room != li->room;
    v.prio = prion ? prion->propf(P_Priority, 50.f) : 50.f;
    if (prion && (prion->prio_flags & 2) && max_dist > 0)
        v.prio += prion->propf(P_PriorityDistanceOffset, -10.f) * std::min(dist / max_dist, 1.f);
    float gain = db_to_lin(a.db) * a.lin * room_lin * (em ? em->out_gain : 1.f) * (v.muted ? 0.f : 1.f);
    v.dry = db_to_lin(ba.db) * ba.lin * att_dry;
    // sends: the emitter's room reverb (game-defined sends) and the user-defined ones
    v.nsends = 0;
    auto add_send = [&](uint32_t auxbus, float g) {
        if (!auxbus || g < 1e-5f || v.nsends >= 6) return;
        AuxState* st = aux_state(*this, auxbus);
        if (!st) return;
        for (int k = 0; k < v.nsends; k++) if (v.sends[k].st == st) { v.sends[k].gain += g; return; }
        Voice::Send& sd = v.sends[v.nsends++];
        if (sd.st != st) sd.prev = 0;
        sd.st = st; sd.gain = g;
    };
    if (gamen && (gamen->aux_flags & 2) && em) {
        auto r = rooms.find(em->room);
        if (r != rooms.end() && r->second.reverb_bus)
            add_send(r->second.reverb_bus, r->second.reverb_level * db_to_lin(game_db) * att_game);
    }
    if (usern && (usern->aux_flags & 8))
        for (int k = 0; k < 4; k++) add_send(usern->aux[k], db_to_lin(user_db[k]) * att_user);
    // per channel to left / right (equal power)
    auto pan_gain = [](float p, float& l, float& r) { p = std::min(std::max(p, -1.f), 1.f); l = sqrtf(0.5f * (1 - p)); r = sqrtf(0.5f * (1 + p)); };
    int ch = std::max(1, std::min(v.ch, 8));
    for (int c = 0; c < ch; c++) {
        float l, r;
        if (ch == 1) pan_gain(panned ? pan * (1 - spread) : 0.f, l, r);
        else if (panned && ch == 2) pan_gain(pan * (1 - spread) + (c ? spread : -spread), l, r);
        else { l = (c % 2 == 0) ? 1.f : 0.f; r = 1.f - l; if (ch > 2) { l *= 0.7071f; r *= 0.7071f; } }
        v.gl[c] = l * gain; v.gr[c] = r * gain;
    }
    float cents = std::min(std::max(a.cents, -4800.f), 4800.f);
    v.ratio = (float)v.rate / out_rate * powf(2.f, cents / 1200.f);
    float lpf = std::min(std::max(a.lpf, 0.f), 100.f);
    if (lpf <= 0.01f) v.lpf_a = 1.f;
    else {
        float fc = 22000.f * powf(10.f, -2.4f * lpf / 100.f);      // approximation: Wwise's curve is not published
        v.lpf_a = 1.f - expf(-6.2831853f * fc / out_rate);
    }
    float hpf = std::min(std::max(a.hpf, 0.f), 100.f);
    if (hpf <= 0.01f) v.hpf_a = 0.f;
    else {
        float fc = 10.f * powf(10.f, 2.7f * hpf / 100.f);         // 10 Hz .. 5 kHz; approximation as for the LPF
        v.hpf_a = 1.f - expf(-6.2831853f * fc / out_rate);
    }
    float peak = 0;
    for (int c = 0; c < ch; c++) peak = std::max(peak, std::max(v.gl[c], v.gr[c]));
    float out_max = v.dry;
    for (int k = 0; k < v.nsends; k++) out_max = std::max(out_max, v.sends[k].gain);
    v.virt = peak * out_max < 1e-4f;
    VoiceBlock& vb = g_vb[&v];
    vb.f0 = fade_at(v.fade, now);
    vb.f1 = fade_at(v.fade, now + block);
    vb.start_off = v.start_at > now ? (int)((v.start_at - now) * out_rate) : 0;
    vb.seek = v.seek_req; vb.seek_rel = v.seek_rel; vb.seek_val = v.seek_val;
    v.seek_req = false;
}

// The next source frame, through loops. False at the end.
static bool next_frame(Voice& v, const WemInfo& w, float* f)
{
    if (v.frames_left == 0) return false;               // a music clip's end
    if (v.frames_left > 0) v.frames_left--;
    for (int guard = 0; v.chunk_pos >= v.chunk_len; guard++) {
        if (guard > 4) return false;
        int want = kChunk;
        bool smpl_loop = w.loop && v.loops != 1;
        if (smpl_loop && v.loop_skip == 0) want = (int)std::min<int64_t>(want, std::max<int64_t>(0, (int64_t)w.loop_end - v.decoded_in_loop));
        int n = want > 0 ? v.dec->decode(v.chunk.data(), want) : 0;
        v.decoded_in_loop += n;
        if (n > 0 && v.loop_skip > 0) {                     // after a loop restart: drop up to the loop start
            int drop = (int)std::min<int64_t>(n, v.loop_skip);
            v.loop_skip -= drop;
            if (drop < n) memmove(v.chunk.data(), v.chunk.data() + drop * v.ch, sizeof(float) * (n - drop) * v.ch);
            n -= drop;
            if (n == 0) { guard = 0; continue; }
        }
        if (n > 0) { v.chunk_len = n; v.chunk_pos = 0; break; }
        if (v.loops == 1) return false;                     // the last (or only) play ended
        if (v.loops > 1) v.loops--;
        if (!v.dec->restart()) return false;
        v.decoded_in_loop = 0;
        v.loop_skip = w.loop ? w.loop_start : 0;
    }
    memcpy(f, v.chunk.data() + v.chunk_pos * v.ch, sizeof(float) * v.ch);
    v.chunk_pos++;
    return true;
}

static std::unordered_map<const Voice*, WemInfo> g_wem;

// Source frames that may be decoded and dropped per block to reach seek points (a Vorbis loop
// seeked to its middle has to be decoded up to there). A voice that has not got there yet stays
// silent; spread over blocks so the output never starves.
static const int64_t kSkipBudget = 48000;
static int64_t g_skip_budget = 0;

static void render_voice(Engine& e, Voice& v, float* out, int frames, const VoiceBlock& vb)
{
    if (vb.seek) { v.r_seek = true; v.r_seek_rel = vb.seek_rel; v.r_seek_val = vb.seek_val; }
    if (v.paused || v.done || v.failed) return;
    int off = vb.start_off;
    if (off >= frames) return;
    if (!v.dec || v.chunk.empty()) {
        std::string why;
        if (!v.dec) v.dec = make_decoder(v.media, v.media_size, v.media_keep, &why);   // (generated sources come with theirs)
        if (!v.dec) {
            v.failed = v.done = true;
            static int warned = 0;
            if (warned++ < 50) tracef("voice: media %u not decoded: %s", v.media_id, why.c_str());
            return;
        }
        if (v.dec->channels != v.ch) {
            v.failed = v.done = true;
            tracef("voice: media %u has %d channels, %d are mixed", v.media_id, v.dec->channels, v.ch);
            return;
        }
        WemInfo w;
        if (v.media) parse_wem(v.media, v.media_size, w);
        g_wem[&v] = w;
        v.chunk.resize((size_t)kChunk * v.ch);
        // a music clip that starts inside its source: skipped at once (it must start in step)
        while (v.start_offset > 0) {
            int n = v.dec->decode(v.chunk.data(), (int)std::min<int64_t>(kChunk, v.start_offset));
            if (n <= 0) break;
            v.start_offset -= n; v.decoded_in_loop += n; v.src_frames += n;
        }
        v.start_offset = 0;
    }
    const WemInfo& w = g_wem[&v];
    if (v.r_seek) {
        v.r_seek = false;
        int64_t len = v.dec->total > 0 ? v.dec->total : 0;
        if (w.loop && v.loops != 1 && w.loop_end > 0) len = len ? std::min<int64_t>(len, w.loop_end) : w.loop_end;
        double val = v.r_seek_rel ? std::min(std::max(v.r_seek_val, 0.0), 1.0) * len : v.r_seek_val * v.rate / 1000.0;
        int64_t target = std::max<int64_t>(0, (int64_t)val);
        if (len > 0) target = v.loops != 1 ? target % len : std::min<int64_t>(target, len - 1);   // a loop wraps
        if (v.src_frames > 0 || v.decoded_in_loop > 0) v.dec->restart();
        v.chunk_len = v.chunk_pos = 0; v.decoded_in_loop = 0; v.loop_skip = 0; v.eos = false;
        v.seek_skip = target; v.src_frames = target; v.virt_frames = 0;
        static int logged = 0;
        if (logged++ < 200) tracef("voice %u (media %u): seek to %lld of %lld frames", v.vid, v.media_id, (long long)target, (long long)len);
    }
    if (v.seek_skip > 0) {
        while (v.seek_skip > 0 && g_skip_budget > 0) {
            int n = v.dec->decode(v.chunk.data(), (int)std::min<int64_t>(kChunk, v.seek_skip));
            if (n <= 0) { v.seek_skip = 0; break; }
            v.seek_skip -= n; v.decoded_in_loop += n; g_skip_budget -= n;
        }
        if (v.seek_skip > 0) return;
    }
    if (v.virt && !v.stopping) {
        memset(v.pgl, 0, sizeof v.pgl); memset(v.pgr, 0, sizeof v.pgr);   // fades in when it comes back
        if (v.loops != 1) return;                           // a loop out of hearing: frozen
        v.virt_frames += (frames - off) * (double)v.ratio;
        if (v.dec->total > 0 && v.src_frames + (int64_t)v.virt_frames >= v.dec->total * std::max(1, v.loops)) v.done = true;
        return;
    }
    int ch = v.ch;
    if (!v.primed) {
        memcpy(v.pgl, v.gl, sizeof v.gl); memcpy(v.pgr, v.gr, sizeof v.gr); v.pdry = v.dry;
        for (int k = 0; k < v.nsends; k++) v.sends[k].prev = v.sends[k].gain;
        v.primed = true;
    }
    float tmp[1024 * 2];
    int end = frames;
    float inv = 1.f / frames;
    int tail = 0;
    for (int i = off; i < frames; i++) {
        while (v.t >= 1.0) {
            memcpy(v.cur, v.nxt, sizeof(float) * ch);
            if (!v.eos && next_frame(v, w, v.nxt)) v.src_frames++;
            else { v.eos = true; memset(v.nxt, 0, sizeof(float) * ch); tail++; }
            v.t -= 1.0;
        }
        if (v.eos && tail >= 2) { v.done = true; end = i; break; }
        float k = (i - off) * inv;
        float fg = vb.f0 + (vb.f1 - vb.f0) * k;
        float tt = (float)v.t;
        float L = 0, R = 0;
        for (int c = 0; c < ch; c++) {
            float s = v.cur[c] + (v.nxt[c] - v.cur[c]) * tt;
            if (v.lpf_a < 1.f) { v.lpf_z[c] += v.lpf_a * (s - v.lpf_z[c]); s = v.lpf_z[c]; }
            if (v.hpf_a > 0.f) { v.hpf_z[c] += v.hpf_a * (s - v.hpf_z[c]); s -= v.hpf_z[c]; }
            L += s * (v.pgl[c] + (v.gl[c] - v.pgl[c]) * k);
            R += s * (v.pgr[c] + (v.gr[c] - v.pgr[c]) * k);
        }
        tmp[2 * i] = L * fg;
        tmp[2 * i + 1] = R * fg;
        v.t += v.ratio;
    }
    // its own effects, then to its effect bus (or the output) and to the aux buses
    if (!v.inserts.empty() && end > off) {
        float tmp2[1024 * 2];
        for (auto& fx : v.inserts) {
            fx->process(tmp + 2 * off, tmp2, end - off);
            memcpy(tmp + 2 * off, tmp2, sizeof(float) * 2 * (end - off));
        }
    }
    if (v.dry_bus) { out = v.dry_bus->in; v.dry_bus->fed = true; }
    for (int i = off; i < end; i++) {
        float k = (i - off) * inv, d = v.pdry + (v.dry - v.pdry) * k;
        out[2 * i] += tmp[2 * i] * d; out[2 * i + 1] += tmp[2 * i + 1] * d;
    }
    for (int s = 0; s < v.nsends; s++) {
        Voice::Send& sd = v.sends[s];
        float* in = sd.st->in;
        for (int i = off; i < end; i++) {
            float k = (i - off) * inv, gk = sd.prev + (sd.gain - sd.prev) * k;
            in[2 * i] += tmp[2 * i] * gk; in[2 * i + 1] += tmp[2 * i + 1] * gk;
        }
        sd.st->fed = true;
        sd.prev = sd.gain;
    }
    v.pdry = v.dry;
    memcpy(v.pgl, v.gl, sizeof v.gl); memcpy(v.pgr, v.gr, sizeof v.gr);
    if (v.eos && v.t >= 1.0 && tail >= 1) v.done = true;
}

void Engine::mix(float* out, int frames)
{
    std::vector<Voice*> active;
    std::vector<VoiceBlock> blocks;
    {
        std::lock_guard<std::recursive_mutex> l(mx);
        // delayed actions and starts that are due
        std::vector<Timer> due;
        for (size_t i = 0; i < timers.size();) {
            if (timers[i].t <= now || timers[i].cancelled) { due.push_back(std::move(timers[i])); timers[i] = std::move(timers.back()); timers.pop_back(); }
            else i++;
        }
        std::sort(due.begin(), due.end(), [](const Timer& a, const Timer& b) { return a.t < b.t; });
        for (auto& t : due) {
            if (!t.cancelled && !(t.g && t.g->stopped && t.node == 0 && t.g->node)) t.fn(*this);
            release(t.g);
        }
        for (Voice* v : voices)
            if (!v->kill && !v->done) update_voice(*v);
        apply_virtual_limits();
        for (Voice* v : voices) {
            if (v->kill || v->done) continue;
            if (v->music) v->virt = false;     // a silent layer keeps decoding, so it stays in step
            if (v->limited) v->virt = true;
            active.push_back(v);
            blocks.push_back(g_vb[v]);
        }
        // ducking: buses that played last block duck their targets
        {
            static std::unordered_map<uint32_t, double> last_active;
            static std::map<std::pair<uint32_t, uint32_t>, float> cur;
            const double block = (double)frames / out_rate;
            for (Voice* v : active) {
                if (v->virt || v->paused || now < v->start_at || v->dry <= 1e-4f) continue;
                for (int k = 0; k < v->nbuses; k++) {
                    const Node* b = node(v->buses[k]);
                    if (b && b->type == H_Bus && !static_cast<const Bus*>(b)->ducks.empty()) last_active[v->buses[k]] = now;
                }
            }
            duck_db.clear();
            for (auto& kv : last_active) {
                const Node* bn = node(kv.first);
                if (!bn) continue;
                const Bus* b = static_cast<const Bus*>(bn);
                bool on = now - kv.second <= block * 1.5 + b->recovery / 1000.0;
                for (const Bus::Duck& d : b->ducks) {
                    float& c = cur[{kv.first, d.bus}];
                    float target = on ? d.vol : 0.f;
                    int ms = target < c ? d.fade_out : d.fade_in;
                    float step = ms > 0 ? (float)(fabsf(d.vol) * block * 1000.0 / ms) : 1e9f;
                    c = target < c ? std::max(target, c - step) : std::min(target, c + step);
                    if (c < -0.01f) duck_db[d.bus] += c;
                }
            }
            for (auto& kv : duck_db) {
                const Node* t = node(kv.first);
                if (t && t->type == H_Bus) kv.second = std::max(kv.second, static_cast<const Bus*>(t)->max_duck);
            }
        }
        // effect buses: which slots RTPCs bypass, and the chain's volume up to the next effect bus
        for (FxBusState* st : g_fxbus_order) {
            const Node* bn = node(st->bus);
            if (!bn) continue;
            bool all = false;
            for (auto& sl : st->slots) sl.bypass = sl.bypass_flag;
            for (auto& r : bn->rtpcs) {
                if (r.type != 0) continue;
                uint32_t prop = r.param & 0xff;
                if (prop != P_BypassFX && prop != P_BypassAllFX) continue;
                bool on = eval_points(r.pts, rtpc_x(*this, r, kNoObject, 0, 0)) >= 0.5f;
                if (prop == P_BypassAllFX) all = all || on;
                else for (auto& sl : st->slots) if (sl.slot == (r.param >> 8)) sl.bypass = on;
            }
            if (all) for (auto& sl : st->slots) sl.bypass = true;
            Acc t;
            uint32_t b = st->bus;
            for (int d = 0; b && d < 20; d++) {
                if (d > 0 && st->up && b == st->up->bus) break;
                const Node* n = node(b);
                if (!n) break;
                apply_node(*this, *n, kNoObject, t, 0, 0, true);
                b = n->parent;
            }
            st->pgain = st->gain;
            st->gain = db_to_lin(t.db) * t.lin;
        }
        // aux buses: their own chain's volume (bus volumes, states, RTPCs) for this block
        for (auto& kv : g_aux) {
            AuxState* st = kv.second;
            if (!st) continue;
            Acc t;
            uint32_t b = st->bus;
            for (int d = 0; b && d < 20; d++) {
                const Node* n = node(b);
                if (!n) break;
                apply_node(*this, *n, kNoObject, t, 0, 0, true);
                b = n->parent;
            }
            st->pgain = st->gain;
            st->gain = db_to_lin(t.db) * t.lin;
        }
        if (debug && now >= debug_next) {
            debug_next = now + 5;
            std::vector<std::pair<float, Voice*>> loud;
            for (Voice* v : active) {
                float g = 0;
                for (int c = 0; c < std::max(1, std::min(v->ch, 8)); c++) g = std::max(g, std::max(v->gl[c], v->gr[c]));
                if (!v->paused && now >= v->start_at) loud.push_back({g * g_vb[v].f0 * v->dry, v});
            }
            std::sort(loud.begin(), loud.end(), [](const std::pair<float, Voice*>& a, const std::pair<float, Voice*>& b) { return a.first > b.first; });
            tracef("dbg: %zu voices playing; the loudest:", loud.size());
            for (size_t i = 0; i < loud.size() && i < 12; i++) {
                Voice* v = loud[i].second;
                int gflags = -1;                    // aux flags of the node deciding game-defined sends
                for (const Node* n = v->snd; n; n = n->parent ? node(n->parent) : nullptr)
                    if ((n->aux_flags & 1) || !n->parent) { gflags = n->aux_flags; break; }
                auto eo = objs.find(v->obj);
                uint64_t lid = default_listeners.empty() ? kNoObject : default_listeners.back();
                auto lo = objs.find(lid);
                tracef("dbg:   gain %.3f (%.1f dB)  event %u  sound %u  media %u  obj %llu  dist %.1f  lpf_a %.2f  hpf_a %.3f"
                       "  room %llu/%llu  auxflags %d  sends %d%s%s%s",
                       loud[i].first, lin_to_db(loud[i].first), v->pl ? v->pl->event : 0, v->snd->id, v->media_id,
                       (unsigned long long)v->obj, v->dist, v->lpf_a, v->hpf_a,
                       (unsigned long long)(eo == objs.end() ? 0 : eo->second.room), (unsigned long long)(lo == objs.end() ? 0 : lo->second.room),
                       gflags, v->nsends, v->music ? " music" : "", v->virt ? " virtual" : "", v->other_room ? " other-room" : "");
            }
        }
    }
    memset(out, 0, sizeof(float) * 2 * frames);
    for (auto& kv : g_aux) if (kv.second) { memset(kv.second->in, 0, sizeof(float) * 2 * frames); kv.second->fed = false; }
    for (FxBusState* st : g_fxbus_order) { memset(st->in, 0, sizeof(float) * 2 * frames); st->fed = false; }
    g_skip_budget = kSkipBudget;
    for (size_t i = 0; i < active.size(); i++) render_voice(*this, *active[i], out, frames, blocks[i]);
    // the effect buses, deepest first, each into the next one up or the output
    {
        float a[1024 * 2], b[1024 * 2];
        float inv = 1.f / frames;
        for (FxBusState* st : g_fxbus_order) {
            if (st->fed) st->active_until = now + st->tail;
            float* dst = st->up ? st->up->in : out;
            float* src = st->in;
            if (now <= st->active_until)
                for (auto& sl : st->slots) {
                    if (sl.bypass) continue;
                    sl.fx->process(src, src == a ? b : a, frames);
                    src = src == a ? b : a;
                }
            for (int i = 0; i < frames; i++) {
                float gk = st->pgain + (st->gain - st->pgain) * (i * inv);
                dst[2 * i] += src[2 * i] * gk; dst[2 * i + 1] += src[2 * i + 1] * gk;
            }
            if (st->up && st->fed) st->up->fed = true;
        }
    }
    // the aux buses' effects, while fed and for their tail after
    {
        float wet[1024 * 2];
        float inv = 1.f / frames;
        for (auto& kv : g_aux) {
            AuxState* st = kv.second;
            if (!st) continue;
            if (st->fed) st->active_until = now + st->fx->tail;
            if (now > st->active_until) continue;
            st->fx->process(st->in, wet, frames);
            for (int i = 0; i < frames; i++) {
                float gk = st->pgain + (st->gain - st->pgain) * (i * inv);
                out[2 * i] += wet[2 * i] * gk; out[2 * i + 1] += wet[2 * i + 1] * gk;
            }
        }
    }
    {
        std::lock_guard<std::recursive_mutex> l(mx);
        now += (double)frames / out_rate;
        for (size_t i = 0; i < voices.size();) {
            Voice* v = voices[i];
            bool faded = v->stopping && now >= v->fade.t0 + v->fade.dur;
            if (v->done || v->kill || faded || (v->failed)) {
                voices[i] = voices.back(); voices.pop_back();
                g_vb.erase(v); g_wem.erase(v);
                Group* g = v->g;
                delete v;
                release(g);
            } else i++;
        }
    }
    // output: master volume and a peak limiter (the game's mastering effect, much simplified)
    static float lim = 1.f;
    float mg = master_gain;
    for (int i = 0; i < frames; i++) {
        float L = out[2 * i] * mg, R = out[2 * i + 1] * mg;
        float m = std::max(fabsf(L), fabsf(R));
        if (m * lim > 0.97f) lim = 0.97f / m;
        else lim += (1.f - lim) * 0.0002f;
        out[2 * i] = L * lim; out[2 * i + 1] = R * lim;
    }
}

}  // namespace mse
