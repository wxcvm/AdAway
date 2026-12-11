"""Validate both packaged native executables and their per-variant provenance."""
import argparse
import hashlib
import shutil
import struct
import zipfile
from pathlib import Path


def find_apk(root, variant):
    candidates = sorted(root.glob(f'**/apk/{variant}/*.apk'))
    if len(candidates) != 1:
        raise ValueError(f'Expected exactly one {variant} APK under {root}, found {candidates}')
    return candidates[0]


def find_final_apk(root, variant, abi):
    # AGP 9 can expose the assemble output under intermediates/apk rather
    # than outputs/apk. Do not inspect the rest of the build tree.
    candidates = []
    for directory in (root / 'outputs/apk', root / 'intermediates/apk'):
        for path in sorted((directory / variant).glob('*.apk')):
            if path.name not in (f'app-{variant}.apk', f'app-{variant}-unsigned.apk'):
                continue
            if not path.is_file() or not path.resolve().is_relative_to(root.resolve()):
                raise ValueError(f'Invalid Gradle APK output: {path}')
            with zipfile.ZipFile(path) as apk:
                names = set(apk.namelist())
                # A stray native library for another ABI still changes which
                # devices Android considers compatible. Check the whole lib
                # layout, not just the ABI of the required server executable.
                abis = {name.split('/')[1] for name in names
                        if name.startswith('lib/') and name.endswith('.so')}
                if abis == {abi} and f'lib/{abi}/libwebserver_exec.so' in names:
                    candidates.append(path)
    if len(candidates) != 1:
        raise ValueError(f'Expected exactly one final {variant} APK for {abi}, found {candidates}')
    return candidates[0]


ABI_MACHINES = {'arm64-v8a': 183, 'x86_64': 62, 'riscv64': 243}


