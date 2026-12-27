// MouseDroid sound engine: interactive music.
//
// A played music object (segment, playlist container or switch container) becomes a MusicCtx.
// It walks its playlists and its switch tree to find the next segment, and plays segments one
// after the other with each one's entry cue on the previous one's exit cue; what a segment has
// after its exit cue (its tail) plays on under the next one. Every clip of a segment's tracks
// is a voice scheduled at its exact start time, so tracks and segments join without a gap.
// When a state or switch changes the selection of a switch container, the container's
// transition rule says when (now, the next beat, bar, grid line, cue, or the exit cue), how the
// current segment fades out, where the new one starts (its entry cue or the same position) and
// how it fades in, and whether a transition segment plays between them.
//
// Own code. The meaning of the fields comes from reading wwiser's renderer (no code taken; wwiser
// has no licence) and from the game's banks: the entry and exit cues have fixed ids, a clip's
// source sits at play_at and is heard from play_at + begin_trim to play_at + src_duration +
// end_trim. Not done: stingers, music callbacks (beat, bar, cue), switch tracks changing while
// they play, "last exit position" entry (played from the entry cue), playlist jumps, the
// weighted tree mode (the game uses best match only), pausing the music's timeline.
#include "engine.h"
#include "util.h"
#include <algorithm>
#include <cmath>

