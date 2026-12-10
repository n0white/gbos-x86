/*
 * Replacement ARM64 libnative_bridge_vdso.so for Google Berberis (libndk_translation.so).
 * Fixes missing native_bridge_jni_trampolines (415 stubs = 3320 bytes >= 0xcf8).
 *
 * Build with clang-22 (from gbos-kbuild: /build/inputs/clang-r584948b/bin/clang-22):
 *   clang-22 --target=aarch64-linux-android35 -shared -nostdlib -fuse-ld=lld \
 *     -Wl,-soname,linux-vdso.so.1 -Wl,-z,now -Wl,-z,max-page-size=4096 \
 *     -Wl,-z,separate-loadable-segments -Wl,--hash-style=both -Wl,--build-id=md5 \
 *     -o libnative_bridge_vdso.so vdso.S
 */
.text
.balign 4

.globl native_bridge_trace
.type native_bridge_trace, %function
native_bridge_trace:
  mov x3, #0
  blr x3
.size native_bridge_trace, . - native_bridge_trace

.globl native_bridge_intercept_symbol
.type native_bridge_intercept_symbol, %function
native_bridge_intercept_symbol:
  mov x3, #0
  blr x3
.size native_bridge_intercept_symbol, . - native_bridge_intercept_symbol

.globl native_bridge_post_init
.type native_bridge_post_init, %function
native_bridge_post_init:
  mov x3, #0
  blr x3
  nop
.size native_bridge_post_init, . - native_bridge_post_init

.globl native_bridge_call_guest
.type native_bridge_call_guest, %function
native_bridge_call_guest:
  nop
  nop
  mov x3, #0
  blr x3
.size native_bridge_call_guest, . - native_bridge_call_guest

.balign 8
.globl native_bridge_jni_trampolines
.type native_bridge_jni_trampolines, %function
native_bridge_jni_trampolines:
  .rept 415
    mov x3, #0
    blr x3
  .endr
.size native_bridge_jni_trampolines, . - native_bridge_jni_trampolines
