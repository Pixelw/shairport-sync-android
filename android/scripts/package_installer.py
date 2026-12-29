#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""生成带完整性清单的 APK assets；原生产物必须先从本仓库构建。"""
from pathlib import Path
import sys
import hashlib
import json
import shutil
import subprocess
ROOT = Path(__file__).resolve().parent.parent

def main():
    """按内容摘要生成不可变版本号，不把二进制或认证材料提交到仓库。"""
    output = Path(sys.argv[1]) if len(sys.argv) > 1 else ROOT / 'app/build/generated/installerAssets/installer'
    output.mkdir(parents=True, exist_ok=True)
    sources = {name: ROOT/'outputs/armv7-api27'/name for name in ('shairport-sync', 'nqptp', 'config-check')}
    sources.update({name: ROOT/'installer'/name for name in ('manager.sh', 'default.conf')})
    hashes = {}
    for name, source in sources.items():
        if not source.is_file():
            raise SystemExit('Build native package first: python3 android/scripts/build.py --offline; missing '+str(source))
        shutil.copy2(source, output/name)
        hashes[name] = hashlib.sha256(source.read_bytes()).hexdigest()
    identity = hashlib.sha256(json.dumps(hashes, sort_keys=True).encode()).hexdigest()[:16]
    manifest = {'version': '1.0.0-'+identity+'-armeabi-v7a', 'abi': 'armeabi-v7a', 'minApi': 27,
                'protocol': 2, 'source': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip(),
                'sourceDirty': bool(subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT)), 'sha256': hashes}
    (output/'manifest.json').write_text(json.dumps(manifest, indent=2)+'\n')
    (output/'SHA256SUMS').write_text(''.join(value+'  '+name+'\n' for name, value in hashes.items()))
    print('Packaged '+manifest['version'])

if __name__ == '__main__':
    main()
