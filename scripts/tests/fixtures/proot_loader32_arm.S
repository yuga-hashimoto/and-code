/* Freestanding Linux/ARM EABI guest for testing PRoot's 32-bit loader. */
.syntax unified
.arch armv7-a
.global _start
.section .text
_start:
    mov r7, #4
    mov r0, #1
    ldr r1, =message
    ldr r2, =message_length
    svc #0
    mov r7, #1
    mov r0, #0
    svc #0
.section .rodata
message:
    .ascii "andcode-loader32-arm-ok\n"
message_end:
.equ message_length, message_end - message