namespace mse {

static std::set<MusicCtx*> g_music;
static int g_logged = 0;
static const int kLogMax = 600;

static uint64_t g_mrng = 0x2545f4914f6cdd1dull;
static float mrand()        // [0, 1)
{
    g_mrng ^= g_mrng << 13; g_mrng ^= g_mrng >> 7; g_mrng ^= g_mrng << 17;
    return (float)((g_mrng >> 40) & 0xffffff) / 16777216.f;
}

uint64_t SegPlay::object() const { return ctx ? ctx->obj : 0; }

void SegPlay::on_empty(Engine& e)
{
    MusicCtx* m = ctx;
    if (m->cur == this) m->cur = nullptr;
    if (m->planned == this) m->planned = nullptr;
    e.live_groups.erase(this);
    delete this;
    if (m->stopped && m->holding) { m->holding = false; e.release(m); }
    e.release(m);
}

void MusicCtx::on_empty(Engine& e)
{
    Group* p = parent;
    if (g_logged++ < kLogMax) tracef("music %u: ended", node);
    g_music.erase(this);
    e.live_groups.erase(this);
    delete this;
    e.release(p);
}

// Stopped while it waits for a switch, no segment is left whose end would end the music as well.
// Its own reference goes over to a timer, which ends it with the next block: here stop_where is
// still going through live_groups.
void MusicCtx::on_stop(Engine& e)
{
    if (!holding || cur || planned) return;
    holding = false;
    e.add_timer(0, this, obj, 0, [](Engine&) {});
    live--;
}

// A switch container on the way down selects nothing (yet): the music waits, silent, for a
// state or switch that makes it select something, as Wwise's does.
static bool waiting(const MusicCtx& m)
{
    for (auto& lv : m.stack) if (lv.node->type == H_MusicSwitch && !lv.child) return true;
    return false;
}

// ---------------------------------------------------------------- choosing what plays
uint32_t Engine::music_select(const MusicSwitch& sw, uint64_t o) const
{
    if (sw.tree.empty()) return 0;
    size_t depth = sw.args.size();
    std::vector<uint32_t> vals(depth);
    for (size_t i = 0; i < depth; i++) {
        if (sw.args[i].second == 1) { auto it = states.find(sw.args[i].first); vals[i] = it == states.end() ? 0 : it->second; }
        else vals[i] = switch_of(o, sw.args[i].first);
    }
    // Best match: at each level the child keyed by the argument's value, else the default (key
    // 0); a path that leads nowhere falls back to the default at the level above.
    std::function<uint32_t(size_t, size_t)> match = [&](size_t idx, size_t level) -> uint32_t {
        const auto& tn = sw.tree[idx];
        if (level == depth) return tn.v;
        size_t ci = tn.v & 0xffff, cnt = tn.v >> 16;
        if (cnt == 0 || ci + cnt > sw.tree.size() || ci <= idx) return 0;
        for (size_t k = ci; k < ci + cnt; k++)
            if (vals[level] != 0 && sw.tree[k].key == vals[level]) { uint32_t r = match(k, level + 1); if (r) return r; }
        for (size_t k = ci; k < ci + cnt; k++)
            if (sw.tree[k].key == 0) { uint32_t r = match(k, level + 1); if (r) return r; }
        return 0;
    };
    return match(0, 0);
}

static int pick_random(const PlaylistItem& it, MusicCtx::ItemState& s)
{
    int n = (int)it.children.size();
    std::vector<int> cand;
    for (int i = 0; i < n; i++)
        if (std::find(s.hist.begin(), s.hist.end(), i) == s.hist.end()) cand.push_back(i);
    if (cand.empty()) for (int i = 0; i < n; i++) cand.push_back(i);
    double sum = 0;
    for (int i : cand) sum += it.use_weight ? it.children[i].weight : 1;
    int chosen = cand.back();
    if (sum > 0) {
        double r = mrand() * sum;
        for (int i : cand) { r -= it.use_weight ? it.children[i].weight : 1; if (r < 0) { chosen = i; break; } }
    }
    s.hist.push_back(chosen);
    while ((int)s.hist.size() > std::min<int>(it.avoid_repeat, n - 1)) s.hist.pop_front();
    return chosen;
}

// The next segment of a playlist item, 0 when it has played out (it then starts afresh).
static uint32_t walk(const PlaylistItem& it, std::map<const PlaylistItem*, MusicCtx::ItemState>& st, int depth)
{
    if (depth > 40) return 0;
    MusicCtx::ItemState& s = st[&it];
    if (it.children.empty()) {
        if (!it.segment) return 0;
        if (it.loop != 0 && s.count >= it.loop) { s.count = 0; return 0; }
        s.count++;
        return it.segment;
    }
    int n = (int)it.children.size();
    bool step = it.type == 1 || it.type == 3, random = it.type == 2 || it.type == 3;
    for (int guard = 0; guard < 4 * n + 8; guard++) {
        if (s.cur >= 0) {
            uint32_t r = walk(it.children[s.cur], st, depth + 1);
            if (r) return r;
            s.cur = -1;
        }
        if (s.picked >= (step ? 1 : n)) {
            s.picked = 0;
            s.loops_done++;
            if (it.loop != 0 && s.loops_done >= it.loop) { s.loops_done = 0; s.pos = 0; return 0; }
        }
        if (random) s.cur = pick_random(it, s);
        else { s.cur = s.pos % n; s.pos = (s.pos + 1) % n; }
        s.picked++;
    }
    return 0;
}

uint32_t Engine::music_next_segment(MusicCtx& m, size_t L)
{
    if (L >= m.stack.size() || L > 16) return 0;
    const Node* n = m.stack[L].node;
    switch (n->type) {
    case H_MusicSegment:
        if (m.stack[L].done) return 0;
        m.stack[L].done = true;
        return n->id;
    case H_MusicRanSeq: {
        uint32_t s = walk(static_cast<const MusicRanSeq*>(n)->root, m.stack[L].items, 0);
        const Node* sn = s ? node(s) : nullptr;
        if (s && (!sn || sn->type != H_MusicSegment)) {
            if (g_logged++ < kLogMax) tracef("music %u: playlist item %u is not a loaded segment", m.node, s);
            return 0;
        }
        return s;
    }
    case H_MusicSwitch: {
        if (!m.stack[L].child) {
            uint32_t c = music_select(*static_cast<const MusicSwitch*>(n), m.obj);
            const Node* cn = c ? node(c) : nullptr;
            if (!cn) {
                if (c && g_logged++ < kLogMax) tracef("music %u: switch %u selects %u, which is not loaded", m.node, n->id, c);
                m.stack.resize(L + 1);
                return 0;
            }
            m.stack[L].child = c;
            m.stack.resize(L + 1);
            MusicCtx::Level lv; lv.node = cn; lv.bank = node_owner(c);
            m.stack.push_back(lv);
        }
        return music_next_segment(m, L + 1);
    }
    default:
        return 0;
    }
}

// ---------------------------------------------------------------- playing segments
static void start_track(Engine& e, MusicCtx& m, SegPlay* sp, const Track* t, double from, const MusicFade* fade_in, double fade_at)
{
    uint32_t sub = 0, subs = std::max<uint32_t>(1, t->subtracks);
    switch (t->track_type) {
    case 1: sub = std::min<uint32_t>((uint32_t)(mrand() * subs), subs - 1); break;
    case 2: sub = (uint32_t)(m.seq_tracks[t->id]++ % subs); break;
    case 3: {
        uint32_t val;
        if (t->sw_group_type == 1) { auto it = e.states.find(t->sw_group); val = it == e.states.end() ? 0 : it->second; }
        else val = e.switch_of(m.obj, t->sw_group);
        auto f = std::find(t->sw_assoc.begin(), t->sw_assoc.end(), val);
        if (f == t->sw_assoc.end()) f = std::find(t->sw_assoc.begin(), t->sw_assoc.end(), t->sw_default);
        if (f == t->sw_assoc.end()) return;           // no sub-track for this value: silent
        sub = (uint32_t)(f - t->sw_assoc.begin());
        break;
    }
    default: break;
    }
    for (size_t ci = 0; ci < t->clips.size(); ci++) {
        const Clip& c = t->clips[ci];
        if (c.sub != sub || c.src_duration <= 0) continue;
        double cs = c.play_at + c.begin_trim, ce = c.play_at + c.src_duration + c.end_trim;
        if (ce <= cs || ce <= from) continue;
        double st = std::max(cs, from);
        const Source* src = nullptr;
        for (auto& s : t->sources) if (s.id == c.source) { src = &s; break; }
        if (!src) continue;
        const uint8_t* data; size_t size; std::shared_ptr<void> keep; const Bank* mb;
        if (!e.media_for(*src, &data, &size, &keep, &mb)) {
            if (g_logged++ < kLogMax) tracef("music: media %u (track %u) is in no loaded bank and no file", src->id, t->id);
            continue;
        }
        WemInfo w;
        if (!parse_wem(data, size, w)) continue;
        auto* v = new Voice;
        v->ch = std::min(w.channels, 8); v->rate = w.rate;
        v->vid = e.next_voice++;
        v->snd = t; v->bank = e.node_owner(t->id);
        v->g = sp; v->pl = sp->pl; v->obj = m.obj; v->media_id = src->id;
        v->media = data; v->media_size = size; v->media_keep = keep; v->media_bank = mb;
        v->music = true;
        double src_ms = fmod(st - c.play_at, c.src_duration);
        if (src_ms < 0) src_ms += c.src_duration;
        v->start_at = sp->t0 + st / 1000.0;
        v->start_offset = (int64_t)(src_ms * w.rate / 1000.0);
        v->frames_left = (int64_t)((ce - st) * w.rate / 1000.0);
        if (v->start_at < e.now) {                       // late (a destination's pre-entry): joins in step
            int64_t late = (int64_t)((e.now - v->start_at) * w.rate);
            v->start_offset += late; v->frames_left -= late; v->start_at = e.now;
            int64_t total = (int64_t)(c.src_duration * w.rate / 1000.0);
            if (total > 0) v->start_offset %= total;
        }
        if (v->frames_left <= 0) { delete v; continue; }
        v->loops = (ce - c.play_at > c.src_duration + 1.0) ? 0 : 1;   // a clip longer than its source repeats it
        for (auto& ca : t->autos) if (ca.clip == ci) v->autos.push_back(&ca);
        v->clip_t0 = sp->t0 + cs / 1000.0;
        if (fade_in && fade_in->time > 0)
            v->fade = Fade{fade_at + fade_in->offset / 1000.0, fade_in->time / 1000.0, fade_in->curve, 0.f, 1.f};
        else v->fade = Fade{0, 0, C_Linear, 1.f, 1.f};
        sp->live++;
        e.voices.push_back(v);
    }
}

SegPlay* Engine::music_play_segment(MusicCtx& m, uint32_t seg_id, double entry_at, bool pre_entry, double from_ms,
                                    const MusicFade* fade_in, double fade_at)
{
    const Node* n = node(seg_id);
    if (!n || n->type != H_MusicSegment) return nullptr;
    // runaway guard: segments with no length would follow each other every block
    if (now - m.window_t > 1.0) { m.window_t = now; m.segments_planned = 0; }
    if (++m.segments_planned > 40) {
        if (g_logged++ < kLogMax) tracef("music %u: more than 40 segments in a second, stopped", m.node);
        m.stopped = true;
        return nullptr;
    }
    auto* seg = static_cast<const Segment*>(n);
    auto* sp = new SegPlay;
    sp->ctx = &m; sp->parent = &m; sp->pl = m.pl; sp->node = seg_id; sp->seg = seg; sp->bank = node_owner(seg_id);
    sp->t0 = entry_at - seg->entry / 1000.0;
    m.live++;
    live_groups.insert(sp);
    double from = from_ms >= 0 ? from_ms : (pre_entry ? 0.0 : seg->entry);
    // It lasts at least to its end, voices or not (an empty segment still keeps the time).
    double end_t = sp->t0 + std::max(seg->duration, seg->exit) / 1000.0;
    add_timer(std::max(0.0, end_t - now), sp, m.obj, 0, [](Engine&) {});
    for (uint32_t c : seg->children) {
        const Node* tn = node(c);
        if (tn && tn->type == H_MusicTrack) start_track(*this, m, sp, static_cast<const Track*>(tn), from, fade_in, fade_at >= 0 ? fade_at : entry_at);
    }
    if (g_logged++ < kLogMax)
        tracef("music %u: segment %u, entry at %.3f (now %.3f), from %.0f ms, %d voices, exit after %.2f s", m.node, seg_id,
               entry_at, now, from, sp->live - 1, (seg->exit - seg->entry) / 1000.0);
    return sp;
}

void Engine::music_plan_next(MusicCtx& m)
{
    if (!m.cur || m.stopped) return;
    uint32_t seg = music_next_segment(m, 0);
    if (!seg) {
        if (m.holding && !waiting(m)) { m.holding = false; release(&m); }   // ends when the current segment ends
        return;
    }
    double exit_t = std::max(now, m.cur->t0 + m.cur->seg->exit / 1000.0);
    SegPlay* sp = music_play_segment(m, seg, exit_t, true, -1, nullptr);
    if (!sp) {
        if (m.holding) { m.holding = false; release(&m); }
        return;
    }
    m.planned = sp;
    uint32_t gen = ++m.gen;
    MusicCtx* mp = &m;
    add_timer(exit_t - now, &m, m.obj, 0, [mp, sp, gen](Engine& e) {
        if (mp->gen != gen || mp->planned != sp) return;
        mp->cur = sp; mp->planned = nullptr;
        e.music_plan_next(*mp);
    });
}

void Engine::music_end_segment(MusicCtx& m, SegPlay* sp, double at, const MusicFade& fade)
{
    double start = std::max(now, at + fade.offset / 1000.0);
    int ms = std::max(fade.time, 10);
    int curve = fade.curve;
    add_timer(start - now, &m, m.obj, 0, [sp, ms, curve](Engine& e) {
        if (!e.live_groups.count(sp)) return;            // already over
        e.stop_where([sp](const Voice& v) { return v.g == sp; }, [sp](const Group& g, uint64_t) { return &g == sp; }, ms, curve);
    });
}

void Engine::start_music(const Node* n, Group* g, uint64_t o, int fade_ms, int fade_curve)
{
    auto* m = new MusicCtx;
    m->parent = g; m->pl = g->pl; m->node = n->id; m->obj = o;
    g->live++;
    m->live = 1;                                         // its own reference (holding)
    m->window_t = now;
    live_groups.insert(m);
    g_music.insert(m);
    MusicCtx::Level lv; lv.node = n; lv.bank = node_owner(n->id);
    m->stack.push_back(lv);
    uint32_t seg = music_next_segment(*m, 0);
    MusicFade f; f.time = fade_ms; f.curve = (uint8_t)fade_curve;
    SegPlay* sp = seg ? music_play_segment(*m, seg, now, false, -1, fade_ms > 0 ? &f : nullptr) : nullptr;
    if (g_logged++ < kLogMax) tracef("music %u: played on %llu, first segment %u%s", n->id, (unsigned long long)o, seg,
                                     !sp && waiting(*m) ? " (a switch selects nothing yet: waits)" : "");
    if (!sp) { if (!waiting(*m)) { m->holding = false; release(m); } return; }
    m->cur = sp;
    music_plan_next(*m);
}

// ---------------------------------------------------------------- transitions
static const MusicRule* pick_rule(const std::vector<MusicRule>& rules, uint32_t src_child, uint32_t src_seg, uint32_t dst)
{
    auto has = [](const std::vector<uint32_t>& l, uint32_t id) -> int {
        for (uint32_t x : l) if (id && x == id) return 2;
        for (uint32_t x : l) if (x == 0xffffffffu) return 1;
        return 0;
    };
    const MusicRule* best = nullptr;
    int best_score = -1;
    for (auto& r : rules) {
        int a = std::max(has(r.src, src_child), has(r.src, src_seg)), b = has(r.dst, dst);
        if (!a || !b) continue;
        int score = a * 3 + b;
        if (score >= best_score) { best = &r; best_score = score; }     // later rules win a tie
    }
    return best;
}

void Engine::music_transition(MusicCtx& m, size_t L, uint32_t newc)
{
    const auto* tn = static_cast<const TransNode*>(m.stack[L].node);
    uint32_t oldc = m.stack[L].child;
    SegPlay* c = m.cur;
    static const MusicRule kDefault = [] { MusicRule r; r.sync = MS_ExitMarker; return r; }();
    const MusicRule* rule = pick_rule(tn->rules, oldc, c ? c->node : 0, newc);
    if (!rule) rule = &kDefault;
    double tt = now;
    bool at_exit = false;
    if (c) {
        const Segment* s = c->seg;
        double entry_t = c->t0 + s->entry / 1000.0, exit_t = c->t0 + s->exit / 1000.0;
        double pos = (now - entry_t) * 1000.0;               // ms from the entry cue
        auto grid = [&](double period, double offset) {
            if (period <= 0) return exit_t;
            double k = std::max(0.0, ceil((pos - offset) / period - 1e-6));
            return entry_t + (offset + k * period) / 1000.0;
        };
        switch (rule->sync) {
        case MS_Immediate: tt = now; break;
        case MS_NextGrid: tt = grid(s->grid_period, s->grid_offset); break;
        case MS_NextBar: tt = grid(s->bar_ms(), 0); break;
        case MS_NextBeat: tt = grid(s->beat_ms(), 0); break;
        case MS_NextMarker: case MS_NextUserMarker:
            tt = exit_t;
            for (double mk : s->user_markers) { double t = c->t0 + mk / 1000.0; if (t >= now) { tt = t; break; } }
            break;
        default: tt = exit_t; break;                          // exit cue (and the rarer kinds)
        }
        tt = std::min(std::max(tt, now), std::max(now, exit_t));
        at_exit = fabs(tt - exit_t) < 1e-4;
    }
    if (g_logged++ < kLogMax)
        tracef("music %u: switch %u: %u -> %u, sync %u at %.3f (now %.3f), fade out %d ms, fade in %d ms%s", m.node,
               tn->id, oldc, newc, rule->sync, tt, now, rule->src_fade.time, rule->dst_fade.time,
               rule->has_trans ? ", with a transition segment" : "");
    // what was lined up goes; the current segment ends at the sync point (or plays its tail)
    if (m.planned) {
        SegPlay* p = m.planned;
        stop_where([p](const Voice& v) { return v.g == p; }, [p](const Group& g, uint64_t) { return &g == p; }, 10, C_Linear);
        m.planned = nullptr;
    }
    m.gen++;
    if (c && !(at_exit && rule->post_exit)) music_end_segment(m, c, tt, rule->src_fade);
    // the switch now plays its new child
    m.stack.resize(L + 1);
    m.stack[L].child = newc;
    MusicCtx::Level lv; lv.node = node(newc); lv.bank = node_owner(newc);
    if (!lv.node) return;
    m.stack.push_back(lv);
    SegPlay* sp = nullptr;
    if (rule->has_trans && node(rule->trans_seg)) {
        sp = music_play_segment(m, rule->trans_seg, tt, rule->trans_pre, -1, &rule->trans_in);
    } else {
        uint32_t first = music_next_segment(m, L + 1);
        const Node* fn = first ? node(first) : nullptr;
        if (fn && fn->type == H_MusicSegment) {
            const Segment* ns = static_cast<const Segment*>(fn);
            if (rule->entry_type == 1 && c) {                 // same time: from the current position
                double pos = (tt - c->t0) * 1000.0;
                sp = music_play_segment(m, first, tt - (pos - ns->entry) / 1000.0, true, pos, &rule->dst_fade, tt);
            } else {
                sp = music_play_segment(m, first, tt, rule->pre_entry, -1, &rule->dst_fade);
            }
        }
    }
    if (!sp) {                                                // nothing to go to: ends with the current one
        if (m.holding && !waiting(m)) { m.holding = false; release(&m); }
        return;
    }
    // it becomes the current segment at the sync point
    m.planned = sp;
    uint32_t gen = ++m.gen;
    MusicCtx* mp = &m;
    add_timer(tt - now, &m, m.obj, 0, [mp, sp, gen](Engine& e) {
        if (mp->gen != gen || mp->planned != sp) return;
        mp->cur = sp; mp->planned = nullptr;
        e.music_plan_next(*mp);
    });
}

void Engine::music_changed()
{
    switches_changed();
    std::vector<MusicCtx*> list(g_music.begin(), g_music.end());
    for (MusicCtx* m : list) {
        if (!g_music.count(m) || m->stopped) continue;
        for (size_t L = 0; L < m->stack.size(); L++) {
            const Node* n = m->stack[L].node;
            if (n->type != H_MusicSwitch) continue;
            uint32_t nc = music_select(*static_cast<const MusicSwitch*>(n), m->obj);
            if (nc && nc != m->stack[L].child) { music_transition(*m, L, nc); break; }
        }
    }
}

}  // namespace mse
