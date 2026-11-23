// MouseDroid sound engine: .wem files (RIFF) and their decoders.
#pragma once
#include <cstdint>
#include <memory>
#include <string>

namespace mse {

struct WemInfo {
    uint16_t format = 0;            // 0xFFFF Vorbis, 0x8311 PTADPCM, 0xFFFE / 0x0001 PCM, 0x3041 Opus
    int channels = 0, rate = 0, block_align = 0, bits = 0;
    uint32_t channel_mask = 0;
    const uint8_t* fmt = nullptr; uint32_t fmt_size = 0;
    const uint8_t* data = nullptr; uint32_t data_size = 0;
    const uint8_t* seek = nullptr; uint32_t seek_size = 0;     // "seek" chunk (Opus: the packet sizes)
    bool loop = false;              // a "smpl" loop: frames [loop_start, loop_end)
    uint32_t loop_start = 0, loop_end = 0;
};

bool parse_wem(const uint8_t* b, size_t n, WemInfo& w);
int64_t wem_frames(const WemInfo& w);   // the length its header declares, -1 if unknown

// Decodes one file to interleaved float frames. The bytes stay owned by `keep`.
struct Decoder {
    int channels = 0, rate = 0;
    int64_t total = -1;             // frames, -1 unknown
    virtual ~Decoder() = default;
    virtual int decode(float* out, int frames) = 0;    // returns frames written, 0 at the end
    virtual bool restart() = 0;                        // back to the first frame
};

std::unique_ptr<Decoder> make_decoder(const uint8_t* data, size_t size, std::shared_ptr<void> keep, std::string* why);

// Wwise Vorbis (vorbis_ww.cpp)
std::unique_ptr<Decoder> make_vorbis_ww(const WemInfo& w, std::shared_ptr<void> keep, std::string* why);
// Generated sources: Silence (duration in seconds), Sine (frequency, gain dB, duration) and Tone
// Generator (Wwise's settings block); mono, 48 kHz.
std::unique_ptr<Decoder> make_generator(uint32_t plugin, const uint8_t* params, size_t size, float random01, std::string* why);

// Wwise Opus, format 0x3041 (opus_ww.cpp)
std::unique_ptr<Decoder> make_opus_ww(const WemInfo& w, std::shared_ptr<void> keep, std::string* why);

}  // namespace mse
