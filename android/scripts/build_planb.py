#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""使用已锁定依赖构建 Plan B 管理进程，不连接设备。"""
from pathlib import Path
import subprocess
from build_environment import ROOT, ndk_root, toolchain_bin
from build import audit

def main():
    """输出 ARMv7/API27 PIE，并执行与接收器相同的动态导入审计。"""
    ndk = ndk_root()
    tool = toolchain_bin(ndk)
    target = ROOT/'work/target'
    output = ROOT/'outputs/armv7-api27'
    output.mkdir(parents=True, exist_ok=True)
    subprocess.run([str(tool/'armv7a-linux-androideabi27-clang'), '-O2', '-g', '-fPIE',
        '-Wno-deprecated-declarations', '-Wall', '-Wextra', '-c',
        '-I'+str(target/'include'), str(ROOT/'planb/sps-managerd.c'),
        '-o', str(output/'sps-managerd.o')], check=True)
    subprocess.run([str(tool/'armv7a-linux-androideabi27-clang'), '-pie',
        '-Wl,-z,relro,-z,now,--no-undefined', str(output/'sps-managerd.o'), '-L'+str(target/'lib'),
        '-lplist-2.0', '-lcrypto', '-ldl', '-lm', '-o', str(output/'sps-managerd')], check=True)
    audit(output/'sps-managerd', ndk, tool)
    print('PASS: Plan B ARMv7/API27 ELF and import audit')

if __name__ == '__main__':
    main()
