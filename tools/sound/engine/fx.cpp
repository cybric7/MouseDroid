// MouseDroid sound engine: effects on aux buses. Own code.
//
// Reverb: a feedback delay network of 8 lines (Householder feedback), after a pre-delay and a
// chain of input all-passes (diffusion), with a one-pole low-pass in each line so that high
// frequencies die away faster (HF damping), a handful of early reflections, a stereo width, and
// RoomVerb's three tone filters (low shelf / peaking / high shelf, RBJ biquads) on the early
// reflections and/or the tail. Driven by the RoomVerb settings the banks store (field order as
// wwiser lists it): decay time, HF damping, diffusion, stereo width, the filters, front / dry /
// early reflection / reverb levels, pre-delay, room size, density. Matrix Reverb's settings
// (reverb time, HF ratio, dry and wet levels, pre-delay) drive the same network.
//
// Stereo delay: two delay lines with feedback and cross-feed (Stereo Delay's settings).
#include "fx.h"
#include "util.h"
#include <algorithm>
#include <cmath>
#include <vector>

namespace mse {

namespace {

struct Delay {
    std::vector<float> b; size_t w = 0;
    void init(size_t n) { b.assign(std::max<size_t>(n, 1), 0.f); w = 0; }
    float read(size_t d) const { return b[(w + b.size() - std::min(d, b.size() - 1)) % b.size()]; }   // d samples ago (d >= 1)
    void write(float x) { b[w] = x; w = (w + 1) % b.size(); }
};

struct Allpass {
    Delay d; float g = 0.5f;
    float run(float x) { float y = d.read(d.b.size()); float v = x + g * y; d.write(v); return y - g * v; }
};

struct Biquad {
    float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0, z1 = 0, z2 = 0;
    // more RBJ shapes. kind: 0 low-pass, 1 high-pass, 2 band-pass, 3 notch
    void set_pass(int kind, float f, float q, float rate)
    {
        float w = 6.2831853f * std::min(std::max(f, 10.f), rate * 0.45f) / rate, cw = cosf(w), sw = sinf(w);
        float alpha = sw / (2.f * std::max(q, 0.05f)), a0 = 1 + alpha;
        switch (kind) {
        case 0: b0 = (1 - cw) / 2; b1 = 1 - cw; b2 = (1 - cw) / 2; break;
        case 1: b0 = (1 + cw) / 2; b1 = -(1 + cw); b2 = (1 + cw) / 2; break;
        case 2: b0 = alpha; b1 = 0; b2 = -alpha; break;
        default: b0 = 1; b1 = -2 * cw; b2 = 1; break;
        }
        a1 = -2 * cw; a2 = 1 - alpha;
        b0 /= a0; b1 /= a0; b2 /= a0; a1 /= a0; a2 /= a0;
    }
    // RBJ cookbook shelves and peak. type 0 low shelf, 1 peaking, 2 high shelf
    void set(int type, float gain_db, float f, float q, float rate)
    {
        float A = powf(10.f, gain_db / 40.f), w = 6.2831853f * std::min(f, rate * 0.45f) / rate;
        float cw = cosf(w), sw = sinf(w), alpha = sw / (2.f * std::max(q, 0.05f));
        float a0;
        if (type == 1) {
            b0 = 1 + alpha * A; b1 = -2 * cw; b2 = 1 - alpha * A; a0 = 1 + alpha / A; a1 = -2 * cw; a2 = 1 - alpha / A;
        } else {
            float sa = 2 * sqrtf(A) * alpha, s = type == 0 ? 1.f : -1.f;
            b0 = A * ((A + 1) - s * (A - 1) * cw + sa);
            b1 = s * 2 * A * ((A - 1) - s * (A + 1) * cw);
            b2 = A * ((A + 1) - s * (A - 1) * cw - sa);
            a0 = (A + 1) + s * (A - 1) * cw + sa;
            a1 = -s * 2 * ((A - 1) + s * (A + 1) * cw);
            a2 = (A + 1) + s * (A - 1) * cw - sa;
        }
        b0 /= a0; b1 /= a0; b2 /= a0; a1 /= a0; a2 /= a0;
    }
    float run(float x) { float y = b0 * x + z1; z1 = b1 * x - a1 * y + z2; z2 = b2 * x - a2 * y; return y; }
};

struct ReverbSettings {
    float decay = 1.5f, hf_damping = 3.f, diffusion = 70.f, width = 180.f;
    float front_db = 0, dry_db = -96.3f, er_db = -12.f, reverb_db = -10.f;
    float predelay_ms = 20.f, size = 40.f, density = 70.f;
    bool er = true, tone = false;
    struct Tone { int pos = 0, curve = 1; float gain = 0, freq = 1000, q = 1; } tones[3];
};

struct Reverb : AuxFx {
    static const int N = 8;
    int rate;
    ReverbSettings s;
    Delay pre;
    Allpass diff[4];
    Delay line[N];
    size_t len[N];
    float g[N], lp_a[N], lp_z[N] = {};
    Delay er_line;
    size_t er_tap[6]; float er_gain[6];
    float wet, ergain, dry, wmain, wcross;
    Biquad tone_er[3][2], tone_rev[3][2];

