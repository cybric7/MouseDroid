// MouseDroid sound engine: banks, game objects, events and actions, containers.
#include "engine.h"
#include "util.h"
#include <algorithm>
#include <set>
#include <sys/stat.h>
#include <unistd.h>

namespace mse {

Engine g_engine;

static std::unordered_map<uint32_t, std::shared_ptr<Bank>> g_node_owner;

static uint64_t g_rng = 0x9e3779b97f4a7c15ull;
static float frand()    // [0, 1)
{
    g_rng ^= g_rng << 13; g_rng ^= g_rng >> 7; g_rng ^= g_rng << 17;
    return (float)((g_rng >> 40) & 0xffffff) / 16777216.f;
}
static float frange(float lo, float hi) { return lo + (hi - lo) * frand(); }

static void once(std::set<uint64_t>& seen, uint64_t key, const char* fmt, uint32_t a, uint32_t b = 0)
{
    if (seen.size() < 4096 && seen.insert(key).second) tracef(fmt, a, b);
}
static std::set<uint64_t> g_warned;

// ---------------------------------------------------------------- banks
static bool is_file(const std::string& p) { struct stat st; return stat(p.c_str(), &st) == 0 && S_ISREG(st.st_mode); }

std::string Engine::find_file(const std::string& name) const
{
    for (auto it = base_paths.rbegin(); it != base_paths.rend(); ++it) {
        std::string b = *it;
        if (!b.empty() && b.back() != '/') b += '/';
        if (is_file(b + name)) return b + name;
        if (is_file(b + language + "/" + name)) return b + language + "/" + name;
    }
    return "";
}

void Engine::reindex()
{
    nodes.clear(); actions.clear(); events.clear(); attenuations.clear(); effects.clear(); modulators.clear(); media.clear(); param_defs.clear();
    g_node_owner.clear();
    for (auto& b : banks) {
        for (auto& kv : b->nodes)
            if (nodes.emplace(kv.first, kv.second.get()).second) g_node_owner[kv.first] = b;
        for (auto& kv : b->actions) actions.emplace(kv.first, &kv.second);
        for (auto& kv : b->events) events.emplace(kv.first, &kv.second);
        for (auto& kv : b->attenuations) attenuations.emplace(kv.first, &kv.second);
        for (auto& kv : b->effects) effects.emplace(kv.first, &kv.second);
        for (auto& kv : b->modulators) modulators.emplace(kv.first, &kv.second);
        for (auto& kv : b->media) media.emplace(kv.first, MediaHit{b.get(), kv.second});
        for (auto& g : b->game_params) param_defs.emplace(g.id, g);
    }
}

int Engine::load_bank(const std::string& name_in, uint32_t* out_id)
{
    std::string name = name_in;
    std::string base = name;
    if (name.size() < 4 || name.compare(name.size() - 4, 4, ".bnk") != 0) name += ".bnk";
    else base = name.substr(0, name.size() - 4);
    uint32_t want = fnv1(base.c_str());
    for (auto& b : banks)
        if (b->id == want || b->name == name) { if (out_id) *out_id = b->id; return 1; }
    std::string path = find_file(name);
    if (path.empty()) { tracef("bank %s: not found", name.c_str()); if (out_id) *out_id = want; return 66; }
    double t = now_s();
    auto bank = load_bank_file(path);
    if (!bank) { tracef("bank %s: could not be read", name.c_str()); if (out_id) *out_id = want; return 2; }
    banks.push_back(bank);
    // New objects only: an id already loaded keeps its first bank's object, as Wwise does.
    for (auto& kv : bank->nodes)
        if (nodes.emplace(kv.first, kv.second.get()).second) g_node_owner[kv.first] = bank;
    for (auto& kv : bank->actions) actions.emplace(kv.first, &kv.second);
    for (auto& kv : bank->events) events.emplace(kv.first, &kv.second);
    for (auto& kv : bank->attenuations) attenuations.emplace(kv.first, &kv.second);
    for (auto& kv : bank->effects) effects.emplace(kv.first, &kv.second);
    for (auto& kv : bank->modulators) modulators.emplace(kv.first, &kv.second);
    for (auto& kv : bank->media) media.emplace(kv.first, MediaHit{bank.get(), kv.second});
    for (auto& g : bank->game_params) param_defs.emplace(g.id, g);
    if (bank->envs.size() == 12) for (int i = 0; i < 12; i++) env[i] = bank->envs[i];
    if (out_id) *out_id = bank->id;
    tracef("bank %s: %zu objects, %zu events, %zu media, %d skipped, %d errors, %.0f ms",
           name.c_str(), bank->nodes.size() + bank->actions.size(), bank->events.size(), bank->media.size(),
           bank->skipped, bank->errors, (now_s() - t) * 1000);
    return 1;
}

int Engine::unload_bank(uint32_t id)
{
    for (size_t i = 0; i < banks.size(); i++) {
        if (banks[i]->id != id) continue;
        Bank* b = banks[i].get();
        for (Voice* v : voices)
            if (v->media_bank == b) v->kill = true;     // its media goes away with the bank
        tracef("bank %s: unloaded", b->name.c_str());
        banks.erase(banks.begin() + i);
        reindex();
        return 1;
    }
    return 1;
}

std::shared_ptr<Bank> Engine::node_owner(uint32_t id) const
{
    auto it = g_node_owner.find(id);
    return it == g_node_owner.end() ? nullptr : it->second;
}

bool Engine::media_for(const Source& src, const uint8_t** data, size_t* size, std::shared_ptr<void>* keep, const Bank** mb)
{
    *data = nullptr; *size = 0; *mb = nullptr;
    if (src.stream != 0) {
        std::string f = find_file("Media/" + std::to_string(src.id) + ".wem");
        if (f.empty()) f = find_file(std::to_string(src.id) + ".wem");
        if (!f.empty()) *keep = map_file(f, data, size);
    }
    if (!*data) {
        auto it = media.find(src.id);
        if (it == media.end()) return false;
        *data = it->second.ref.data; *size = it->second.ref.size; *mb = it->second.bank;
        for (auto& b : banks) if (b.get() == *mb) { *keep = b; break; }
    }
    return *data != nullptr;
}

// ---------------------------------------------------------------- objects
GameObj& Engine::obj(uint64_t id)
{
    auto it = objs.find(id);
    if (it != objs.end()) return it->second;
    GameObj& o = objs[id];
    o.id = id;
    return o;
}

bool Engine::is_under(uint32_t id, uint32_t target) const
{
    for (int d = 0; d < 40 && id; d++) {
        if (id == target) return true;
        const Node* n = node(id);
        if (!n) return false;
        id = n->parent;
    }
    return false;
}

float Engine::rtpc_value(uint32_t id, uint64_t o, bool* found) const
{
    if (found) *found = true;
    if (o != kNoObject) {
        auto it = objs.find(o);
        if (it != objs.end()) { auto r = it->second.rtpc.find(id); if (r != it->second.rtpc.end()) return r->second; }
    }
    auto g = rtpc_global.find(id);
    if (g != rtpc_global.end()) return g->second;
    auto d = param_defs.find(id);
    if (d != param_defs.end()) return d->second.def;
    if (found) *found = false;
    return 0.f;
}

uint32_t Engine::switch_of(uint64_t o, uint32_t group) const
{
    auto it = objs.find(o);
    if (it == objs.end()) return 0;
    auto s = it->second.switches.find(group);
    return s == it->second.switches.end() ? 0 : s->second;
}

// ---------------------------------------------------------------- groups and timers
void Engine::release(Group* g)
{
    if (g && --g->live == 0) g->on_empty(*this);
}

void Playing::on_empty(Engine& e) { e.finish_playing(this); }

void Engine::finish_playing(Playing* p)
{
    if (p->flags & 1) queue_end_of_event(*p);
    playing.erase(p->id);
    delete p;
}

void Engine::add_timer(double delay_s, Group* g, uint64_t o, uint32_t nd, std::function<void(Engine&)> fn)
{
    g->live++;
    timers.push_back(Timer{now + delay_s, g, o, nd, std::move(fn)});
}

bool Seq::advance(Engine& e)
{
    int n = (int)rs->playlist.size();
    for (int attempts = 0; attempts < 2 * n + 2; attempts++) {
        if (stopped || n == 0) return false;
        if (items_left == 0) {
            if (loops_left == 1) return false;
            if (loops_left > 1) loops_left--;
            items_left = n;
        }
        int idx;
        if (rs->mode == 1) { idx = (n - items_left) % n; }
        else idx = e.pick_child(*rs, obj);
        items_left--;
        if (idx < 0) return false;
        int before = live;
        live++;                                     // hold while starting
        e.start_node(rs->playlist[idx].first, this, obj, fade_ms, C_Linear, 1);
        bool started = live > before + 1;
        if (started && (rs->transition_mode == 1 || rs->transition_mode == 2) && transition_ms > 0 &&
            !(items_left == 0 && loops_left == 1)) {
            // crossfade: the next item starts a transition time before this one ends, fading in
            // while this one fades out (when this item's length is known: a plain sound)
            double len = e.node_seconds(rs->playlist[idx].first);
            if (len > 0) {
                Seq* self = this;
                int xf = std::min<int>(transition_ms, (int)(len * 500));
                int curve = rs->transition_mode == 2 ? C_Sine : C_Linear;
                uint32_t item = rs->playlist[idx].first;
                e.add_timer(std::max(0.0, len - xf / 1000.0), this, obj, 0, [self, xf, curve, item](Engine& en) {
                    if (self->stopped) return;
                    en.stop_where([self, item, &en](const Voice& v) { return v.g == self && en.is_under(v.snd->id, item); },
                                  [](const Group&, uint64_t) { return false; }, xf, curve);
                    int keep = self->fade_ms;
                    self->fade_ms = xf;
                    self->advance(en);
                    self->fade_ms = keep;
                });
            }
        }
        if (started && rs->transition_mode == 5 && transition_ms > 0 && !(items_left == 0 && loops_left == 1)) {
            Seq* self = this;
            e.add_timer(transition_ms / 1000.0, this, obj, 0, [self](Engine& en) { if (!self->stopped) self->advance(en); });
        }
        live--;                                     // never reaches 0 here when started
        if (started) return true;
    }
    return false;
}

double Engine::node_seconds(uint32_t id)
{
    const Node* n = node(id);
    if (!n || n->type != H_Sound) return -1;
    const Sound* s = static_cast<const Sound*>(n);
    const PropVal* lp = s->prop(P_Loop);
    int loops = lp ? lp->i : 1;
    if (loops <= 0) return -1;
    const uint8_t* data; size_t size; std::shared_ptr<void> keep; const Bank* mb;
    if (!media_for(s->src, &data, &size, &keep, &mb)) return -1;
    WemInfo w;
    if (!parse_wem(data, size, w) || w.rate <= 0) return -1;
    int64_t fr = wem_frames(w);
    return fr > 0 ? (double)fr / w.rate * loops : -1;
}

void Seq::on_empty(Engine& e)
{
    bool more = !(items_left == 0 && loops_left == 1);
    if (!stopped && more && rs->transition_mode != 5) {
        if (rs->transition_mode == 3 && transition_ms > 0) {
            Seq* self = this;
            e.add_timer(transition_ms / 1000.0, this, obj, 0, [self](Engine& en) { if (!self->stopped) self->advance(en); });
            return;
        }
        live++;
        bool ok = advance(e);
        live--;
        if (ok) return;
    }
    if (live > 0) return;
    Group* p = parent;
    e.live_groups.erase(this);
    delete this;
    e.release(p);
}

// ---------------------------------------------------------------- playback
int Engine::pick_child(const RanSeq& rs, uint64_t o)
{
    int n = (int)rs.playlist.size();
    if (n == 0) return -1;
    RandState& st = rand_state[{rs.id, rs.global ? 0 : o}];
    if (rs.mode == 1) { int i = st.seq % n; st.seq = (st.seq + 1) % n; return i; }
    auto weight = [&](int i) { return rs.using_weight ? std::max(0, rs.playlist[i].second) : 1; };
    auto pick = [&](const std::vector<int>& cand) {
        int64_t sum = 0;
        for (int i : cand) sum += weight(i);
        if (cand.empty()) return -1;
        if (sum <= 0) return cand[(int)(frand() * cand.size()) % cand.size()];
        int64_t r = (int64_t)(frand() * sum);
        for (int i : cand) { r -= weight(i); if (r < 0) return i; }
        return cand.back();
    };
    int chosen;
    if (rs.random_mode == 1) {                      // shuffle: each item once per round
        if (st.remaining.empty()) {
            for (int i = 0; i < n; i++)
                if (n == 1 || st.hist.empty() || i != st.hist.back()) st.remaining.push_back(i);
        }
        chosen = pick(st.remaining);
        st.remaining.erase(std::find(st.remaining.begin(), st.remaining.end(), chosen));
    } else {
        std::vector<int> cand;
        for (int i = 0; i < n; i++)
            if (std::find(st.hist.begin(), st.hist.end(), i) == st.hist.end()) cand.push_back(i);
        if (cand.empty()) for (int i = 0; i < n; i++) cand.push_back(i);
        chosen = pick(cand);
    }
    st.hist.push_back(chosen);
    size_t keep = std::min<size_t>(rs.avoid_repeat, n - 1);
    if (rs.random_mode == 1) keep = std::max<size_t>(keep, 1);
    while (st.hist.size() > keep) st.hist.pop_front();
    return chosen;
}

// Playback limits (the "Limit sound instances to" setting of the sound and its parents). An
// instance is one posted event's playing of the limited object, so the layers of one blend
// container count once.
//  - Losers are killed: at the start, either the new instance is not started or the oldest
//    ones stop (a 10 ms fade). Priorities are not weighed here.
//  - Losers go virtual: every block the instances with the highest priority (lowered with
//    distance where the sound says so; ties: the older wins unless "kill oldest") play and the
//    others are silent, looping ones frozen where they are (apply_virtual_limits).
bool Engine::make_room(const Sound* s, Group* g, uint64_t o, std::vector<uint32_t>* vlimits)
{
    int depth = 0;
    for (const Node* n = s; n && depth < 40; n = n->parent ? node(n->parent) : nullptr, depth++) {
        if (n->max_instances > 0 && (n->adv_flags & 2)) {
            vlimits->push_back(n->id);
        } else if (n->max_instances > 0) {
            bool global = n->adv_flags & 4;
            std::vector<std::pair<uint32_t, Playing*>> inst;    // (its oldest voice, instance)
            bool same = false;
            for (Voice* v : voices) {
                if (v->kill || v->stopping || v->done || (!global && v->obj != o)) continue;
                if (!is_under(v->snd->id, n->id)) continue;
                if (v->pl == g->pl) { same = true; break; }
                auto it = std::find_if(inst.begin(), inst.end(), [&](const std::pair<uint32_t, Playing*>& x) { return x.second == v->pl; });
                if (it == inst.end()) inst.push_back({v->vid, v->pl});
                else it->first = std::min(it->first, v->vid);
            }
            if (!same && (int)inst.size() >= n->max_instances) {
                if (n->adv_flags & 1) {
                    once(g_warned, 0x800000000ull | n->id, "limit: %u reached its %u instances, the new one is not started",
                         n->id, n->max_instances);
                    return false;
                }
                std::sort(inst.begin(), inst.end());
                size_t excess = inst.size() - n->max_instances + 1;
                uint32_t nid = n->id;
                static int logged = 0;
                if (logged++ < 100) tracef("limit: %u has %zu of %u instances%s: the oldest %zu stop", nid, inst.size(),
                                           n->max_instances, global ? "" : " on this object", excess);
                for (size_t i = 0; i < excess; i++) {
                    Playing* old = inst[i].second;
                    stop_where([&](const Voice& v) { return v.pl == old && (global || v.obj == o) && is_under(v.snd->id, nid); },
                               [&](const Group& gr, uint64_t ob) { return gr.pl == old && gr.node && (global || ob == o) && is_under(gr.node, nid); },
                               10, C_Linear);
                }
            }
        }
        if (n->adv_flags & 8) break;
    }
    return true;
}

void Engine::apply_virtual_limits()
{
    struct Inst { Playing* pl; uint64_t obj; float prio; uint32_t first; };
    std::map<std::pair<uint32_t, uint64_t>, std::vector<Inst>> by;   // (limited object, game object or all)
    for (Voice* v : voices) {
        v->limited = false;
        if (v->kill || v->done || v->stopping) continue;
        for (uint32_t id : v->vlimits) {
            const Node* n = node(id);
            if (!n) continue;
            auto& list = by[{id, (n->adv_flags & 4) ? kNoObject : v->obj}];
            auto it = std::find_if(list.begin(), list.end(), [&](const Inst& x) { return x.pl == v->pl; });
            if (it == list.end()) list.push_back(Inst{v->pl, v->obj, v->prio, v->vid});
            else { it->prio = std::max(it->prio, v->prio); it->first = std::min(it->first, v->vid); }
        }
    }
    static std::map<std::pair<uint32_t, uint64_t>, size_t> shown;   // for the log: instances per limit last time
    static int logged = 0;
    for (auto& kv : by) {
        const Node* n = node(kv.first.first);
        auto& list = kv.second;
        if (n && logged < 200 && shown[kv.first] != list.size() && (list.size() > n->max_instances || shown[kv.first] > n->max_instances)) {
            logged++;
            tracef("limit: %u has %zu instances, %u audible (virtual beyond)", n->id, list.size(), n->max_instances);
        }
        shown[kv.first] = list.size();
        if (!n || (int)list.size() <= n->max_instances) continue;
        bool older_wins = n->adv_flags & 1;     // "kill newest": the older stays; "kill oldest": the newer
        std::sort(list.begin(), list.end(), [&](const Inst& a, const Inst& b) {
            if (a.prio != b.prio) return a.prio > b.prio;
            return older_wins ? a.first < b.first : a.first > b.first;
        });
        for (size_t i = n->max_instances; i < list.size(); i++)
            for (Voice* v : voices)
                if (v->pl == list[i].pl && (kv.first.second == kNoObject || v->obj == kv.first.second) && is_under(v->snd->id, n->id))
                    v->limited = true;
    }
}

static int g_ext_warned = 0;

void Engine::start_sound(const Sound* s, Group* g, uint64_t o, int fade_ms, int fade_curve)
{
    uint32_t plug = s->src.plugin;
    if (plug == 0x00650002 || plug == 0x00640002 || plug == 0x00660002) {   // Silence, Sine, Tone Generator
        std::string why;
        // These banks keep a source plug-in's settings in an FxCustom item whose id is the
        // source id; the sound's own block is empty.
        const std::vector<uint8_t>* params = &s->src.params;
        if (params->empty()) {
            auto f = effects.find(s->src.id);
            if (f != effects.end() && f->second->plugin == plug) params = &f->second->params;
        }
        auto dec = make_generator(plug, params->data(), params->size(), frand(), &why);
        if (!dec) return;
        std::vector<uint32_t> vlimits;
        if (!make_room(s, g, o, &vlimits)) return;
        auto* v = new Voice;
        v->ch = 1; v->rate = dec->rate;
        v->vid = next_voice++;
        v->snd = s;
        auto own = g_node_owner.find(s->id);
        if (own != g_node_owner.end()) v->bank = own->second;
        v->g = g; v->pl = g->pl; v->obj = o; v->media_id = 0;
        v->vlimits = std::move(vlimits);
        if (g->pl && (g->pl->flags & 8)) queue_duration(*g->pl, s->id, 0, dec->total * 1000.f / dec->rate, false);
        v->dec = std::move(dec);
        const PropVal* loop = s->prop(P_Loop);
        v->loops = loop ? loop->i : 1;
        v->start_at = now + std::min(std::max(s->propf(P_InitialDelay, 0.f), 0.f), 10.f);
        if (fade_ms > 0) v->fade = Fade{v->start_at, fade_ms / 1000.0, fade_curve, 0.f, 1.f};
        else v->fade = Fade{0, 0, C_Linear, 1.f, 1.f};
        g->live++;
        if (g->pl) g->pl->voices_started++;
        voices.push_back(v);
        return;
    }
    if ((s->src.plugin & 0xf) != 1) {
        once(g_warned, 0x100000000ull | s->src.plugin, "sound: source plug-in %#x is not played (sound %u)", s->src.plugin, s->id);
        return;
    }
    const uint8_t* data = nullptr; size_t size = 0;
    std::shared_ptr<void> keep;
    const Bank* mb = nullptr;
    const bool external = s->src.plugin == 0x00080001;
    if (external) {
        // An external source: the file comes with the posted event (dialogue: "VO/<cue>.wem").
        const std::string* file = nullptr;
        if (g->pl)
            for (auto& e : g->pl->externals) if (e.first == s->src.id) { file = &e.second; break; }
        if (!file) {
            once(g_warned, 0x900000000ull | s->id, "sound %u: external source %u was posted without a file", s->id, s->src.id);
            return;
        }
        std::string name = *file;
        std::replace(name.begin(), name.end(), '\\', '/');
        std::string f = (!name.empty() && name[0] == '/' && is_file(name)) ? name : find_file(name);
        if (f.empty() && name.find('.') == std::string::npos) f = find_file(name + ".wem");
        if (!f.empty()) keep = map_file(f, &data, &size);
        if (!data) {
            if (g_ext_warned++ < 50) tracef("sound %u: external source file %s not found", s->id, name.c_str());
            return;
        }
    } else if (s->src.stream != 0) {
        std::string f = find_file("Media/" + std::to_string(s->src.id) + ".wem");
        if (f.empty()) f = find_file(std::to_string(s->src.id) + ".wem");
        if (!f.empty()) keep = map_file(f, &data, &size);
    }
    if (!data && !external) {
        auto it = media.find(s->src.id);
        if (it != media.end()) {
            data = it->second.ref.data; size = it->second.ref.size; mb = it->second.bank;
            for (auto& b : banks) if (b.get() == mb) { keep = b; break; }
        }
    }
    if (!data) {
        once(g_warned, 0x200000000ull | s->src.id, "sound: media %u (sound %u) is in no loaded bank and no file", s->src.id, s->id);
        return;
    }
    WemInfo w;
    if (!parse_wem(data, size, w)) {
        once(g_warned, 0x700000000ull | s->src.id, "sound: media %u (sound %u) is not a .wem file", s->src.id, s->id);
        return;
    }
    std::vector<uint32_t> vlimits;
    if (!make_room(s, g, o, &vlimits)) return;
    if (g->pl && (g->pl->flags & 8)) {             // AK_Duration: asked by the dialogue player
        int64_t fr = wem_frames(w);
        queue_duration(*g->pl, s->id, external ? 0 : s->src.id, fr > 0 ? fr * 1000.f / w.rate : 0.f,
                       external || s->src.stream != 0);
    }
    auto* v = new Voice;
    v->ch = std::min(w.channels, 8); v->rate = w.rate;
    v->vid = next_voice++;
    v->snd = s;
    auto own = g_node_owner.find(s->id);
    if (own != g_node_owner.end()) v->bank = own->second;
    v->g = g; v->pl = g->pl; v->obj = o; v->media_id = s->src.id;
    v->media = data; v->media_size = size; v->media_keep = keep; v->media_bank = mb;
    v->vlimits = std::move(vlimits);
    for (const Node* n = s; n; n = n->parent ? node(n->parent) : nullptr) {
        for (auto& r : n->ranges) {
            if (r.id == P_Volume) v->rnd_db += frange(r.lo, r.hi);
            else if (r.id == P_Pitch) v->rnd_cents += frange(r.lo, r.hi);
            else if (r.id == P_LPF) v->rnd_lpf += frange(r.lo, r.hi);
        }
        if (n->type == H_Bus) break;
    }
    const PropVal* loop = s->prop(P_Loop);
    v->loops = loop ? loop->i : 1;
    float delay = s->propf(P_InitialDelay, 0.f);
    v->start_at = now + std::min(std::max(delay, 0.f), 10.f);
    if (fade_ms > 0) v->fade = Fade{v->start_at, fade_ms / 1000.0, fade_curve, 0.f, 1.f};
    else v->fade = Fade{0, 0, C_Linear, 1.f, 1.f};
    g->live++;
    if (g->pl) g->pl->voices_started++;
    voices.push_back(v);
}

void Engine::start_node(uint32_t id, Group* g, uint64_t o, int fade_ms, int fade_curve, int depth)
{
    if (depth > 24) return;
    Node* n = node(id);
    if (!n) { once(g_warned, 0x300000000ull | id, "play: object %u is in no loaded bank", id); return; }
    switch (n->type) {
    case H_Sound:
        start_sound(static_cast<Sound*>(n), g, o, fade_ms, fade_curve);
        break;
    case H_RanSeq: {
        auto* rs = static_cast<RanSeq*>(n);
        if (rs->continuous) {
            Seq* s = new Seq;
            s->parent = g; s->pl = g->pl; s->node = id; s->rs = rs; s->bank = node_owner(id); s->obj = o;
            s->loops_left = rs->loop; s->items_left = (int)rs->playlist.size();
            s->transition_ms = (int)rs->transition_time; s->fade_ms = fade_ms;
            live_groups.insert(s);
            g->live++;
            s->live++;
            s->advance(*this);
            release(s);
        } else {
            int i = pick_child(*rs, o);
            if (i >= 0) start_node(rs->playlist[i].first, g, o, fade_ms, fade_curve, depth + 1);
        }
        break;
    }
    case H_Switch: {
        auto* sw = static_cast<SwitchCntr*>(n);
        uint32_t val = 0;
        if (sw->group_type == 1) { auto it = states.find(sw->group); if (it != states.end()) val = it->second; }
        else val = switch_of(o, sw->group);
        const std::vector<uint32_t>* list = nullptr;
        for (auto& e : sw->switches) if (e.first == val) { list = &e.second; break; }
        if (!list) for (auto& e : sw->switches) if (e.first == sw->def) { list = &e.second; break; }
        if (list) for (uint32_t c : *list) start_node(c, g, o, fade_ms, fade_curve, depth + 1);
        break;
    }
    case H_Layer:
        for (uint32_t c : static_cast<Container*>(n)->children) start_node(c, g, o, fade_ms, fade_curve, depth + 1);
        break;
    case H_MusicSegment: case H_MusicSwitch: case H_MusicRanSeq:
        start_music(n, g, o, fade_ms, fade_curve);
        break;
    default:
        once(g_warned, 0x500000000ull | id, "play: object %u of type %u cannot be played", id, n->type);
        break;
    }
}

void Engine::run_action(const Action& a, Playing* pl, uint64_t o, Group* g)
{
    uint8_t kind = a.type >> 8, scope = a.type & 0xff;
    uint64_t on = (scope & 1) ? o : kNoObject;
    bool all = scope == 0x04 || scope == 0x05 || scope == 0x08 || scope == 0x09;
    switch (kind) {
    case 0x04:
        if (a.probability < 100.f && frand() * 100.f >= a.probability) break;
        start_node(a.target, g, o, a.transition_ms, a.fade_curve);
        break;
    case 0x01:
        stop_target(a.target, on, (scope & 0x08) ? &a.except : nullptr, all, a.transition_ms, a.fade_curve);
        break;
    case 0x02: case 0x03:
        pause_where(a.target, on, all, kind == 0x02);
        break;
    case 0x12:
        if (states[a.group] != a.value_id) { states[a.group] = a.value_id; music_changed(); }
        break;
    case 0x19:
        if (obj(o).switches[a.group] != a.value_id) { obj(o).switches[a.group] = a.value_id; music_changed(); }
        break;
    case 0x13: case 0x14: {
        auto& m = (scope & 1) ? obj(o).rtpc : rtpc_global;
        if (kind == 0x14) { m.erase(a.target); break; }
        float base = a.value_meaning == 2 ? rtpc_value(a.target, on) : 0.f;
        m[a.target] = base + a.value;
        break;
    }
    case 0x06: case 0x07: case 0x08: case 0x09: case 0x0a: case 0x0b: case 0x0c: case 0x0d:
    case 0x0e: case 0x0f: case 0x20: case 0x30:
        if (all) { once(g_warned, 0xa00000000ull | a.id, "action %u: a property change on all objects is not done (kind %#x)", a.id, kind); break; }
        set_mod(a, on);
        break;
    case 0x1e: {                                    // Seek
        double val = a.value + (a.value_hi > a.value_lo ? frange(a.value_lo, a.value_hi) : 0.f);
        uint32_t tgt = a.target;
        seek_where([&](const Voice& v) { return (on == kNoObject || v.obj == on) && (all || is_under(v.snd->id, tgt)); },
                   a.value_meaning != 0, val);
        break;
    }
    case 0x21: {
        auto ev = events.find(a.target);
        if (ev != events.end() && pl)
            for (uint32_t aid : ev->second->actions) {
                auto ac = actions.find(aid);
                if (ac != actions.end() && (ac->second->type >> 8) != 0x21) run_action(*ac->second, pl, o, g);
            }
        break;
    }
    default:
        once(g_warned, 0x600000000ull | kind, "action: kind %#x is not done yet (action %u)", kind, a.id);
        break;
    }
}

// Switch containers set to "continuous validation": when their switch or state changes while
// they play, the children no longer selected stop (with their fade-out) and the newly selected
// ones start (with their fade-in), unless set to continue playing.
void Engine::switches_changed()
{
    struct Key { const SwitchCntr* sw; Group* g; uint64_t obj; };
    std::vector<Key> seen;
    for (Voice* v : voices) {
        if (v->kill || v->stopping) continue;
        const Node* below = nullptr;
        for (const Node* n = v->snd; n; below = n, n = n->parent ? node(n->parent) : nullptr) {
            if (n->type != H_Switch || !below) continue;
            const SwitchCntr* sw = static_cast<const SwitchCntr*>(n);
            if (!sw->continuous) continue;
            uint32_t val = sw->group_type == 1 ? (states.count(sw->group) ? states[sw->group] : 0) : switch_of(v->obj, sw->group);
            const std::vector<uint32_t>* list = nullptr;
            for (auto& e : sw->switches) if (e.first == val) { list = &e.second; break; }
            if (!list) for (auto& e : sw->switches) if (e.first == sw->def) { list = &e.second; break; }
            bool keep = list && std::find(list->begin(), list->end(), below->id) != list->end();
            if (!keep) {
                int fo = 0;
                for (auto& p : sw->params) if (p.node == below->id) fo = p.fade_out;
                uint32_t vid = v->vid;
                stop_where([vid](const Voice& x) { return x.vid == vid; }, [](const Group&, uint64_t) { return false; }, std::max(fo, 10), C_Linear);
            }
            bool known = false;
            for (auto& k : seen) if (k.sw == sw && k.g == v->g && k.obj == v->obj) known = true;
            if (!known) seen.push_back(Key{sw, v->g, v->obj});
        }
    }
    // start what is now selected and not playing yet
    for (auto& k : seen) {
        uint32_t val = k.sw->group_type == 1 ? (states.count(k.sw->group) ? states[k.sw->group] : 0) : switch_of(k.obj, k.sw->group);
        const std::vector<uint32_t>* list = nullptr;
        for (auto& e : k.sw->switches) if (e.first == val) { list = &e.second; break; }
        if (!list) for (auto& e : k.sw->switches) if (e.first == k.sw->def) { list = &e.second; break; }
        if (!list) continue;
        for (uint32_t c : *list) {
            bool playing = false;
            for (Voice* v : voices)
                if (!v->stopping && !v->kill && v->g == k.g && v->obj == k.obj && is_under(v->snd->id, c)) { playing = true; break; }
            if (playing) continue;
            int fi = 0;
            for (auto& p : k.sw->params) if (p.node == c) fi = p.fade_in;
            start_node(c, k.g, k.obj, fi, C_Linear);
        }
    }
}

void Engine::set_mod(const Action& a, uint64_t o)
{
    uint8_t k = a.type >> 8;
    Mods& m = mods[{a.target, o}];
    double d = std::max(a.transition_ms, 0) / 1000.0;
    int c = a.fade_curve;
    float v = a.value + (a.value_hi > a.value_lo ? frange(a.value_lo, a.value_hi) : 0.f);
    auto apply = [&](Ramp& r, bool reset) {
        float target = (reset || a.value_meaning == 0) ? 0.f : a.value_meaning == 2 ? r.to + v : v;
        r.set(target, now, d, c);
    };
    switch (k) {
    case 0x06: m.mute.set(0.f, now, d, c); break;
    case 0x07: m.mute.set(1.f, now, d, c); break;
    case 0x08: case 0x09: apply(m.pitch, k == 0x09); break;
    case 0x0a: case 0x0b: apply(m.vol, k == 0x0b); break;
    case 0x0c: case 0x0d: apply(m.busvol, k == 0x0d); break;
    case 0x0e: case 0x0f: apply(m.lpf, k == 0x0f); break;
    case 0x20: case 0x30: apply(m.hpf, k == 0x30); break;
    default: break;
    }
}

void Engine::seek_where(const std::function<bool(const Voice&)>& match, bool relative, double value)
{
    for (Voice* v : voices) {
        if (v->kill || v->stopping || !match(*v)) continue;
        v->seek_req = true; v->seek_rel = relative; v->seek_val = value;
    }
}

uint32_t Engine::post_event(uint32_t event, uint64_t o, uint32_t flags, void* cookie, uint32_t forced_id,
                            std::vector<std::pair<uint32_t, std::string>>* externals)
{
    auto ev = events.find(event);
    if (ev == events.end()) { tracef("post %u on %llu: no such event in the loaded banks", event, (unsigned long long)o); return 0; }
    Playing* p = new Playing;
    if (externals) p->externals = std::move(*externals);
    p->pl = p;
    p->id = forced_id ? forced_id : next_playing++;
    if (next_playing == 0) next_playing = 1;
    p->event = event; p->obj = o; p->flags = flags; p->cookie = cookie; p->t0 = now;
    p->live = 1;
    playing[p->id] = p;
    obj(o);
    // The game's events often list a Seek before the Play it is meant for (a loop that starts
    // at a random point): seeks without a delay run after the event's other actions.
    std::vector<const Action*> seeks;
    for (uint32_t aid : ev->second->actions) {
        auto it = actions.find(aid);
        if (it == actions.end()) continue;
        const Action& a = *it->second;
        float delay = a.delay_ms + (a.delay_rnd_hi > a.delay_rnd_lo ? frange(a.delay_rnd_lo, a.delay_rnd_hi) : 0.f);
        if (delay > 0) {
            Action copy = a;
            add_timer(delay / 1000.0, p, o, (a.type >> 8) == 0x04 ? a.target : 0,
                      [copy, p, o](Engine& e) { e.run_action(copy, p, o, p); });
        } else if ((a.type >> 8) == 0x1e) {
            seeks.push_back(&a);
        } else {
            run_action(a, p, o, p);
        }
    }
    for (const Action* a : seeks) run_action(*a, p, o, p);
    uint32_t id = p->id;
    int started = p->voices_started;
    tracef("post %u on %llu -> playing %u, %d voices%s%s%s", event, (unsigned long long)o, id, started,
           p->live > 1 ? "" : " (ended)", p->externals.empty() ? "" : ", external ",
           p->externals.empty() ? "" : p->externals[0].second.c_str());
    release(p);
    return id;
}

// ---------------------------------------------------------------- stop / pause
void Engine::stop_where(const std::function<bool(const Voice&)>& vm, const std::function<bool(const Group&, uint64_t)>& gm,
                        int fade_ms, int curve)
{
    for (Group* s : live_groups) if (gm(*s, s->object())) { s->stopped = true; s->on_stop(*this); }
    for (auto& t : timers)
        if (!t.cancelled && t.g && gm(*t.g, t.obj) && (t.node || t.g->stopped)) t.cancelled = true;
    for (Voice* v : voices) {
        if (v->kill || !vm(*v)) continue;
        double dur = std::max(fade_ms, 10) / 1000.0;
        if (v->stopping && v->fade.t0 + v->fade.dur <= now + dur) continue;
        float cur = 1.f;
        if (v->fade.dur > 0) {
            float t = (float)((now - v->fade.t0) / v->fade.dur);
            cur = v->fade.from + (v->fade.to - v->fade.from) * fade_shape(v->fade.curve, std::min(std::max(t, 0.f), 1.f));
        } else cur = v->fade.to;
        v->stopping = true;
        v->fade = Fade{now, dur, curve, cur, 0.f};
        if (now < v->start_at) v->kill = true;      // not started yet
    }
}

void Engine::stop_target(uint32_t target, uint64_t o, const std::vector<std::pair<uint32_t, bool>>* except,
                         bool all, int fade_ms, int curve)
{
    auto excepted = [&](uint32_t id) {
        if (!except) return false;
        for (auto& e : *except) if (!e.second && is_under(id, e.first)) return true;
        return false;
    };
    auto hit = [&](uint32_t id, uint64_t ob) {
        if (o != kNoObject && ob != o) return false;
        return all ? !excepted(id) : is_under(id, target);
    };
    stop_where([&](const Voice& v) { return hit(v.snd->id, v.obj); },
               [&](const Group& g, uint64_t ob) { return g.node ? hit(g.node, ob) : false; }, fade_ms, curve);
    // delayed starts of the target
    for (auto& t : timers)
        if (!t.cancelled && t.node && hit(t.node, t.obj)) t.cancelled = true;
}

void Engine::stop_playing(uint32_t pid, int fade_ms, int curve)
{
    for (auto& t : timers) if (!t.cancelled && t.g && t.g->pl && t.g->pl->id == pid) t.cancelled = true;
    stop_where([&](const Voice& v) { return v.pl && v.pl->id == pid; },
               [&](const Group& g, uint64_t) { return g.pl && g.pl->id == pid; }, fade_ms, curve);
}

void Engine::stop_all(uint64_t o)
{
    for (auto& t : timers) if (!t.cancelled && (o == kNoObject || t.obj == o)) t.cancelled = true;
    stop_where([&](const Voice& v) { return o == kNoObject || v.obj == o; },
               [&](const Group&, uint64_t ob) { return o == kNoObject || ob == o; }, 10, C_Linear);
}

void Engine::pause_where(uint32_t target, uint64_t o, bool all, bool pause, uint32_t pid, uint32_t event)
{
    for (Voice* v : voices) {
        if (o != kNoObject && v->obj != o) continue;
        if (pid && (!v->pl || v->pl->id != pid)) continue;
        if (event && (!v->pl || v->pl->event != event)) continue;
        if (!all && target && !is_under(v->snd->id, target)) continue;
        v->paused = pause;
    }
}

}  // namespace mse
