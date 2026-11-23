// libaktrace.so: see gen_trace.py.
#pragma once
#include <stdint.h>

struct akt_fn { const char* name; const char* sig; char ret; char tail; };
extern const struct akt_fn akt_fns[];
extern const int akt_count;
extern void* akt_real[];

// The registers the entry stub saved (trampoline.inc).
struct akt_regs {
    uint64_t x[9];
    uint64_t d[8];
    uint64_t rx[2];
    uint64_t rd[3];
};
