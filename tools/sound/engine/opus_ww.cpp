// MouseDroid sound engine: Wwise Opus (.wem format 0x3041, "Opus WEM"), the game's music.
//
// The layout is the one vgmstream reads (src/meta/wwise.c, case OPUSWW; ISC licence, notice in
// the APK's licences folder): always 48 kHz; the "fmt " extra data holds the sample count at
// +0x18, the number of packets at +0x1c, the pre-skip at +0x20, a codec version (1) at +0x22 and
// a channel mapping at +0x23; the "seek" chunk is the size of every packet as 16-bit little-endian
// numbers, and "data" is those raw Opus packets one after the other. Decoding is libopus's
// (BSD, built from source by build_engine.sh). Mono and stereo only: the game has nothing else.
#include "decoder.h"
#include "util.h"
#include <opus.h>
#include <algorithm>
#include <vector>

namespace mse {

namespace {

struct OpusWw : Decoder {
    std::shared_ptr<void> keep;
    const uint8_t* data = nullptr; uint32_t size = 0;
    const uint8_t* table = nullptr; uint32_t packets = 0;
    OpusDecoder* od = nullptr;
    int skip = 0, skip_left = 0;
    uint32_t pkt = 0, pos = 0;
    int64_t produced = 0;
    std::vector<float> buf; int buf_pos = 0, buf_len = 0;
    int errors = 0;

    ~OpusWw() override { if (od) opus_decoder_destroy(od); }

    bool fill()
    {
        while (pkt < packets) {
            uint16_t n; memcpy(&n, table + 2 * pkt, 2);
            if ((uint64_t)pos + n > size) return false;              // a prefetch copy cut short
            int got = opus_decode_float(od, data + pos, n, buf.data(), 5760, 0);
            pos += n; pkt++;
            if (got < 0) { if (errors++ < 3) logf("opus: packet %u: %s", pkt - 1, opus_strerror(got)); continue; }
            int drop = std::min(got, skip_left);
            skip_left -= drop;
            if (drop < got) {
                buf_pos = drop; buf_len = got;
                return true;
            }
        }
        return false;
    }
    int decode(float* out, int frames) override
    {
        int done = 0;
        while (done < frames) {
            if (total >= 0 && produced >= total) break;
            if (buf_pos >= buf_len && !fill()) break;
            int n = std::min(frames - done, buf_len - buf_pos);
            if (total >= 0) n = (int)std::min<int64_t>(n, total - produced);
            memcpy(out + done * channels, buf.data() + buf_pos * channels, sizeof(float) * n * channels);
            buf_pos += n; done += n; produced += n;
        }
        return done;
    }
    bool restart() override
    {
        opus_decoder_ctl(od, OPUS_RESET_STATE);
        pkt = pos = 0; skip_left = skip; produced = 0; buf_pos = buf_len = 0;
        return true;
    }
};

}  // namespace

std::unique_ptr<Decoder> make_opus_ww(const WemInfo& w, std::shared_ptr<void> keep, std::string* why)
{
    if (w.fmt_size < 0x24 || !w.seek) { if (why) *why = "Opus without its packet table"; return nullptr; }
    if (w.channels < 1 || w.channels > 2) { if (why) *why = "Opus with more than 2 channels"; return nullptr; }
    const uint8_t* x = w.fmt;
    int32_t frames; uint32_t count; uint16_t skip;
    memcpy(&frames, x + 0x18, 4); memcpy(&count, x + 0x1c, 4); memcpy(&skip, x + 0x20, 2);
    if (x[0x22] != 1) { if (why) *why = "Opus codec version is not 1"; return nullptr; }
    if ((uint64_t)count * 2 > w.seek_size) { if (why) *why = "Opus packet table out of range"; return nullptr; }
    int err = 0;
    OpusDecoder* od = opus_decoder_create(48000, w.channels, &err);
    if (!od) { if (why) *why = std::string("opus: ") + opus_strerror(err); return nullptr; }
    auto d = std::make_unique<OpusWw>();
    d->keep = keep; d->data = w.data; d->size = w.data_size;
    d->table = w.seek; d->packets = count;
    d->od = od;
    d->channels = w.channels; d->rate = 48000; d->total = frames;
    d->skip = d->skip_left = skip;
    d->buf.resize((size_t)5760 * w.channels);
    return d;
}

}  // namespace mse
