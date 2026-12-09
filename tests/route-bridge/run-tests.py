#!/usr/bin/env python3
"""Compile the REAL RouteBridge.kt with minimal JVM doubles, then isolate cases by JVM."""
import argparse
import hashlib
import os
from pathlib import Path
import shlex
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
PRODUCTION = ROOT / 'app/src/main/java/io/github/cobylinweiqi/fakeloc/xposed/RouteBridge.kt'
TOOLS = Path('/var/minis/workspace/route-lab-integration/.tools')
CASES = [
    'first-fetch', 'zero-clock-first-fetch', 'async-single-flight', 'cache-throttle',
    'missing-backoff', 'expired-cache', 'source-age', 'stop-clears-cache',
    'error-clears-cache', 'invalidate-inflight', 'self-exemption', 'missing-context',
    'reject-future', 'reject-stale', 'reject-zero-time', 'reject-protocol',
    'reject-stopped', 'reject-nan-lat', 'reject-infinite-lon', 'reject-nonnumeric-lat',
    'reject-null-lat', 'reject-missing-lon', 'provider-priority', 'tcp-fallback', 'tcp-malformed',
]

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('cases', nargs='*', help='case names; omitted runs all')
    parser.add_argument('--list', action='store_true')
    parser.add_argument('--no-tcp', action='store_true', help='omit cases binding real 127.0.0.1:21819')
    args = parser.parse_args()
    if args.list:
        print('\n'.join(CASES)); return 0
    cases = args.cases or CASES
    unknown = set(cases) - set(CASES)
    if unknown:
        parser.error(f'unknown cases: {sorted(unknown)}')
    if args.no_tcp:
        cases = [c for c in cases if c not in {'provider-priority', 'tcp-fallback', 'tcp-malformed'}]
    java_home = Path(os.environ.get('ROUTE_TEST_JAVA_HOME', '/usr/lib/jvm/java-11-openjdk'))
    java = str(java_home / 'bin/java')
    kotlinc = os.environ.get('ROUTE_TEST_KOTLINC', str(TOOLS / 'kotlinc/bin/kotlinc'))
    json_jar = Path(os.environ.get('ROUTE_TEST_JSON_JAR', str(TOOLS / 'json-20240303.jar')))
    env = os.environ.copy()
    env['JAVA_HOME'] = str(java_home)
    env['PATH'] = str(java_home / 'bin') + ':' + env.get('PATH', '')
    build = HERE / '.build'
    build.mkdir(exist_ok=True)
    artifact = build / 'route-bridge-tests.jar'
    digest = hashlib.sha256(PRODUCTION.read_bytes()).hexdigest()
    sources = sorted((HERE / 'stubs').glob('*.kt')) + sorted(HERE.glob('*.kt')) + [PRODUCTION]
    command = [kotlinc, '-jvm-target', '11', '-classpath', str(json_jar), '-include-runtime',
               '-d', str(artifact)] + [str(path) for path in sources]
    print('REAL PRODUCTION:', PRODUCTION, flush=True)
    print('SOURCE SHA256:', digest, flush=True)
    print('COMPILE:', shlex.join(command), flush=True)
    compiled = subprocess.run(command, env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=120)
    print(compiled.stdout, end='', flush=True)
    (build / 'compile.log').write_text(compiled.stdout)
    if compiled.returncode:
        return compiled.returncode
    if hashlib.sha256(PRODUCTION.read_bytes()).hexdigest() != digest:
        print('FAIL production changed during compilation; rerun for an unambiguous snapshot'); return 2
    results = []
    for name in cases:
        command = [java, '-cp', str(artifact) + os.pathsep + str(json_jar),
                   'io.github.cobylinweiqi.fakeloc.xposed.RouteBridgeBehaviorTestKt', name]
        print('RUN:', shlex.join(command), flush=True)
        start = time.monotonic()
        try:
            run = subprocess.run(command, env=env, text=True, stdout=subprocess.PIPE,
                                 stderr=subprocess.STDOUT, timeout=8)
            ok, output = run.returncode == 0, run.stdout
        except subprocess.TimeoutExpired as exc:
            ok, output = False, f'FAIL {name}: JVM did not terminate in 8 seconds\n{exc}'
        (build / (name + '.log')).write_text(output)
        status = 'PASS' if ok else 'FAIL'
        results.append((name, ok))
        print(f'{status} {name} ({time.monotonic() - start:.3f}s)', flush=True)
        if not ok:
            print(output, end='' if output.endswith('\n') else '\n', flush=True)
    report = '\n'.join(f'{"PASS" if ok else "FAIL"} {name}' for name, ok in results)
    report += f'\nTOTAL {sum(ok for _, ok in results)}/{len(results)} PASS\nSOURCE SHA256 {digest}\n'
    report += 'reference_values.txt: 未找到，未对照\n'
    (build / 'results.txt').write_text(report)
    print(report, end='', flush=True)
    if hashlib.sha256(PRODUCTION.read_bytes()).hexdigest() != digest:
        print('WARNING production changed after compilation; results describe recorded SHA256 only')
    return 0 if all(ok for _, ok in results) else 1

if __name__ == '__main__':
    sys.exit(main())
