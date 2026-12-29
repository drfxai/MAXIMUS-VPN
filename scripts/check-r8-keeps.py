#!/usr/bin/env python3
"""Fail a release whose minified APK lost a class or member that is only reached by name.

Usage: check-r8-keeps.py APK [APK ...]

R8 cannot see JNI, reflection or class-name strings, so app/proguard-rules.pro keeps them; this reads the APK's
classes*.dex and checks that each one is still there under its original name. A missing entry means the app
would build and launch, then fail the first time that engine runs (libXray, AmneziaWG, Tor or SSH).
"""
import struct
import sys
import zipfile

# (class descriptor, method names that must exist on it with their original names)
REQUIRED = {
    # gomobile: the app calls these through reflection; Go calls back into go.Seq through JNI.
    'LlibXray/LibXray;': {'invoke'},
    'LlibXray/DialerController;': {'protectFd'},
    'Lgo/Seq;': set(),
    'Lgo/Universe;': set(),
    # JNI: Java_com_example_vpn_engine_AmneziaNativeEngine_{startNative,socketNative,stopNative}.
    'Lcom/example/vpn/engine/AmneziaNativeEngine;': {'startNative', 'socketNative', 'stopNative'},
    # tor-android (JNI) and its control port.
    'Lorg/torproject/jni/TorService;': set(),
    'Lnet/freehaven/tor/control/TorControlConnection;': set(),
    # JSch loads these by class name from its config table.
    'Lcom/jcraft/jsch/JSch;': set(),
    'Lcom/jcraft/jsch/jce/AES128CTR;': set(),
    'Lcom/jcraft/jsch/jce/HMACSHA256;': set(),
    'Lcom/jcraft/jsch/DHEC256;': set(),
    'Lcom/jcraft/jsch/bc/XDH;': set(),
    'Lcom/jcraft/jsch/bc/SignatureEd25519;': set(),
    # Manifest entry point.
    'Lcom/example/MainActivity;': set(),
}


def uleb128(data, off):
    result = shift = 0
    while True:
        b = data[off]
        off += 1
        result |= (b & 0x7f) << shift
        if b < 0x80:
            return result, off
        shift += 7


def read_dex(data):
    if not data.startswith(b'dex\n'):
        raise ValueError('not a dex file')
    (string_ids_size, string_ids_off, type_ids_size, type_ids_off) = struct.unpack_from('<4I', data, 0x38)
    (method_ids_size, method_ids_off) = struct.unpack_from('<2I', data, 0x58)
    strings = []
    for i in range(string_ids_size):
        (data_off,) = struct.unpack_from('<I', data, string_ids_off + 4 * i)
        _, start = uleb128(data, data_off)
        end = data.index(b'\0', start)
        strings.append(data[start:end].decode('utf-8', 'replace'))
    types = [strings[struct.unpack_from('<I', data, type_ids_off + 4 * i)[0]] for i in range(type_ids_size)]
    methods = set()
    for i in range(method_ids_size):
        class_idx, _proto, name_idx = struct.unpack_from('<HHI', data, method_ids_off + 8 * i)
        methods.add((types[class_idx], strings[name_idx]))
    return set(types), methods


def check(path):
    types, methods = set(), set()
    with zipfile.ZipFile(path) as apk:
        dexes = [n for n in apk.namelist() if n.startswith('classes') and n.endswith('.dex')]
        assert dexes, 'no classes.dex'
        for name in dexes:
            t, m = read_dex(apk.read(name))
            types |= t
            methods |= m
    problems = []
    for cls, members in REQUIRED.items():
        if cls not in types:
            problems.append('missing class ' + cls)
            continue
        problems += [f'missing method {cls}->{m}' for m in sorted(members) if (cls, m) not in methods]
    if problems:
        raise SystemExit(f'{path}: R8 removed or renamed what is reached by name:\n  ' + '\n  '.join(problems))
    # A minified build renames most app classes; an unminified one would still pass the checks above.
    app_types = [t for t in types if t.startswith('Lcom/example/')]
    print(f'{path}: {len(dexes)} dex, {len(types)} types ({len(app_types)} app), all {len(REQUIRED)} name-bound classes kept')


if __name__ == '__main__':
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    for apk_path in sys.argv[1:]:
        check(apk_path)