def load_segments(blob, abi='arm64-v8a', minimum_page_size=None, require_entry=True):
    if abi not in ABI_MACHINES:
        raise ValueError(f'Unsupported ABI: {abi}')
    if len(blob) < 64 or blob[:6] != b'\x7fELF\x02\x01':
        raise ValueError('Server must be little-endian ELF64')
    kind, machine = struct.unpack_from('<HH', blob, 16)
    entry, phoff = struct.unpack_from('<QQ', blob, 24)
    size, count = struct.unpack_from('<HH', blob, 54)
    if (kind != 3 or machine != ABI_MACHINES[abi] or (require_entry and not entry)
            or size != 56 or not count or phoff + size * count > len(blob)):
        raise ValueError(f'Server is not a {abi} PIE executable; shared-library placeholder rejected')
    headers = [(offset, struct.unpack_from('<IIQQQQQQ', blob, offset))
               for offset in range(phoff, phoff + size * count, size)]
    canonical = bytearray(blob)
    attributes = []
    for offset, header in headers:
        ptype, flags, file_offset, address, physical, file_size, mem_size, alignment = header
        if abi != 'riscv64' or ptype != 0x70000003:  # PT_RISCV_ATTRIBUTES
            continue
        # llvm-strip relocates this non-allocated attribute section. Only its
        # file offset may vary; retain all header fields and compare its bytes.
        if (address or physical or flags != 4 or alignment != 1 or not file_size
                or file_size != mem_size or file_offset + file_size > len(blob)):
            raise ValueError('Invalid RISC-V attribute segment')
        for _, load in headers:
            if load[0] == 1 and file_offset < load[2] + load[5] and load[2] < file_offset + file_size:
                raise ValueError('RISC-V attributes overlap a loaded segment')
        struct.pack_into('<Q', canonical, offset + 8, 0)
        attributes.append(blob[file_offset:file_offset + file_size])
    segments = []
    entry_executable = False
    for offset in range(phoff, phoff + size * count, size):
        ptype, flags, file_offset, address, _, file_size, mem_size, alignment = struct.unpack_from('<IIQQQQQQ', blob, offset)
        if ptype != 1:
            continue
        if file_offset + file_size > len(blob):
            raise ValueError('Truncated ELF load segment')
        if minimum_page_size and (alignment < minimum_page_size or address % minimum_page_size != file_offset % minimum_page_size):
            raise ValueError(f'ELF load segment is not aligned for {minimum_page_size}-byte pages')
        entry_executable |= bool(flags & 1 and address <= entry < address + file_size)
        payload = canonical[file_offset:file_offset + file_size]
        if file_offset == 0:
            # llvm-strip updates only ELF section-table metadata in the loaded header.
            payload[40:48] = bytes(8)
            payload[58:64] = bytes(6)
        segments.append((address, flags, mem_size, bytes(payload)))
    if require_entry and not entry_executable:
        raise ValueError('Server entry point is outside executable load segments')
    if not require_entry and (entry or not any(segment[1] & 1 for segment in segments)):
        raise ValueError('Expected shared library with executable code and no PIE entry')
    return entry, segments, attributes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path)
    parser.add_argument('--apk-root', type=Path, default=Path('app/build'))
    parser.add_argument('--variant', choices=('debug', 'release'), default='release')
    parser.add_argument('--abi', choices=tuple(ABI_MACHINES), default='arm64-v8a')
    output = parser.add_mutually_exclusive_group()
    output.add_argument('--write-apk-path-file', type=Path)
    output.add_argument('--stage-gradle-apk', type=Path, help='Verify and stage the single ABI-matching Gradle output outside the build root')
    parser.add_argument('--executable', type=Path, required=True)
    parser.add_argument('--tcpdump-executable', type=Path)
    parser.add_argument('--graphics-path-library', type=Path)
    args = parser.parse_args()
    if args.stage_gradle_apk is not None:
        if args.apk is not None or args.stage_gradle_apk.resolve().is_relative_to(args.apk_root.resolve()):
            parser.error('Staging requires Gradle discovery and a destination outside the build root')
        apk_path = find_final_apk(args.apk_root, args.variant, args.abi)
    else:
        apk_path = args.apk if args.apk is not None else find_apk(args.apk_root, args.variant)
    tcpdump = args.tcpdump_executable or Path(f'tcpdump/build/generated/tcpdumpJniLibs/{args.variant}/{args.abi}/libtcpdump_exec.so')
    with zipfile.ZipFile(apk_path) as apk:
        for name, executable in (('webserver', args.executable), ('tcpdump', tcpdump)):
            packaged = apk.read(f'lib/{args.abi}/lib{name}_exec.so')
            # AGP strips section/symbol tables; PT_LOAD contents and entry must still match.
            if load_segments(packaged, args.abi, 16384) != load_segments(executable.read_bytes(), args.abi, 16384):
                raise ValueError(f'Packaged {name} differs from this variant\'s generated executable')
            print(f'Verified {args.abi} executable {name}, entry={load_segments(packaged, args.abi)[0]:#x}, '
                  f'bytes={len(packaged)}, sha256={hashlib.sha256(packaged).hexdigest()}')
        if args.abi == 'riscv64':
            library = args.graphics_path_library or Path(
                f'webserver/build/intermediates/ndkBuild/{args.variant}/obj/local/riscv64/libandroidx.graphics.path.so')
            packaged = apk.read('lib/riscv64/libandroidx.graphics.path.so')
            if b'libc++_shared.so\0' in packaged:
                raise ValueError('RISC-V graphics-path must not depend on the 4KB prebuilt C++ runtime')
            if 'lib/riscv64/libc++_shared.so' in apk.namelist():
                raise ValueError('Unneeded prebuilt RISC-V C++ runtime must not be packaged')
            if load_segments(packaged, args.abi, 16384, False) != load_segments(library.read_bytes(), args.abi, 16384, False):
                raise ValueError('Packaged graphics-path differs from this variant\'s generated library')
            print(f'Verified {args.abi} shared library androidx.graphics.path, '
                  f'bytes={len(packaged)}, sha256={hashlib.sha256(packaged).hexdigest()}')
    if args.stage_gradle_apk:
        # No old file is accepted if the caller accidentally reuses a stage.
        with apk_path.open('rb') as source, args.stage_gradle_apk.open('xb') as staged:
            shutil.copyfileobj(source, staged)
    if args.write_apk_path_file:
        args.write_apk_path_file.write_text(str(apk_path) + '\n', encoding='utf-8')


if __name__ == '__main__':
    main()
