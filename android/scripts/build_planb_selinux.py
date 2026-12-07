#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""从已导出的 LX04 策略生成指纹锁定候选包；不连接设备，不关闭断言。"""
import argparse
import difflib
import hashlib
import json
import re
from pathlib import Path
import subprocess
from build_environment import ROOT


def digest(data):
    """计算文件内容摘要，不依赖主机路径或时间戳。"""
    return hashlib.sha256(data).hexdigest()


def main():
    """核验原始固件材料、构建候选、检查访问边界并输出成套清单。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--raw', type=Path, required=True)
    parser.add_argument('--secilc', type=Path, required=True)
    parser.add_argument('--policy-to-cil', type=Path, required=True)
    parser.add_argument('--check-access', type=Path, required=True)
    parser.add_argument('--output', type=Path, default=ROOT/'outputs/planb/selinux-fix/candidate')
    args = parser.parse_args()
    source = ROOT/'planb/selinux'
    lock = json.loads((source/'lx04-firmware.json').read_text())
    original = {}
    for path, expected in lock['sha256'].items():
        data = (args.raw/path.lstrip('/').replace('/', '__')).read_bytes()
        if digest(data) != expected:
            raise ValueError('Firmware input differs: '+path)
        original[path] = data
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    policy = (source/'lx04.cil').read_bytes()
    contexts = (source/'file_contexts').read_bytes()
    properties = (source/'property_contexts').read_bytes()
    # 五处断言只把本项目新增的执行类型交给新断言保护；原有类型的断言不变。
    exceptions = {
        '/system/etc/selinux/plat_sepolicy.cil': ['base_typeattr_13', 'base_typeattr_29', 'appdomain'],
        '/vendor/etc/selinux/nonplat_sepolicy.cil': ['base_typeattr_13_27_0', 'base_typeattr_29_27_0'],
    }
    patched = dict(original)
    review = []
    for path, subjects in exceptions.items():
        text = original[path].decode()
        for subject in subjects:
            old = f'(neverallow {subject} exec_type (file '
            if text.count(old) != 1:
                raise ValueError('Unexpected assertion layout: '+subject)
            text = text.replace(old, f'(neverallow {subject} sps_manager_existing_exec_type (file ')
        review.extend(difflib.unified_diff(original[path].decode().splitlines(True), text.splitlines(True),
                                         fromfile=path+'.original', tofile=path+'.candidate'))
        patched[path] = text.encode()
    # 自有类型定义放入 vendor CIL；平台与 vendor 作为同一构建单元编译。
    vendor = '/vendor/etc/selinux/nonplat_sepolicy.cil'
    patched[vendor] += b'\n'+policy
    patched['/vendor/etc/selinux/nonplat_file_contexts'] += b'\n'+contexts
    patched['/vendor/etc/selinux/nonplat_property_contexts'] += b'\n'+properties
    plat = '/system/etc/selinux/plat_sepolicy.cil'
    mapping = '/system/etc/selinux/mapping/27.0.cil'
    ident = (digest(patched[plat]+original[mapping])+'\n').encode()
    patched['/system/etc/selinux/plat_and_mapping_sepolicy.cil.sha256'] = ident
    patched['/vendor/etc/selinux/precompiled_sepolicy.plat_and_mapping.sha256'] = ident
    writable = [plat, '/system/etc/selinux/plat_and_mapping_sepolicy.cil.sha256', vendor,
                '/vendor/etc/selinux/nonplat_file_contexts', '/vendor/etc/selinux/nonplat_property_contexts',
                '/vendor/etc/selinux/precompiled_sepolicy',
                '/vendor/etc/selinux/precompiled_sepolicy.plat_and_mapping.sha256']
    names = {p: 'selinux-'+Path(p).name for p in writable}
    for p in writable:
        if not p.endswith('/precompiled_sepolicy'):
            (output/names[p]).write_bytes(patched[p])
    mapping_file = output/'mapping-27.0.cil'
    mapping_file.write_bytes(original[mapping])
    command = [str(args.secilc.resolve()), '-M', 'true', '-G', '-c', str(lock['policy_version']),
               str(output/names[plat]), str(mapping_file), str(output/names[vendor]),
               '-o', str(output/names['/vendor/etc/selinux/precompiled_sepolicy']),
               '-f', str(output/'compiler.file_contexts')]
    result = subprocess.run(command, capture_output=True)
    (output/'build.log').write_bytes((' '.join(command)+'\n').encode()+result.stdout+result.stderr)
    result.check_returncode()
    compiled = output/names['/vendor/etc/selinux/precompiled_sepolicy']
    normalized = subprocess.check_output([str(args.policy_to_cil.resolve()), str(compiled)])
    (output/'normalized.cil').write_bytes(normalized)
    # proc 文件、Binder 对端和网络 socket 使用进程 SID，其他文件类型使用 object_r。
    domain_match = re.search(rb'^\(typeattributeset domain \(([^\n]+)\)\)$', normalized, re.M)
    if domain_match is None:
        raise ValueError('Compiled policy has no domain attribute membership')
    domains = set(domain_match.group(1).decode().split())
    # 直接计算编译结果中的访问决定，避免仅搜索 CIL 文本漏掉属性继承。
    checks = [
        ('init', 'sps_manager', 'process', 'transition', True),
        ('untrusted_app', 'sps_manager', 'process', 'transition', False),
        ('shell', 'sps_manager', 'process', 'transition', False),
        ('su', 'sps_manager', 'process', 'transition', False),
        ('sps_manager', 'sps_receiver_exec', 'file', 'execute_no_trans', True),
        ('su', 'sps_manager_exec', 'file', 'write', True),
        ('su', 'sps_receiver_exec', 'file', 'relabelto', True),
        ('su', 'shell_exec', 'file', 'write', False),
        ('shell', 'sps_manager_exec', 'file', 'write', False),
        ('sps_manager', 'sps_receiver_exec', 'file', 'write', False),
        ('sps_manager', 'sps_manager_auth_file', 'file', 'read', True),
        ('sps_manager', 'sps_manager_auth_file', 'file', 'write', False),
        ('su', 'sps_manager_auth_file', 'file', 'read', True),
        ('untrusted_app', 'sps_manager_auth_file', 'file', 'read', False),
        ('shell', 'sps_manager_auth_file', 'file', 'read', False),
        ('sps_manager', 'sps_manager_start_mdns_prop', 'property_service', 'set', True),
        ('sps_manager', 'ctl_mdnsd_prop', 'property_service', 'set', False),
        ('sps_manager', 'ctl_default_prop', 'property_service', 'set', False),
        ('sps_manager', 'sps_manager_install_prop', 'property_service', 'set', False),
        ('su', 'sps_manager_install_prop', 'property_service', 'set', True),
        ('sps_manager', 'sps_manager_runtime_file', 'file', 'create', True),
        ('sps_manager', 'sps_manager_runtime_file', 'file', 'map', True),
        ('init', 'sps_manager_runtime_file', 'dir', 'create', True),
        ('sps_manager', 'fwmarkd_socket', 'sock_file', 'write', True),
        ('sps_manager', 'netd', 'unix_stream_socket', 'connectto', True),
        ('netd', 'sps_manager', 'fd', 'use', True),
        ('netd', 'sps_manager', 'tcp_socket', 'setopt', True),
        ('netd', 'sps_manager', 'udp_socket', 'getopt', True),
        ('netd', 'sps_manager_auth_file', 'file', 'read', False),
        ('sps_manager', 'dnsproxyd_socket', 'sock_file', 'write', True),
        ('servicemanager', 'sps_manager', 'dir', 'search', True),
        ('servicemanager', 'sps_manager', 'file', 'read', True),
        ('servicemanager', 'sps_manager', 'file', 'open', True),
        ('servicemanager', 'sps_manager', 'process', 'getattr', True),
        ('servicemanager', 'sps_manager_auth_file', 'file', 'read', False),
        ('sps_manager', 'audioserver_service', 'service_manager', 'find', True),
        ('sps_manager', 'audioserver', 'binder', 'call', True),
        ('audioserver', 'sps_manager', 'binder', 'call', True),
        ('sps_manager', 'system_server', 'binder', 'call', True),
        ('sps_manager', 'system_server', 'binder', 'transfer', True),
        ('system_server', 'sps_manager', 'binder', 'call', False),
        ('system_server', 'sps_manager_auth_file', 'file', 'read', False),
        ('mdnsd', 'sps_manager', 'fd', 'use', True),
        ('mdnsd', 'sps_manager', 'unix_stream_socket', 'read', True),
        ('mdnsd', 'sps_manager', 'unix_stream_socket', 'write', True),
        ('mdnsd', 'sps_manager_auth_file', 'file', 'read', False),
    ]
    evidence = []
    for s, t, cls, permission, expected in checks:
        target = f'u:r:{t}:s0' if t in domains else f'u:object_r:{t}:s0'
        result = subprocess.run([str(args.check_access.resolve()), str(compiled), f'u:r:{s}:s0', target,
                                 cls, permission], capture_output=True, text=True)
        if result.returncode not in (0, 7) or (result.returncode == 0) != expected:
            raise ValueError(f'Access boundary failed: {s} {t} {cls}:{permission}: {result.stdout} {result.stderr}')
        evidence.append({'source': s, 'target': t, 'class': cls, 'permission': permission,
                         'allowed': expected, 'evidence': result.stdout.strip()})
    (output/'access-validation.json').write_text(json.dumps(evidence, indent=2)+'\n')
    (output/'assertion-review.diff').write_text(''.join(review))
    (output/'selinux-fingerprint.txt').write_text(lock['fingerprint']+'\n')
    rows = []
    manifest = []
    for p in writable:
        candidate = (output/names[p]).read_bytes()
        label = 'file_contexts_file' if p.endswith('nonplat_file_contexts') else 'property_contexts_file' if p.endswith('nonplat_property_contexts') else 'sepolicy_file'
        rows.append(f'{p} {names[p]} {digest(original[p])} {digest(candidate)} u:object_r:{label}:s0\n')
        manifest.append({'path': p, 'file': names[p], 'original_sha256': digest(original[p]),
                         'candidate_sha256': digest(candidate), 'label': label, 'mode': '0644', 'uid': 0, 'gid': 0})
    (output/'selinux-files.txt').write_text(''.join(rows))
    # 只读输入也必须匹配；平台 CIL 的摘要与 mapping 一同决定预编译匹配标识。
    invariants = [p for p in original if p not in writable]
    (output/'selinux-inputs.txt').write_text(''.join(f'{p} {digest(original[p])}\n' for p in invariants))
    (output/'manifest.json').write_text(json.dumps({'fingerprint': lock['fingerprint'], 'policy_version': 30,
        'normalized_sha256': digest(normalized), 'scoped_assertion_exceptions': 5,
        'device_validated': False, 'files': manifest}, indent=2)+'\n')
    print(f'PASS: neverallow enabled, {len(checks)} access decisions; candidate: {output}')


if __name__ == '__main__':
    main()
