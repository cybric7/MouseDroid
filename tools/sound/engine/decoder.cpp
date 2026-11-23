// MouseDroid sound engine: RIFF parsing, PCM and PTADPCM decoding.
//
// PTADPCM ("Platinum ADPCM", Wwise's ADPCM since 2019.1): the step table and the frame layout
// are from vgmstream's ptadpcm_decoder.c (https://github.com/vgmstream/vgmstream, ISC licence;
// notice in the APK's licences folder, vgmstream-COPYING.txt). The decoding loop is rewritten.
#include "decoder.h"
#include "util.h"
#include <algorithm>
#include <vector>

namespace mse {

bool parse_wem(const uint8_t* b, size_t n, WemInfo& w)
{
    if (n < 12 || memcmp(b, "RIFF", 4) != 0 || memcmp(b + 8, "WAVE", 4) != 0) return false;
    size_t p = 12;
    while (p + 8 <= n) {
        uint32_t sz; memcpy(&sz, b + p + 4, 4);
        const uint8_t* c = b + p + 8;
        size_t avail = n - (p + 8);
        if (!memcmp(b + p, "fmt ", 4) && avail >= 16) {
            Rd r(c, std::min<size_t>(sz, avail));
            w.format = r.u16(); w.channels = r.u16(); w.rate = (int)r.u32(); r.u32();
            w.block_align = r.u16(); w.bits = r.u16();
            if (sz >= 0x18) { r.u16(); r.u16(); w.channel_mask = r.u32(); }
            w.fmt = c; w.fmt_size = (uint32_t)std::min<size_t>(sz, avail);
        } else if (!memcmp(b + p, "seek", 4)) {
            w.seek = c; w.seek_size = (uint32_t)std::min<size_t>(sz, avail);
        } else if (!memcmp(b + p, "data", 4)) {
            w.data = c; w.data_size = (uint32_t)std::min<size_t>(sz, avail);   // prefetch media may be cut short
        } else if (!memcmp(b + p, "smpl", 4) && avail >= 0x24) {
            Rd r(c, std::min<size_t>(sz, avail));
            r.skip(0x1c);
            uint32_t loops = r.u32(); r.u32();
            if (loops >= 1 && r.left() >= 24) {
                r.u32(); r.u32();
                w.loop_start = r.u32(); w.loop_end = r.u32() + 1;
                w.loop = w.loop_end > w.loop_start;
            }
        }
        p += 8 + (size_t)sz + (sz & 1);
    }
    return w.fmt && w.data && w.channels > 0 && w.rate > 0;
}

// ---------------------------------------------------------------- PCM
struct PcmDecoder : Decoder {
    std::shared_ptr<void> keep;
    const uint8_t* data; uint32_t size; uint32_t pos = 0;
    int bytes;
    int decode(float* out, int frames) override
    {
        int frame_bytes = bytes * channels;
        int n = std::min<int64_t>(frames, (size - pos) / frame_bytes);
        const uint8_t* s = data + pos;
        for (int i = 0; i < n * channels; i++) {
            if (bytes == 2) { int16_t v; memcpy(&v, s + 2 * i, 2); out[i] = v * (1.f / 32768.f); }
            else if (bytes == 3) { int32_t v = (s[3 * i] << 8) | (s[3 * i + 1] << 16) | (s[3 * i + 2] << 24); out[i] = (float)v * (1.f / 2147483648.f); }
            else if (bytes == 4) { float v; memcpy(&v, s + 4 * i, 4); out[i] = v; }
            else out[i] = (s[i] - 128) * (1.f / 128.f);
        }
        pos += n * frame_bytes;
        return n;
    }
    bool restart() override { pos = 0; return true; }
};

// ---------------------------------------------------------------- PTADPCM
static const int16_t kPtTable[13][16][2] = {      // row 12 is all zero, as in the original
    {{-14,2},{-10,2},{-7,1},{-5,1},{-3,0},{-2,0},{-1,0},{0,0},{0,0},{1,0},{2,0},{3,0},{5,1},{7,1},{10,2},{14,2}},
    {{-28,3},{-20,3},{-14,2},{-10,2},{-7,1},{-5,1},{-3,1},{-1,0},{1,0},{3,1},{5,1},{7,1},{10,2},{14,2},{20,3},{28,3}},
    {{-56,4},{-40,4},{-28,3},{-20,3},{-14,2},{-10,2},{-6,2},{-2,1},{2,1},{6,2},{10,2},{14,2},{20,3},{28,3},{40,4},{56,4}},
    {{-112,5},{-80,5},{-56,4},{-40,4},{-28,3},{-20,3},{-12,3},{-4,2},{4,2},{12,3},{20,3},{28,3},{40,4},{56,4},{80,5},{112,5}},
    {{-224,6},{-160,6},{-112,5},{-80,5},{-56,4},{-40,4},{-24,4},{-8,3},{8,3},{24,4},{40,4},{56,4},{80,5},{112,5},{160,6},{224,6}},
    {{-448,7},{-320,7},{-224,6},{-160,6},{-112,5},{-80,5},{-48,5},{-16,4},{16,4},{48,5},{80,5},{112,5},{160,6},{224,6},{320,7},{448,7}},
    {{-896,8},{-640,8},{-448,7},{-320,7},{-224,6},{-160,6},{-96,6},{-32,5},{32,5},{96,6},{160,6},{224,6},{320,7},{448,7},{640,8},{896,8}},
    {{-1792,9},{-1280,9},{-896,8},{-640,8},{-448,7},{-320,7},{-192,7},{-64,6},{64,6},{192,7},{320,7},{448,7},{640,8},{896,8},{1280,9},{1792,9}},
    {{-3584,10},{-2560,10},{-1792,9},{-1280,9},{-896,8},{-640,8},{-384,8},{-128,7},{128,7},{384,8},{640,8},{896,8},{1280,9},{1792,9},{2560,10},{3584,10}},
    {{-7168,11},{-5120,11},{-3584,10},{-2560,10},{-1792,9},{-1280,9},{-768,9},{-256,8},{256,8},{768,9},{1280,9},{1792,9},{2560,10},{3584,10},{5120,11},{7168,11}},
    {{-14336,11},{-10240,11},{-7168,11},{-5120,11},{-3584,10},{-2560,10},{-1536,10},{-512,9},{512,9},{1536,10},{2560,10},{3584,10},{5120,11},{7168,11},{10240,11},{14336,11}},
    {{-28672,11},{-20480,11},{-14336,11},{-10240,11},{-7168,11},{-5120,11},{-3072,11},{-1024,10},{1024,10},{3072,11},{5120,11},{7168,11},{10240,11},{14336,11},{20480,11},{28672,11}},
};

// One frame per channel, channels interleaved frame by frame. A frame: two 16-bit history
// samples (which are also the first two output samples), a table index, then 4-bit codes,
// low nibble first.
struct PtadpcmDecoder : Decoder {
    std::shared_ptr<void> keep;
    const uint8_t* data; uint32_t size;
    int frame_size = 0, spf = 0;    // bytes and samples per channel frame
    uint32_t block = 0;             // next block (one frame of every channel)
    std::vector<float> buf;         // decoded block, interleaved
    int buf_pos = 0, buf_len = 0;

