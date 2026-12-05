/* Freestanding Linux/i386 guest for testing PRoot's 32-bit loader. */
.global _start
.section .text
_start:
    mov $4, %eax
    mov $1, %ebx
    mov $message, %ecx
    mov $message_end - message, %edx
    int $0x80
    mov $1, %eax
    xor %ebx, %ebx
    int $0x80
.section .rodata
message:
    .ascii "andcode-loader32-ok\n"
message_end:
