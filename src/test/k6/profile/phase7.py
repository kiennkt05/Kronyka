"""Run a complete workload family across versions in one private Kaggle CPU session."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile

BUNDLE = "1804f58fa5ef8e0a1e730d73ee7fdbf95d1bf226466e2f90975171a200a80fb3"
REVISION = "e40450241e977aac570f0669235ac98ff967d141"
DRIVER = """
import kaggle_v3 as runner
import os
base = runner.matrix
def selected(version, quick):
    for case in base(version, quick):
        scale = case[0].startswith(('mixed-vus-', 'write-heavy-vus-')) or case[0] in (
            'mixed-spike', 'mixed-arrival', 'dutch-race', 'vickrey-backlog')
        if scale == (os.environ['FAMILY']=='scale'):
            yield case
runner.matrix = selected
runner.main()
"""
LOGIN_DRIVER = """
import kaggle_v3 as runner
def clients(version, quick):
    for rate in (15, 20, 40):
        yield f"distributed-{rate}", "login-spike", dict(
            LOAD_MODEL="parallel-arrival", LOGIN_RATE=rate, LOGIN_VUS=4*rate,
            ARRIVAL_RATE=rate+10, VUS=4*rate+26, WORK_SECONDS=60,
            K6_LOCAL_IPS=",".join(f"127.0.0.{i}" for i in range(2, 22)))
runner.matrix = clients
runner.main()
"""


def family_versions(family):
    shared = ['v1', 'v2-single', 'v2-dual', 'v3-direct', 'v3-cache', 'v3-final']
    return {
        'core': ['v0', *shared, 'v3-limiter', 'v3-bulkhead'],
        'scale': shared,
        'login': ['v2-dual', 'v3-direct', 'v3-cache', 'v3-limiter', 'v3-bulkhead', 'v3-final'],
    }[family]


def family_matrix(family, version):
    """Independently reconstruct the expected cases for archived notebook audits."""
    from kaggle_v3 import matrix
    if version not in family_versions(family):
        raise ValueError(version)
    if family == 'login':
        for rate in (15, 20, 40):
            yield f'distributed-{rate}', 'login-spike', dict(
                LOGIN_RATE=rate, LOGIN_VUS=rate*4, WORK_SECONDS=60, LOAD_MODEL='parallel-arrival',
                ARRIVAL_RATE=rate+10, VUS=rate*4+26,
                K6_LOCAL_IPS=','.join(f'127.0.0.{i}' for i in range(2, 22)))
        return
    scale = {'mixed-vus-20', 'mixed-vus-100', 'mixed-vus-500', 'mixed-vus-1000',
             'mixed-spike', 'mixed-arrival', 'write-heavy-vus-100', 'dutch-race', 'vickrey-backlog'}
    for case in matrix(version, False):
        if (case[0] in scale) == (family == 'scale'):
            yield case


def run(family):
    versions = ' '.join(family_versions(family))
    driver = LOGIN_DRIVER if family == 'login' else DRIVER
    bundle, = Path('/kaggle/input').rglob('kronyka-v3.bundle')
    if hashlib.sha256(bundle.read_bytes()).hexdigest() != BUNDLE:
        raise ValueError('Unexpected inputs')
    out = Path('/kaggle/working') / family
    out.mkdir()
    limits = {k: (Path('/sys/fs/cgroup') / k).read_text().strip() for k in ('cpu.max','memory.max')}
    if limits != {'cpu.max':'400000 100000','memory.max':'32212254720'}:
        raise RuntimeError(limits)
    info = dict(limits=limits, family=family, revision=REVISION, bundle=BUNDLE,
                cpu=subprocess.check_output(['lscpu'],text=True), driver=driver)
    (out/'environment.json').write_text(json.dumps(info,indent=2))
    with tempfile.TemporaryDirectory() as work:
        lab = Path(work)
        with tarfile.open(bundle) as archive:
            archive.extractall(lab, filter='data')
        scripts = lab/'src/test/k6'
        (scripts/'profile/family.py').write_text(driver)
        boot = (scripts/'run_kaggle_v3.sh').read_text()
        assert boot.count('profile/kaggle_v3.py') == 1
        (scripts/'family.sh').write_text(boot.replace('profile/kaggle_v3.py','profile/family.py'))
        env = dict(os.environ, KAGGLE_WORK_DIR=work, BENCHMARK_SUITE='full',
                   BENCHMARK_VERSIONS=versions, FAMILY=family)
        env.pop('SPRING_APPLICATION_JSON', None)
        with (out/'runner.log').open('w') as log:
            proc = subprocess.run(['bash',scripts/'family.sh'],cwd=lab,env=env,
                                  stdout=log,stderr=subprocess.STDOUT)
        print((out/'runner.log').read_text()[-2000:],flush=True)
        hashes = {}
        for file in lab.glob('kronyka-c06-results.*.tar.gz'):
            with file.open('rb') as f:
                i = 0
                while chunk := f.read(256 * 1024**2):
                    part = f'{file.name}.{i:03}'
                    (out/part).write_bytes(chunk)
                    hashes[part] = hashlib.sha256(chunk).hexdigest()
                    i += 1
            file.unlink()
        (out/'hashes.json').write_text(json.dumps(hashes,indent=2))
        (out/'exit.txt').write_text(str(proc.returncode))
