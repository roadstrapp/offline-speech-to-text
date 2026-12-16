"""Assemble the cleanup download archive deterministically and print its pins.

Usage: assemble.py LIBRARY MODEL_DIR NATIVE_CRATE TAGGER_CRATE OUTPUT_DIR
"""
import hashlib
import json
import sys
import zipfile
from pathlib import Path

PACK_NAME = 'ostt-cleanup-pack-v1.zip'
MODEL_PINS = {
    'cleanup_tagger_v3.int8.onnx': '432c7dcecd4e28af0f6a54af746636ba760f087ccdd08b239cd8485c68e927b7',
    'runtime.json': '257880bae3920c19d96a77b5e81ed3024762b5f26c0d88775b7bc529e80b4d3c',
    'tokenizer.json': '688b8465db1b50e35d32988347ece2923244b57f4f00db0dffde1b51940ffcbe',
}


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def main():
    library, model, native, tagger, output = map(Path, sys.argv[1:6])
    entries = [('libostt_cleanup_preview.so', library.read_bytes())]
    for name, expected in MODEL_PINS.items():
        data = (model / name).read_bytes()
        if sha256(data) != expected:
            raise SystemExit(f'Pinned model file differs: {name}')
        entries.append((name, data))
    entries += [
        ('LICENSE-HEX', (tagger / 'LICENSE-HEX').read_bytes()),
        ('LICENSE-model-APACHE-2.0', (native / 'LICENSE-model-APACHE-2.0').read_bytes()),
        ('MODEL-NOTICE', (native / 'MODEL-NOTICE').read_bytes()),
    ]
    pack = output / PACK_NAME
    with zipfile.ZipFile(pack, 'w') as archive:
        for name, data in entries:
            info = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o644 << 16
            info.create_system = 3
            archive.writestr(info, data, compresslevel=9)
    data = pack.read_bytes()
    manifest = {
        'file': PACK_NAME,
        'size': len(data),
        'sha256': sha256(data),
        'entries': [{'name': n, 'size': len(d), 'sha256': sha256(d)} for n, d in entries],
    }
    (output / 'pack-manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
    print(json.dumps(manifest, indent=2))


if __name__ == '__main__':
    main()
