"""Compile the opt-in reactor builder against the selected Maven installation."""
import os
import shutil
import subprocess
import sys
from pathlib import Path


def maven_lib():
    mvn = shutil.which('mvn')
    if not mvn:
        raise SystemExit('Maven executable not found')
    for home in (Path(mvn).resolve().parents[1], os.getenv('MAVEN_HOME'), os.getenv('M2_HOME')):
        if home:
            lib = Path(home) / 'lib'
            if (lib / 'maven3-core.jar').is_file() or any(lib.glob('maven-core-3.*.jar')):
                return lib
    raise SystemExit(f'Maven 3 installation not found for the reactor builder: {mvn}')


def prepare(target, *extra_sources):
    if os.pathsep in str(target.resolve()):
        raise SystemExit(f'Invalid extension class path: {target}')
    lib = maven_lib()
    # 不在已有目录加载旧 class 或其它扩展。所有输出仅供同一工作区的本次构建使用。
    target.mkdir(parents=True)
    source = Path(__file__).resolve().parents[2] / 'build-support/reactor/ReactorBuilder.java'
    completed = subprocess.run(['javac', '--release', '17', '-proc:none', '-encoding', 'UTF-8',
                                '-classpath', str(lib / '*'), '-d', target, source, *extra_sources])
    if completed.returncode:
        raise SystemExit(completed.returncode)
    index = target / 'META-INF/sisu/javax.inject.Named'
    index.parent.mkdir(parents=True)
    index.write_text('build.ReactorBuilder\n', encoding='utf8')


if __name__ == '__main__':
    prepare(Path(sys.argv[1]))
