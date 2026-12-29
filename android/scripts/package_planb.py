#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""从签名 APK 和原生产物生成无需电脑运行时依赖的 Plan B 安装 ZIP。"""
from pathlib import Path
import argparse
import hashlib
import json
import shutil
import zipfile
import subprocess
import tarfile
from build_environment import ROOT


def main():
    """校验产物并打包脚本、校验清单和许可证，不包含任何设备认证材料。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path, required=True)
    parser.add_argument('--selinux', type=Path, required=True,
                        help='build_planb_selinux.py generated candidate directory')
    parser.add_argument('--homevision', action='store_true', help='Package the HomeVision APK and target its private app directory')
    args = parser.parse_args()
    output = ROOT/'outputs/planb'
    output.mkdir(parents=True, exist_ok=True)
    bundle = output/'Shairport-Sync-Android-0.3.0-PlanB-SELinux-candidate-armv7-api27'
    if args.homevision:
        bundle = output/'HomeVision-PlanB-armv7-api27'
    if bundle.exists():
        shutil.rmtree(bundle)
    payload = bundle/'payload'
    payload.mkdir(parents=True)
    with zipfile.ZipFile(args.apk) as apk:
        manifest = json.loads(apk.read('assets/installer/manifest.json'))
        for name in [*manifest['sha256'], 'manifest.json', 'SHA256SUMS']:
            if '/' in name or name.startswith('.'):
                raise ValueError('Invalid native artifact name')
            data = apk.read('assets/installer/'+name)
            if name in manifest['sha256'] and hashlib.sha256(data).hexdigest() != manifest['sha256'][name]:
                raise ValueError('APK native artifact checksum mismatch: '+name)
            (payload/name).write_bytes(data)
    shutil.copy2(args.apk, payload/'app.apk')
    shutil.copy2(ROOT/'outputs/armv7-api27/sps-managerd', payload/'sps-managerd')
    for name in ['device-install.sh', 'selinux-device.sh', 'sps-manager.rc']:
        shutil.copy2(ROOT/'planb'/name, payload/name)
    if args.homevision:
        # 在生成校验清单之前固定宿主，Windows 与 macOS 使用同一个设备端脚本。
        script = payload/'device-install.sh'
        script.write_text(script.read_text().replace('HOST_APP=org.shairport.sync.android', 'HOST_APP=tech.pixelw.homevision', 1))
    policy_manifest = json.loads((args.selinux/'manifest.json').read_text())
    for item in policy_manifest['files']:
        data = (args.selinux/item['file']).read_bytes()
        if hashlib.sha256(data).hexdigest() != item['candidate_sha256']:
            raise ValueError('SELinux candidate differs: '+item['file'])
        (payload/item['file']).write_bytes(data)
    for name in ['selinux-files.txt', 'selinux-fingerprint.txt', 'selinux-inputs.txt']:
        shutil.copy2(args.selinux/name, payload/name)
    shutil.copy2(args.selinux/'manifest.json', payload/'selinux-manifest.json')
    shutil.copy2(args.selinux/'assertion-review.diff', payload/'selinux-assertion-review.diff')
    (payload/'version.txt').write_text(manifest['version']+'\n')
    # 每个负载均纳入校验，认证材料始终由设备上的 App 生成。
    sums = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(payload.iterdir())}
    (payload/'PAYLOAD.SHA256SUMS').write_text(''.join(d+'  '+n+'\n' for n,d in sums.items()))
    shutil.copy2(ROOT/'planb/install.sh', bundle/'install.sh')
    (bundle/'install.sh').chmod(0o755)
    (bundle/'install.bat').write_bytes((ROOT/'planb/install.bat').read_text().replace('\r\n','\n').replace('\n','\r\n').encode('ascii'))
    shutil.copy2(ROOT/'docs/PLAN_B.md', bundle/'README.md')
    shutil.copy2(ROOT/'NOTICE.md', bundle/'NOTICE.md')
    shutil.copy2(ROOT/'LICENSE', bundle/'LICENSE')
    licenses = bundle/'licenses'
    licenses.mkdir()
    for name in ['libplist','libconfig','openssl']:
        source=ROOT/'licenses/dependencies'/name
        if source.exists(): shutil.copytree(source,licenses/name)
    source = bundle/'source'
    source.mkdir()
    for name in ['sps-managerd.c','device-install.sh','selinux-device.sh','install.sh','install.bat','sps-manager.rc']:
        shutil.copy2(ROOT/'planb'/name,source/name)
    shutil.copytree(ROOT/'planb/selinux', source/'selinux')
    shutil.copy2(ROOT/'scripts/build_planb.py', source/'build_planb.py')
    shutil.copy2(ROOT/'scripts/build_planb_selinux.py', source/'build_planb_selinux.py')
    object_file=ROOT/'outputs/armv7-api27/sps-managerd.o'
    if object_file.exists(): shutil.copy2(object_file,source/'sps-managerd.o')
    for name, original in [('shairport-sync-COPYING',ROOT.parent/'COPYING'), ('nqptp-COPYING',ROOT/'nqptp/COPYING')]:
        if original.exists(): shutil.copy2(original,licenses/name)
    # 携带本次实际源代码快照，排除缓存、产物、符号链接与可能的认证材料。
    repository=ROOT.parent
    files=subprocess.check_output(['git','ls-files','-c','-o','--exclude-standard','-z'],cwd=repository).decode().split('\0')
    with tarfile.open(source/'project-source.tar.gz','w:gz') as archive:
        for name in sorted(set(files)):
            path=repository/name
            if not name or not path.is_file() or path.is_symlink(): continue
            if path.suffix.lower() in {'.key','.pem','.jks','.keystore','.p12','.crt','.apk','.so','.a','.o'}: continue
            if any(part in {'work','outputs','build','.gradle','.git'} for part in path.parts): continue
            archive.add(path,arcname='shairport-sync-android/'+name,recursive=False)
    (source/'RELINK.md').write_text('管理程序对象文件为 ARMv7/API27 PIE 对象。可使用锁定 NDK 的 armv7a-linux-androideabi27-clang -pie sps-managerd.o -L<重建的依赖目录>/lib -lplist-2.0 -lcrypto -ldl -lm -Wl,-z,relro,-z,now -o sps-managerd 重新链接。完整源码快照在 project-source.tar.gz；依赖地址和版本在其 android/dependencies.lock.json。实际设备改动不包含在源码快照中。\n')
    target=output/(bundle.name+'.zip')
    with zipfile.ZipFile(target,'w',zipfile.ZIP_DEFLATED) as archive:
        for path in sorted(bundle.rglob('*')):
            if path.is_file(): archive.write(path,path.relative_to(bundle.parent))
    (output/(target.name+'.sha256')).write_text(hashlib.sha256(target.read_bytes()).hexdigest()+'  '+target.name+'\n')
    print(target)

if __name__ == '__main__':
    main()