    void decode_frame(const uint8_t* f, int ch)
    {
        int16_t h2, h1; memcpy(&h2, f, 2); memcpy(&h1, f + 2, 2);
        int index = std::min<int>(f[4], 12);
        float* o = buf.data() + ch;
        o[0] = h2 * (1.f / 32768.f);
        o[channels] = h1 * (1.f / 32768.f);
        int s1 = h1, s2 = h2;
        for (int i = 0; i < spf - 2; i++) {
            int nib = (f[5 + i / 2] >> ((i & 1) * 4)) & 0xf;
            int step = kPtTable[index][nib][0];
            index = kPtTable[index][nib][1];
            int s = step + 2 * s1 - s2;
            s = s < -32768 ? -32768 : s > 32767 ? 32767 : s;
            o[(i + 2) * channels] = s * (1.f / 32768.f);
            s2 = s1; s1 = s;
        }
    }
    bool fill()
    {
        uint32_t off = block * (uint32_t)(frame_size * channels);
        if (off + (uint32_t)(frame_size * channels) > size) return false;
        for (int c = 0; c < channels; c++) decode_frame(data + off + c * frame_size, c);
        block++;
        buf_pos = 0; buf_len = spf;
        return true;
    }
    int decode(float* out, int frames) override
    {
        int done = 0;
        while (done < frames) {
            if (buf_pos >= buf_len && !fill()) break;
            int n = std::min(frames - done, buf_len - buf_pos);
            memcpy(out + done * channels, buf.data() + buf_pos * channels, sizeof(float) * n * channels);
            buf_pos += n; done += n;
        }
        return done;
    }
    bool restart() override { block = 0; buf_pos = buf_len = 0; return true; }
};

// ---------------------------------------------------------------- generated sources
struct Generator : Decoder {
    int kind = 0;                   // 0 silence, 1 sine, 2 square, 3 triangle, 4 saw, 5 white noise, 6 pink noise
    float gain = 1, f0 = 440, f1 = 440;
    int64_t pos = 0;
    double ph = 0;
    float att = 0, dec = 0, sus = 1, sus_t = 0, rel = 0;     // envelope (seconds, sustain level)
    bool env = false;
    uint32_t rng = 22222; float pink[3] = {};
    int decode(float* out, int frames) override
    {
        int n = (int)std::min<int64_t>(frames, total - pos);
        for (int i = 0; i < n; i++, pos++) {
            float t = (float)pos / rate, x = 0;
            if (kind) {
                float f = f0 + (f1 - f0) * (float)pos / std::max<int64_t>(1, total);
                ph += f / rate; ph -= floor(ph);
                rng = rng * 1664525u + 1013904223u;
                float w = (float)(rng >> 8) / 8388608.f - 1.f;
                switch (kind) {
                case 1: x = sinf(6.2831853f * (float)ph); break;
                case 2: x = ph < 0.5 ? 1.f : -1.f; break;
                case 3: x = (float)(ph < 0.5 ? 4 * ph - 1 : 3 - 4 * ph); break;
                case 4: x = (float)(2 * ph - 1); break;
                case 5: x = w; break;
                default: pink[0] = 0.997f * pink[0] + 0.029f * w; pink[1] = 0.985f * pink[1] + 0.032f * w;
                    pink[2] = 0.950f * pink[2] + 0.048f * w; x = (pink[0] + pink[1] + pink[2]) * 2.f; break;
                }
                float g = 1;
                if (env) {
                    if (t < att) g = t / std::max(att, 1e-4f);
                    else if (t < att + dec) g = 1.f + (sus - 1.f) * (t - att) / std::max(dec, 1e-4f);
                    else if (t < att + dec + sus_t) g = sus;
                    else g = sus * std::max(0.f, 1.f - (t - att - dec - sus_t) / std::max(rel, 1e-4f));
                }
                x *= gain * g;
            }
            out[i] = x;
        }
        return n;
    }
    bool restart() override { pos = 0; ph = 0; return true; }
};

std::unique_ptr<Decoder> make_generator(uint32_t plugin, const uint8_t* p, size_t n, float r01, std::string* why)
{
    auto f = [&](size_t off) { float v = 0; if (off + 4 <= n) memcpy(&v, p + off, 4); return v; };
    auto u = [&](size_t off) { uint32_t v = 0; if (off + 4 <= n) memcpy(&v, p + off, 4); return v; };
    auto g = std::make_unique<Generator>();
    g->channels = 1; g->rate = 48000;
    float secs = 1;
    switch (plugin) {
    case 0x00650002:                                     // Silence: duration, random - and +
        secs = f(0) + (f(8) + f(4)) * r01 - f(4);
        break;
    case 0x00640002:                                     // Sine: frequency, gain (dB), duration
        g->kind = 1; g->f0 = g->f1 = f(0); g->gain = db_to_lin(f(4)); secs = f(8);
        break;
    case 0x00660002: {                                   // Tone Generator
        static const int kinds[5] = {1, 3, 2, 4, 5};    // sine, triangle, square, sawtooth, white noise (then pink)
        g->gain = db_to_lin(f(0));
        g->f0 = f(4) + f(12) + (f(16) - f(12)) * r01;
        g->f1 = n > 20 && p[20] ? f(8) + f(25) + (f(29) - f(25)) * r01 : g->f0;
        uint32_t type = u(33);
        g->kind = type < 5 ? kinds[type] : 6;
        bool envelope = u(37) == 1;
        if (envelope) {
            g->env = true; g->att = f(45); g->dec = f(49); g->sus_t = f(53); g->sus = db_to_lin(f(57)); g->rel = f(61);
            secs = g->att + g->dec + g->sus_t + g->rel;
        } else secs = f(41);
        break;
    }
    default:
        if (why) *why = "not a generated source";
        return nullptr;
    }
    g->total = (int64_t)(std::min(std::max(secs, 0.f), 600.f) * g->rate);
    return g;
}

int64_t wem_frames(const WemInfo& w)
{
    switch (w.format) {
    case 0x0001: case 0xFFFE: return w.channels * std::max(1, w.bits / 8) > 0 ? w.data_size / (w.channels * std::max(1, w.bits / 8)) : -1;
    case 0x8311: {
        int fs = w.channels ? w.block_align / w.channels : 0;
        return fs >= 6 && w.block_align ? (int64_t)(w.data_size / w.block_align) * (2 + (fs - 5) * 2) : -1;
    }
    case 0x3041: {
        if (w.fmt_size < 0x24) return -1;
        int32_t n; memcpy(&n, w.fmt + 0x18, 4);
        return n;
    }
    case 0xFFFF: {
        if (w.fmt_size < 0x42) return -1;
        int32_t n; memcpy(&n, w.fmt + 0x18, 4);
        return n;
    }
    default: return -1;
    }
}

std::unique_ptr<Decoder> make_decoder(const uint8_t* data, size_t size, std::shared_ptr<void> keep, std::string* why)
{
    WemInfo w;
    if (!parse_wem(data, size, w)) { if (why) *why = "not a RIFF/WAVE file"; return nullptr; }
    switch (w.format) {
    case 0x0001: case 0xFFFE: {
        auto d = std::make_unique<PcmDecoder>();
        d->keep = keep; d->data = w.data; d->size = w.data_size;
        d->channels = w.channels; d->rate = w.rate; d->bytes = std::max(1, w.bits / 8);
        d->total = w.data_size / (d->bytes * w.channels);
        return d;
    }
    case 0x8311: {
        int fs = w.block_align / w.channels;
        if (w.bits != 4 || fs < 6) { if (why) *why = "PTADPCM with an unexpected layout"; return nullptr; }
        auto d = std::make_unique<PtadpcmDecoder>();
        d->keep = keep; d->data = w.data; d->size = w.data_size;
        d->channels = w.channels; d->rate = w.rate; d->frame_size = fs; d->spf = 2 + (fs - 5) * 2;
        d->buf.resize((size_t)d->spf * w.channels);
        d->total = (int64_t)(w.data_size / w.block_align) * d->spf;
        return d;
    }
    case 0xFFFF:
        return make_vorbis_ww(w, keep, why);
    case 0x3041:
        return make_opus_ww(w, keep, why);
    default:
        if (why) { char b[64]; snprintf(b, sizeof b, "format %#06x is not decoded yet", w.format); *why = b; }
        return nullptr;
    }
}

}  // namespace mse
