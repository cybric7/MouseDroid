// Entry stubs of libaktrace.so (arm64). Each exported function saves the argument registers,
// lets akt_enter() log them and say where the real function is, and calls it.
//
// Frame (192 bytes), from sp:
//   0   x29, x30
//   16  x0..x8          the integer arguments and the indirect-result register
//   88  d0..d7          the floating-point arguments
//   152 x0, x1          results
//   168 d0..d2          results (a Vector3 comes back in three registers)

.macro AKT_SAVE
    stp x29, x30, [sp, #-192]!
    mov x29, sp
    stp x0, x1, [sp, #16]
    stp x2, x3, [sp, #32]
    stp x4, x5, [sp, #48]
    stp x6, x7, [sp, #64]
    str x8, [sp, #80]
    stp d0, d1, [sp, #88]
    stp d2, d3, [sp, #104]
    stp d4, d5, [sp, #120]
    stp d6, d7, [sp, #136]
.endm

.macro AKT_RESTORE
    ldp x0, x1, [sp, #16]
    ldp x2, x3, [sp, #32]
    ldp x4, x5, [sp, #48]
    ldp x6, x7, [sp, #64]
    ldr x8, [sp, #80]
    ldp d0, d1, [sp, #88]
    ldp d2, d3, [sp, #104]
    ldp d4, d5, [sp, #120]
    ldp d6, d7, [sp, #136]
.endm

// Arguments all in registers: call the real function and log its result too.
.macro AKT_CALL name, idx
    .globl \name
    .type \name, %function
    .p2align 2
\name:
    AKT_SAVE
    mov w0, #\idx
    add x1, sp, #16
    bl akt_enter
    mov x16, x0
    AKT_RESTORE
    cbz x16, 1f
    blr x16
    b 2f
1:  mov x0, #0
    mov x1, #0
    movi d0, #0
    movi d1, #0
    movi d2, #0
2:  stp x0, x1, [sp, #152]
    stp d0, d1, [sp, #168]
    str d2, [sp, #184]
    mov w0, #\idx
    add x1, sp, #16
    bl akt_leave
    ldp x0, x1, [sp, #152]
    ldp d0, d1, [sp, #168]
    ldr d2, [sp, #184]
    ldp x29, x30, [sp], #192
    ret
    .size \name, . - \name
.endm

// Some arguments on the stack: log on the way in and jump, so the stack is as the caller left it.
.macro AKT_TAIL name, idx
    .globl \name
    .type \name, %function
    .p2align 2
\name:
    AKT_SAVE
    mov w0, #\idx
    add x1, sp, #16
    bl akt_enter_tail
    mov x16, x0
    AKT_RESTORE
    ldp x29, x30, [sp], #192
    cbz x16, 1f
    br x16
1:  mov x0, #0
    movi d0, #0
    ret
    .size \name, . - \name
.endm
