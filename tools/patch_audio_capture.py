#!/usr/bin/env python3
"""Allow system/screen-recorder playback audio capture across all apps in libaudiopolicycomponents.so.

  patch_audio_capture.py IN OUT     patch (exit 0 if patched or already patched, 3 if pattern not found)
  patch_audio_capture.py --check IN report only

In AOSP AudioPolicyMixCollection::mixMatch, loopback mixes (ROUTE_FLAG_LOOP_BACK) refuse playback
capture when:
  - attributes.flags & AUDIO_FLAG_NO_SYSTEM_CAPTURE (0x1000, e.g. ALLOW_CAPTURE_BY_NONE)
  - usage == USAGE_VOICE_COMMUNICATION (2) && !mVoiceCommunicationCaptureAllowed
  - attributes.flags & AUDIO_FLAG_NO_MEDIA_PROJECTION (0x400) && !mAllowPrivilegedMediaPlaybackCapture

This locates AudioPolicyMixCollection::mixMatch via the ELF64 .dynsym table and neutralizes those three
gates inside mixMatch with fixed-length NOP/unconditional-jmp rewrites so Screen Recorder captures audio
from every app cleanly.
"""
import re, shutil, struct, sys

SYM_PREFIX = b'_ZN7android24AudioPolicyMixCollection8mixMatchE'

# Inside AudioPolicyMixCollection::mixMatch:
#   test $0x1000, %e.. ; jne rel32           (AUDIO_FLAG_NO_SYSTEM_CAPTURE -> NO_MATCH)
#   cmp $0x2, %edx     ; jne rel8            (USAGE_VOICE_COMMUNICATION check)
#   cmpb $0, disp32(%r..); jne rel8; jmp rel32
#   ...
#   test $0x400, %e..  ; je rel8             (AUDIO_FLAG_NO_MEDIA_PROJECTION)
#   cmpb $0, disp32(%r..); je rel8
UNPATCHED = re.compile(
    rb'(\xf7[\xc0-\xc7]\x00\x10\x00\x00)(\x0f\x85....)'
    rb'(\x83\xfa\x02)(\x75)(.\x80[\xb8-\xbf]....\x00\x75.\xe9....)'
    rb'(.*?)'
    rb'(\xf7[\xc0-\xc7]\x00\x04\x00\x00\x74.\x80[\xb8-\xbf]....\x00)(\x74.)',
    re.S,
)

PATCHED = re.compile(
    rb'(\xf7[\xc0-\xc7]\x00\x10\x00\x00)\x90{6}'
    rb'(\x83\xfa\x02)\xeb(.\x80[\xb8-\xbf]....\x00\x75.\xe9....)'
    rb'(.*?)'
    rb'(\xf7[\xc0-\xc7]\x00\x04\x00\x00\x74.\x80[\xb8-\xbf]....\x00)\x90{2}',
    re.S,
)


def elf_sym_range(d):
    """-> (file_off, size) for AudioPolicyMixCollection::mixMatch in an x86-64 ELF."""
    if d[:4] != b'\x7fELF' or d[4] != 2 or d[18:20] != b'\x3e\x00':
        raise ValueError('not an x86-64 ELF')
    phoff, shoff = struct.unpack_from('<QQ', d, 0x20)
    phes, phnum, shes, shnum, _ = struct.unpack_from('<HHHHH', d, 0x36)
    segs = []
    for i in range(phnum):
        t, _, off, va, _, fs, _, _ = struct.unpack_from('<IIQQQQQQ', d, phoff + i * phes)
        if t == 1:
            segs.append((off, va, fs))

    def va_to_off(va):
        for off, sva, fs in segs:
            if sva <= va < sva + fs:
                return off + va - sva
        return None

    sections = [struct.unpack_from('<IIQQQQIIQQ', d, shoff + i * shes) for i in range(shnum)]
    for sh_name, sh_type, _, _, sh_off, sh_size, sh_link, _, _, sh_entsize in sections:
        if sh_type == 11:  # SHT_DYNSYM
            str_off = sections[sh_link][4]
            str_size = sections[sh_link][5]
            strtab = d[str_off:str_off + str_size]
            for pos in range(sh_off, sh_off + sh_size, sh_entsize):
                st_name, _, _, _, st_value, st_size = struct.unpack_from('<IBBHQQ', d, pos)
                if st_size == 0 or st_value == 0:
                    continue
                end = strtab.find(b'\x00', st_name)
                name = strtab[st_name:end] if end >= 0 else b''
                if name.startswith(SYM_PREFIX):
                    foff = va_to_off(st_value)
                    if foff is not None:
                        return foff, st_size
    raise ValueError('AudioPolicyMixCollection::mixMatch symbol not found')


def find(d):
    foff, sz = elf_sym_range(d)
    fn = d[foff:foff + min(sz, 0x400)]
    u = list(UNPATCHED.finditer(fn))
    p = list(PATCHED.finditer(fn))
    if len(u) == 1 and not p:
        m = u[0]
        return foff, m.start(2), m.start(4), m.start(8), 'unpatched'
    if len(p) == 1 and not u:
        return foff, 0, 0, 0, 'patched'
    raise ValueError('expected 1 mixMatch capture gate, found %d unpatched / %d patched' % (len(u), len(p)))


def main():
    if sys.argv[1] == '--check':
        try:
            foff, j1, j2, j3, st = find(open(sys.argv[2], 'rb').read())
            print('%s mixMatch at %#x (%+d, %+d, %+d)' % (st, foff, j1, j2, j3))
            return 0
        except ValueError as e:
            print('no match:', e)
            return 3
    src, dst = sys.argv[1:3]
    d = bytearray(open(src, 'rb').read())
    try:
        foff, j1, j2, j3, st = find(bytes(d))
    except ValueError as e:
        print('%s: %s' % (src, e), file=sys.stderr)
        return 3
    if st == 'unpatched':
        assert d[foff + j1:foff + j1 + 2] == b'\x0f\x85'
        assert d[foff + j2:foff + j2 + 1] == b'\x75'
        assert d[foff + j3:foff + j3 + 1] == b'\x74'
        d[foff + j1:foff + j1 + 6] = b'\x90' * 6
        d[foff + j2:foff + j2 + 1] = b'\xeb'
        d[foff + j3:foff + j3 + 2] = b'\x90\x90'
        print('%s: patched mixMatch capture gates at %#x' % (src, foff))
    else:
        print('%s: already patched' % src)
    open(dst, 'wb').write(d)
    shutil.copymode(src, dst)
    return 0


if __name__ == '__main__':
    sys.exit(main())
