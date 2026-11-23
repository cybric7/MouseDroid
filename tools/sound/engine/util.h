// MouseDroid sound engine: small shared helpers (reader, ids, logging).
#pragma once
#include <cmath>
#include <cstdarg>
#include <cstdint>
#include <cstring>
#include <string>

namespace mse {

void logf(const char* fmt, ...) __attribute__((format(printf, 1, 2)));     // logcat "mousesound"
void tracef(const char* fmt, ...) __attribute__((format(printf, 1, 2)));   // logcat + the engine's log file
double now_s();                                                            // monotonic seconds

// Wwise's id of a name: 32-bit FNV-1 of the lower-case (ASCII) name.
inline uint32_t fnv1(const char* s)
{
    uint32_t h = 2166136261u;
    for (; s && *s; s++) {
        unsigned char c = (unsigned char)*s;
        if (c >= 'A' && c <= 'Z') c += 32;
        h = h * 16777619u;
        h ^= c;
    }
    return h;
}

// Little-endian cursor over a byte range. Reads past the end return zero and set `bad`.
struct Rd {
    const uint8_t* p;
    const uint8_t* end;
    bool bad = false;
    Rd(const uint8_t* b, const uint8_t* e) : p(b), end(e) {}
    Rd(const uint8_t* b, size_t n) : p(b), end(b + n) {}
    bool need(size_t n) { if ((size_t)(end - p) < n) { bad = true; p = end; return false; } return true; }
    uint8_t u8() { if (!need(1)) return 0; return *p++; }
    int8_t s8() { return (int8_t)u8(); }
    uint16_t u16() { if (!need(2)) return 0; uint16_t v; memcpy(&v, p, 2); p += 2; return v; }
    int16_t s16() { return (int16_t)u16(); }
    uint32_t u32() { if (!need(4)) return 0; uint32_t v; memcpy(&v, p, 4); p += 4; return v; }
    int32_t s32() { return (int32_t)u32(); }
    float f32() { uint32_t u = u32(); float f; memcpy(&f, &u, 4); return f; }
    double f64() { if (!need(8)) return 0; double v; memcpy(&v, p, 8); p += 8; return v; }
    uint32_t var() { uint32_t c = u8(), v = c & 0x7f; while ((c & 0x80) && !bad) { c = u8(); v = (v << 7) | (c & 0x7f); } return v; }
    void skip(size_t n) { if (need(n)) p += n; }
    size_t left() const { return (size_t)(end - p); }
};

inline float db_to_lin(float db) { return db <= -96.3f ? 0.f : powf(10.f, db * 0.05f); }
inline float lin_to_db(float g) { return g <= 1.5e-5f ? -96.3f : 20.f * log10f(g); }

}  // namespace mse
