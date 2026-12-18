// SPDX-License-Identifier: GPL-3.0-or-later
// Harness for tests/host/fastanswertest.c: enters idroid_fast_svc_entry with guest
// x0..x2, x16, and NZCV, then captures returning x0, x1, x15, x16, NZCV, x2, x17.

    .text
    .globl call_fast_args
    .type call_fast_args, %function
// void call_fast_args(void* th, uint64_t x16, uint64_t nzcv, const uint64_t args[3], uint64_t out[7])
call_fast_args:
    stp x29, x30, [sp, #-112]!
    stp x19, x20, [sp, #16]
    stp x21, x22, [sp, #32]
    stp x23, x24, [sp, #48]
    stp x25, x26, [sp, #64]
    stp x27, x28, [sp, #80]
    mrs x9, tpidr_el0
    str x9, [sp, #96]
    str x4, [sp, #104]                  // save out pointer
    mov x29, sp
    mov x17, x0                         // ThreadHost*
    movz x9, #0x1515
    str x9, [x17, #64]                  // TH_TMP15 = guest x15
    str x1, [x17, #72]                  // TH_TMP16 = guest x16
    adr x9, 1f
    str x9, [x17, #1048]                // TH_FAST_MC + MC_PC (608 + 176 + 264)
    msr nzcv, x2
    ldr x0, [x3, #0]
    ldr x1, [x3, #8]
    ldr x2, [x3, #16]
    mov x15, #0x77
    mov x16, #0x66
    b idroid_fast_svc_entry
1:
    mrs x9, nzcv
    ldr x10, [sp, #104]
    stp x0, x1, [x10]
    stp x15, x16, [x10, #16]
    str x9, [x10, #32]
    str x2, [x10, #40]
    str x17, [x10, #48]
    ldr x9, [sp, #96]
    msr tpidr_el0, x9
    ldp x19, x20, [sp, #16]
    ldp x21, x22, [sp, #32]
    ldp x23, x24, [sp, #48]
    ldp x25, x26, [sp, #64]
    ldp x27, x28, [sp, #80]
    ldp x29, x30, [sp], #112
    ret
    .size call_fast_args, .-call_fast_args
    .section .note.GNU-stack,"",%progbits
