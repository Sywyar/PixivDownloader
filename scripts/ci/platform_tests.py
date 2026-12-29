"""Run the supplemental JUnit tags with an isolated PostgreSQL server."""
import argparse
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path

sys.dont_write_bytecode = True
from surefire_reports import check_test_environment

IMAGES = {
    '17': 'postgres@sha256:d74eeac9a635390a49bc21bd49fccd973de707e2a53a76ac49b552b8712ec46f',
    '18': 'postgres@sha256:74935e72241653ca55e0414067e6d8763aceb8a810eb51b452253ec3dcfc4336',
}
MODULES = {
    'windows': ['app', 'plugin-database-sqlite', 'plugin-download-workbench', 'plugin-gui-swing',
                'plugin-runtime', 'sdk-tools'],
    'postgres': ['app', 'plugin-database-postgresql', 'plugin-notification', 'plugin-novel', 'plugin-translation'],
}


@contextmanager
def container(major, password):
    # Publish only on loopback. Never pass the generated password on the command line.
    cid = subprocess.check_output(
        ['docker', 'run', '--rm', '--detach', '--publish', '127.0.0.1::5432', '--env', 'POSTGRES_PASSWORD',
         IMAGES[major]], env=dict(os.environ, POSTGRES_PASSWORD=password), text=True).strip()
    if not re.fullmatch('[a-f0-9]{64}', cid):
        raise ValueError('Missing PostgreSQL container ID')
    try:
        address = subprocess.check_output(['docker', 'port', cid, '5432/tcp'], text=True).strip()
        if not re.fullmatch(r'127\.0\.0\.1:\d+', address):
            raise ValueError('Unexpected PostgreSQL port binding')
        execute = ['docker', 'exec', cid]
        deadline = time.monotonic() + 60
        while subprocess.call([*execute, 'pg_isready', '-q', '-h', '127.0.0.1', '-U', 'postgres']):
            if time.monotonic() >= deadline:
                raise TimeoutError('PostgreSQL did not become ready')
            time.sleep(0.25)
        yield address, [*execute, 'psql']
    finally:
        subprocess.run(['docker', 'stop', cid], check=True)


@contextmanager
def windows_server(password):
    # Hosted Windows runners provide PostgreSQL. Leave the installed service and its data alone.
    bin_dir = Path(os.environ['PGBIN'])
    root = Path(tempfile.mkdtemp(prefix='platform-pg-'))
    data = root / 'data'
    secret = root / 'password'
    ctl = [bin_dir / 'pg_ctl.exe', '-D', data, '-w']
    port = str(49152 + secrets.randbelow(16384))
    started = False
    try:
        secret.write_text(password + '\n', encoding='utf8')
        subprocess.run([bin_dir / 'initdb.exe', '-D', data, '-U', 'postgres', '-E', 'UTF8', '--no-locale',
                        '--auth=scram-sha-256', f'--pwfile={secret}'], check=True)
        secret.unlink()
        subprocess.run([*ctl, '-l', root / 'server.log', '-o', f'-h 127.0.0.1 -p {port}', 'start'], check=True)
        started = True
        yield f'127.0.0.1:{port}', [bin_dir / 'psql.exe', '-h', '127.0.0.1', '-p', port]
    finally:
        # A timed-out pg_ctl can leave a server running. Never delete its live data directory.
        if started or (data / 'postmaster.pid').exists():
            subprocess.run([*ctl, '-m', 'fast', 'stop'], check=True)
        shutil.rmtree(root)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('target', choices=['windows', *IMAGES])
    parser.add_argument('--app-forks', choices=(1, 2), type=int, default=1)
    args = parser.parse_args()
    check_test_environment()
    native = args.target == 'windows'
    if native and os.name != 'nt':
        sys.exit('Native desktop checks require Windows')
    tag = 'windows' if native else 'postgres'
    projects = ','.join('pixivdownload-' + name for name in MODULES[tag])
    maven = [shutil.which('mvn') or 'mvn', '-B', '-ntp', '-Dexec.skip=true', '-Duser.language=en', '-Duser.country=US']
    # The transfer JVM loads plugin directories outside the app's Maven dependencies.
    fixtures = 'pixivdownload-plugin-pixiv-batch-downloader-import'
    if not native:
        fixtures += ',pixivdownload-plugin-novel,pixivdownload-plugin-notification'
    subprocess.run([*maven, '-T', '2', '-pl', fixtures, '-am', 'process-classes'], check=True)
    password = secrets.token_urlsafe(32)
    with (windows_server(password) if native else container(args.target, password)) as (address, client):
        def query(sql):
            return subprocess.check_output([*client, '-XAt', '-U', 'postgres', '-d', 'postgres', '-c', sql],
                                           env=dict(os.environ, PGPASSWORD=password), text=True).strip()

        version = query('SHOW server_version')
        print(f'{tag} tests using PostgreSQL {version}', flush=True)
        if not native and not version.startswith(args.target + '.'):
            raise ValueError('Wrong PostgreSQL major version')
        env = dict(os.environ, PIXIV_TEST_POSTGRES_URL='jdbc:postgresql://' + address + '/postgres',
                   PIXIV_TEST_POSTGRES_USER='postgres', PIXIV_TEST_POSTGRES_PASSWORD=password)
        options = (['-Dpixivdownload.test.nativeSplash=true', '-Dpixivdownload.test.nativeRecovery=true']
                   if native else ['-Dtranslation.test.database=postgresql'])
        subprocess.run([*maven, '-pl', projects, '-am', 'test', f'-Dgroups={tag}', f'-DforkCount={args.app_forks}',
                        '-Dpixivdownload.test.requirePluginClasses=true', *options], env=env, check=True)
        if query("""SELECT (SELECT count(*) FROM pg_stat_activity
                              WHERE backend_type='client backend' AND pid<>pg_backend_pid())
                          + (SELECT count(*) FROM pg_prepared_xacts)
                          + (SELECT count(*) FROM pg_namespace
                              WHERE nspname !~ '^pg_' AND nspname NOT IN ('public','information_schema'))""") != '0':
            raise RuntimeError('PostgreSQL still owns test clients, transactions or schemas')


if __name__ == '__main__':
    main()