    Reverb(const ReverbSettings& set, int r) : rate(r), s(set)
    {
        tail = std::min(12.0, (double)s.decay * 1.3 + s.predelay_ms / 1000.0);
        pre.init((size_t)(std::min(std::max(s.predelay_ms, 0.f), 500.f) * rate / 1000) + 2);
        static const float ap_ms[4] = {4.77f, 3.59f, 12.73f, 9.31f};
        float dg = 0.25f + 0.45f * std::min(std::max(s.diffusion, 0.f), 100.f) / 100.f;
        for (int i = 0; i < 4; i++) { diff[i].d.init((size_t)(ap_ms[i] * rate / 1000)); diff[i].g = dg; }
        static const float base_ms[N] = {29.7f, 37.1f, 41.1f, 43.7f, 53.3f, 59.9f, 67.7f, 73.1f};
        float scale = 0.45f + 1.4f * std::min(std::max(s.size, 0.f), 100.f) / 100.f;
        float spread = 0.75f + 0.5f * std::min(std::max(s.density, 0.f), 100.f) / 100.f;
        float decay = std::max(s.decay, 0.1f), hf = std::min(std::max(s.hf_damping, 0.5f), 10.f);
        for (int i = 0; i < N; i++) {
            float ms = base_ms[i] * scale * (i % 2 ? spread : 1.f);
            len[i] = std::max<size_t>(8, (size_t)(ms * rate / 1000));
            line[i].init(len[i] + 1);
            g[i] = powf(10.f, -3.f * (float)len[i] / (decay * rate));       // -60 dB after the decay time
            // the loop's low-pass: the top of the spectrum loses hf times as much per pass
            float r = powf(g[i], hf - 1.f);
            lp_a[i] = std::min(1.f, std::max(0.02f, 2.f * r / (1.f + r)));
        }
        // early reflections: six taps spread by the room's size
        er_line.init((size_t)(0.2f * rate));
        for (int k = 0; k < 6; k++) {
            float ms = (3.f + 9.f * scale) * (k + 1) * (1.f + 0.13f * (k % 3));
            er_tap[k] = std::min<size_t>((size_t)(ms * rate / 1000) + 1, er_line.b.size() - 1);
            er_gain[k] = powf(0.78f, (float)k);
        }
        float front = db_to_lin(s.front_db);
        wet = db_to_lin(s.reverb_db) * front * 0.5f;
        ergain = s.er ? db_to_lin(s.er_db) * front * 0.45f : 0.f;
        dry = db_to_lin(s.dry_db);
        float w = std::min(std::max(s.width, 0.f), 180.f) / 180.f;
        wmain = 0.5f + 0.5f * w; wcross = 0.5f - 0.5f * w;
        if (s.tone)
            for (int k = 0; k < 3; k++)
                for (int c = 0; c < 2; c++) {
                    const auto& t = s.tones[k];
                    tone_er[k][c].set(t.curve, (t.pos == 1 || t.pos == 3) ? t.gain : 0.f, t.freq, t.q, (float)rate);
                    tone_rev[k][c].set(t.curve, (t.pos == 2 || t.pos == 3) ? t.gain : 0.f, t.freq, t.q, (float)rate);
                }
    }

