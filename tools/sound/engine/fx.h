// MouseDroid sound engine: effects on aux buses (fx.cpp).
#pragma once
#include "bank.h"
#include <memory>

namespace mse {

// An effect: stereo in, stereo out (its dry and wet mixed as the effect's settings say).
struct AuxFx {
    virtual ~AuxFx() = default;
    virtual void process(const float* in, float* out, int frames) = 0;
    double tail = 3.0;              // seconds it keeps sounding after its input stops
};

// The engine's stand-in for an effect plug-in, or null when it has none (the send is then
// dropped). RoomVerb and Matrix Reverb: an own reverb from their settings; Stereo Delay: an own
// delay. Not Wwise's algorithms: the same settings, a different sound.
std::unique_ptr<AuxFx> make_fx(const Effect& e, int rate);

// Effects inserted on a bus or on a sound's objects: Parametric EQ, Compressor, Guitar
// Distortion, Flanger, Gain (own DSP from their settings), and the reverbs and delay above.
// Null for the rest (Meter, Harmonizer, Tremolo, Mastering Suite...).
std::unique_ptr<AuxFx> make_insert_fx(const Effect& e, int rate);

// A bus whose effects this engine runs: the voices routed to it are mixed here first, run
// through the effects, then go on to the next such bus up or to the output.
struct FxBusState {
    uint32_t bus = 0;
    struct Slot { uint8_t slot; std::unique_ptr<AuxFx> fx; bool bypass_flag; bool bypass; };
    std::vector<Slot> slots;
    FxBusState* up = nullptr;       // the next effect bus up the chain, or null: the output
    int depth = 0;                  // buses above it (processing order: deepest first)
    float in[1024 * 2] = {};
    float gain = 1.f, pgain = 1.f;  // its chain's volume up to the next effect bus
    double active_until = 0, tail = 0.5;
    bool fed = false;
};

// One aux bus being mixed: what the voices sent this block, its effect, its volume.
struct AuxState {
    uint32_t bus = 0;
    std::unique_ptr<AuxFx> fx;
    float in[1024 * 2] = {};        // up to 1024 frames, stereo
    float gain = 1.f, pgain = 1.f;  // the aux bus chain's volume (this block, last block)
    double active_until = 0;        // engine time its tail ends
    bool fed = false;               // a voice sent to it this block
};

}  // namespace mse