    void process(const float* in, float* out, int frames) override
    {
        const float inj = 1.f / sqrtf((float)N);
        for (int i = 0; i < frames; i++) {
            float L = in[2 * i], R = in[2 * i + 1];
            float m = 0.5f * (L + R);
            pre.write(m);
            float x = pre.read(pre.b.size() - 1);
            // early reflections
            er_line.write(x);
            float eL = 0, eR = 0;
            for (int k = 0; k < 6; k++) { float t = er_line.read(er_tap[k]) * er_gain[k]; if (k & 1) eR += t; else eL += t; }
            // diffusion
            for (auto& a : diff) x = a.run(x);
            // the network
            float z[N], sum = 0;
            for (int n = 0; n < N; n++) {
                float y = line[n].read(len[n]);
                lp_z[n] += lp_a[n] * (y - lp_z[n]);
                z[n] = lp_z[n];
                sum += z[n];
            }
            float h = sum * (2.f / N);
            float rL = 0, rR = 0;
            for (int n = 0; n < N; n++) {
                line[n].write(x * inj * ((n & 2) ? -1.f : 1.f) + g[n] * (z[n] - h));
                if (n & 1) rR += z[n]; else rL += z[n];
            }
            float oL = rL * wet, oR = rR * wet, qL = eL * ergain, qR = eR * ergain;
            if (s.tone)
                for (int k = 0; k < 3; k++) {
                    oL = tone_rev[k][0].run(oL); oR = tone_rev[k][1].run(oR);
                    qL = tone_er[k][0].run(qL); qR = tone_er[k][1].run(qR);
                }
            float tL = oL + qL, tR = oR + qR;
            out[2 * i] = tL * wmain + tR * wcross + L * dry;
            out[2 * i + 1] = tR * wmain + tL * wcross + R * dry;
        }
    }
};

struct StereoDelay : AuxFx {
    Delay d[2]; size_t t[2]; float fb[2], xf[2], wet, dry;
    void process(const float* in, float* out, int frames) override
    {
        for (int i = 0; i < frames; i++) {
            float y0 = d[0].read(t[0]), y1 = d[1].read(t[1]);
            d[0].write(in[2 * i] + fb[0] * y0 + xf[0] * y1);
            d[1].write(in[2 * i + 1] + fb[1] * y1 + xf[1] * y0);
            out[2 * i] = y0 * wet + in[2 * i] * dry;
            out[2 * i + 1] = y1 * wet + in[2 * i + 1] * dry;
        }
    }
};

// ---- insert effects

// A filter band as Parametric EQ and Guitar Distortion store it. Parametric EQ types: 0 low-pass,
// 1 high-pass, 2 band-pass, 3 notch, 4 low shelf, 5 high shelf, 6 peaking. Guitar Distortion
// types: 0 low shelf, 1 peaking, 2 high shelf, 3 low-pass, 4 high-pass, 5 band-pass, 6 notch.
struct Band { bool on = false; Biquad f[2]; };
static void set_band(Band& b, int type, bool distortion_order, float gain, float freq, float q, bool on, float rate)
{
    b.on = on;
    if (!on) return;
    static const int eq_map[7] = {10, 11, 12, 13, 0, 2, 1};           // -> 0..2 shelf/peak, 10.. pass kinds
    static const int dist_map[7] = {0, 1, 2, 10, 11, 12, 13};
    int k = (type >= 0 && type < 7) ? (distortion_order ? dist_map[type] : eq_map[type]) : 1;
    for (auto& f : b.f) {
        if (k >= 10) f.set_pass(k - 10, freq, q, rate);
        else f.set(k, gain, freq, q, rate);
    }
}

struct ParamEq : AuxFx {
    Band bands[8]; int n = 0; float out = 1;
    void process(const float* in, float* o, int frames) override
    {
        for (int i = 0; i < frames; i++)
            for (int c = 0; c < 2; c++) {
                float x = in[2 * i + c];
                for (int k = 0; k < n; k++) if (bands[k].on) x = bands[k].f[c].run(x);
                o[2 * i + c] = x * out;
            }
    }
};

struct Compressor : AuxFx {
    float thr_db, ratio, att, rel, makeup, env = 0;
    void process(const float* in, float* o, int frames) override
    {
        for (int i = 0; i < frames; i++) {
            float L = in[2 * i], R = in[2 * i + 1];
            float lvl = std::max(fabsf(L), fabsf(R));
            env += (lvl > env ? att : rel) * (lvl - env);
            float db = lin_to_db(env), gr = 0;
            if (db > thr_db) gr = (db - thr_db) * (1.f - 1.f / std::max(ratio, 1.f));
            float g = db_to_lin(-gr) * makeup;
            o[2 * i] = L * g; o[2 * i + 1] = R * g;
        }
    }
};

struct Distortion : AuxFx {
    Band pre[3], post[3]; int type = 1; float drive = 1, rect = 0, out = 1, wet = 1;
    Biquad tone[2];
    static float shape(int type, float x)
    {
        switch (type) {
        case 1: return tanhf(x);                                       // overdrive
        case 2: return tanhf(2.5f * x);                                // heavy
        case 3: return x >= 0 ? 1.f - expf(-x) : -0.7f * (1.f - expf(0.7f * x)) / 0.7f;   // fuzz (asymmetric)
        case 4: return std::min(std::max(x, -0.7f), 0.7f) / 0.7f;      // clip
        default: return x;
        }
    }
    void process(const float* in, float* o, int frames) override
    {
        for (int i = 0; i < frames; i++)
            for (int c = 0; c < 2; c++) {
                float x = in[2 * i + c], d = x;
                for (auto& b : pre) if (b.on) d = b.f[c].run(d);
                if (type) {
                    d = shape(type, d * drive);
                    d = d * (1.f - rect) + fabsf(d) * rect;
                    d = tone[c].run(d);
                }
                for (auto& b : post) if (b.on) d = b.f[c].run(d);
                o[2 * i + c] = (x * (1.f - wet) + d * wet) * out;
            }
    }
};

struct Flanger : AuxFx {
    Delay d[2]; float delay_ms, dry, ffwd, fback, depth, freq, out, wet; int rate; double ph = 0;
    void process(const float* in, float* o, int frames) override
    {
        for (int i = 0; i < frames; i++) {
            ph += freq / rate; if (ph > 1) ph -= 1;
            for (int c = 0; c < 2; c++) {
                float lfo = sinf(6.2831853f * (float)(ph + 0.25 * c));
                float dd = delay_ms * (1.f + depth * lfo) * rate / 1000.f;
                size_t i0 = (size_t)std::max(1.f, dd);
                float y = d[c].read(i0);
                float x = in[2 * i + c];
                d[c].write(x + fback * y);
                float fl = dry * x + ffwd * y;
                o[2 * i + c] = (x * (1.f - wet) + fl * wet) * out;
            }
        }
    }
};

struct Gain : AuxFx {
    float g = 1;
    void process(const float* in, float* o, int frames) override { for (int i = 0; i < 2 * frames; i++) o[i] = in[i] * g; }
};

float f_at(const std::vector<uint8_t>& p, size_t off) { float f = 0; if (off + 4 <= p.size()) memcpy(&f, p.data() + off, 4); return f; }
uint32_t u_at(const std::vector<uint8_t>& p, size_t off) { uint32_t v = 0; if (off + 4 <= p.size()) memcpy(&v, p.data() + off, 4); return v; }

}  // namespace

std::unique_ptr<AuxFx> make_insert_fx(const Effect& e, int rate)
{
    const auto& p = e.params;
    switch (e.plugin) {
    case 0x00690003: {                                   // Parametric EQ: 3 bands (17 bytes each) + level
        auto q = std::make_unique<ParamEq>();
        if (p.size() >= 56 && p.size() < 120) {
            for (int k = 0; k < 3; k++) {
                size_t b = 17 * k;
                set_band(q->bands[k], (int)u_at(p, b), false, f_at(p, b + 4), f_at(p, b + 8), f_at(p, b + 12), p[b + 16] != 0, (float)rate);
            }
            q->n = 3; q->out = db_to_lin(f_at(p, 51));
        } else if (p.size() >= 173) {                     // the 8-band layout
            for (int k = 0; k < 8; k++) {
                size_t b = 21 * k;
                set_band(q->bands[k], (int)u_at(p, b + 1), false, f_at(p, b + 9), f_at(p, b + 13), f_at(p, b + 17), p[b] != 0, (float)rate);
            }
            q->n = 8; q->out = db_to_lin(f_at(p, 168));
        } else return nullptr;
        q->tail = 0.05;
        return q;
    }
    case 0x006c0003: {                                   // Compressor: threshold, ratio, attack, release, gain
        if (p.size() < 20) return nullptr;
        auto c = std::make_unique<Compressor>();
        c->thr_db = f_at(p, 0); c->ratio = f_at(p, 4);
        c->att = 1.f - expf(-1.f / (std::max(f_at(p, 8), 0.001f) * rate));
        c->rel = 1.f - expf(-1.f / (std::max(f_at(p, 12), 0.005f) * rate));
        c->makeup = db_to_lin(f_at(p, 16));
        c->tail = 0.1;
        return c;
    }
    case 0x007e0003: {                                   // Guitar Distortion: pre EQ, post EQ, distortion
        if (p.size() < 126) return nullptr;
        auto d = std::make_unique<Distortion>();
        for (int k = 0; k < 6; k++) {
            size_t b = 17 * k;
            set_band(k < 3 ? d->pre[k] : d->post[k - 3], (int)u_at(p, b), true, f_at(p, b + 4), f_at(p, b + 8), f_at(p, b + 12), p[b + 16] != 0, (float)rate);
        }
        d->type = (int)u_at(p, 102);
        float drive = f_at(p, 106), tone = f_at(p, 110), rect = f_at(p, 114), outdb = f_at(p, 118), wet = f_at(p, 122);
        d->drive = 1.f + std::max(drive, 0.f) / 8.f;                // 0..100 -> 1..13.5
        d->rect = std::min(std::max(rect, 0.f), 100.f) / 100.f;
        d->out = db_to_lin(outdb);
        d->wet = std::min(std::max(wet, 0.f), 100.f) / 100.f;
        float fc = 800.f * powf(20.f, std::min(std::max(tone, 0.f), 100.f) / 100.f);   // tone 0..100 -> 800 Hz..16 kHz
        for (auto& t : d->tone) t.set_pass(0, fc, 0.707f, (float)rate);
        d->tail = 0.1;
        return d;
    }
    case 0x007d0003: {                                   // Flanger
        if (p.size() < 56) return nullptr;
        auto f = std::make_unique<Flanger>();
        f->rate = rate;
        f->delay_ms = std::min(std::max(f_at(p, 0), 0.1f), 50.f);
        f->dry = f_at(p, 4); f->ffwd = f_at(p, 8); f->fback = std::min(f_at(p, 12), 0.95f);
        f->depth = std::min(std::max(f_at(p, 16), 0.f), 100.f) / 100.f * 0.9f;
        f->freq = f_at(p, 20);
        f->out = db_to_lin(f_at(p, 48)); f->wet = std::min(std::max(f_at(p, 52), 0.f), 100.f) / 100.f;
        for (auto& dl : f->d) dl.init((size_t)(f->delay_ms * 2.f * rate / 1000.f) + 4);
        f->tail = 0.1;
        return f;
    }
    case 0x008b0003: {                                   // Gain
        if (p.size() < 4) return nullptr;
        auto g = std::make_unique<Gain>();
        g->g = db_to_lin(f_at(p, 0));
        g->tail = 0;
        return g;
    }
    default:
        return make_fx(e, rate);                         // the reverbs and the delay
    }
}

std::unique_ptr<AuxFx> make_fx(const Effect& e, int rate)
{
    const auto& p = e.params;
    switch (e.plugin) {
    case 0x00760003: {                                   // RoomVerb
        if (p.size() < 133) return nullptr;
        ReverbSettings s;
        s.decay = f_at(p, 0); s.hf_damping = f_at(p, 4); s.diffusion = f_at(p, 8); s.width = f_at(p, 12);
        for (int k = 0; k < 3; k++) {
            s.tones[k].gain = f_at(p, 16 + 12 * k); s.tones[k].freq = f_at(p, 20 + 12 * k); s.tones[k].q = f_at(p, 24 + 12 * k);
        }
        s.front_db = f_at(p, 52); s.dry_db = f_at(p, 68); s.er_db = f_at(p, 72); s.reverb_db = f_at(p, 76);
        s.er = p[80] != 0;
        s.predelay_ms = f_at(p, 85); s.size = f_at(p, 89); s.density = f_at(p, 97);
        s.tone = p[109] != 0;
        for (int k = 0; k < 3; k++) { s.tones[k].pos = (int)u_at(p, 110 + 8 * k); s.tones[k].curve = (int)u_at(p, 114 + 8 * k); }
        return std::make_unique<Reverb>(s, rate);
    }
    case 0x00730003: {                                   // Matrix Reverb
        if (p.size() < 25) return nullptr;
        ReverbSettings s;
        s.decay = f_at(p, 0); s.hf_damping = f_at(p, 4);
        s.dry_db = f_at(p, 12); s.reverb_db = f_at(p, 16);
        float pd = f_at(p, 20); s.predelay_ms = pd < 2.f ? pd * 1000.f : pd;
        s.er = false; s.diffusion = 80; s.size = 50; s.density = 80;
        return std::make_unique<Reverb>(s, rate);
    }
    case 0x00870003: {                                   // Stereo Delay
        if (p.size() < 62) return nullptr;
        auto d = std::make_unique<StereoDelay>();
        for (int c = 0; c < 2; c++) {
            float secs = std::min(std::max(f_at(p, 4 + 16 * c), 0.001f), 2.f);
            d->t[c] = (size_t)(secs * rate);
            d->d[c].init(d->t[c] + 2);
            d->fb[c] = p[60] ? std::min(db_to_lin(f_at(p, 8 + 16 * c)), 0.95f) : 0.f;
            d->xf[c] = p[61] ? std::min(db_to_lin(f_at(p, 12 + 16 * c)), 0.95f) : 0.f;
        }
        d->dry = db_to_lin(f_at(p, 48)); d->wet = db_to_lin(f_at(p, 52));
        d->tail = 4.0;
        return d;
    }
    default:
        return nullptr;
    }
}

}  // namespace mse
