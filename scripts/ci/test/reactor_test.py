"""Exercise the selected Maven installation offline, including failure propagation."""
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from prepare_reactor import prepare


class ReactorTest(unittest.TestCase):
    def test_parallel_build(self):
        with tempfile.TemporaryDirectory(prefix='parallel maven ') as directory:
            root = Path(directory)
            extension = root / 'extension'
            prepare(extension, Path(__file__).resolve().with_name('ReactorProbe.java'))
            with (extension / 'META-INF/sisu/javax.inject.Named').open('a', encoding='utf8') as index:
                index.write('build.ReactorProbe\n')

            projects = {'cheap': [], 'tail': ['cheap'], 'PixivDownload': [], 'right': [],
                        'long': ['PixivDownload', 'right'], 'join': ['tail', 'long'], 'end': ['long', 'join']}
            modules = ''.join(f'<module>{name}</module>' for name in projects)
            common = '<groupId>top.sywyar.lovepopup</groupId><version>1</version>'
            pom = '<project><modelVersion>4.0.0</modelVersion>' + common + '<packaging>pom</packaging>'
            (root / 'pom.xml').write_text(
                pom + f'<artifactId>root</artifactId><modules>{modules}</modules></project>', encoding='utf8')
            for name, parents in projects.items():
                (root / name).mkdir()
                dependencies = ''.join(f'<dependency>{common}<artifactId>{p}</artifactId></dependency>' for p in parents)
                weight = '<properties><reactor.weight>10</reactor.weight></properties>' if name == 'long' else ''
                (root / name / 'pom.xml').write_text(
                    pom + f'<artifactId>{name}</artifactId>{weight}<dependencies>{dependencies}</dependencies></project>',
                    encoding='utf8')

            def build(succeeds, *selection):
                events = root / 'events'
                events.unlink(missing_ok=True)
                marker = root / 'app-ready'
                marker.unlink(missing_ok=True)
                result = subprocess.run([shutil.which('mvn'), '-B', '-o', '-ntp', '-fae', '-T', '2', '-b', 'critical',
                                         f'-Dmaven.ext.class.path={extension}', f'-Dmaven.repo.local={root / "repo"}',
                                         f'-Dreactor.appReady={marker}', '-pl', *selection, 'validate'], cwd=root, stdout=subprocess.PIPE,
                                        stderr=subprocess.STDOUT, encoding='utf8', errors='replace')
                self.assertEqual(result.returncode == 0, succeeds, result.stdout)
                self.assertTrue(events.is_file(), result.stdout)
                observed = events.read_text(encoding='utf8').splitlines()
                self.assertEqual(marker.is_file(), 'PixivDownload ProjectSucceeded' in observed, result.stdout)
                return observed

            events = build(True, ':join', '-am')
            self.assertCountEqual(events[:2], ['PixivDownload ProjectStarted', 'right ProjectStarted'])
            selected = projects.keys() - {'end'}
            self.assertCountEqual(events, [f'{p} Project{s}' for p in selected for s in ('Started', 'Succeeded')])
            for child in selected:
                for parent in projects[child]:
                    self.assertLess(events.index(parent + ' ProjectSucceeded'), events.index(child + ' ProjectStarted'))

            # Maven can report the same downstream twice when both intermediate paths are filtered out.
            filtered = build(True, ':PixivDownload,:right,:end')
            self.assertCountEqual(filtered[:4], [f'{p} Project{s}' for p in ('PixivDownload', 'right')
                                                  for s in ('Started', 'Succeeded')])
            self.assertEqual(filtered[4:], ['end ProjectStarted', 'end ProjectSucceeded'])

            broken = root / 'PixivDownload/pom.xml'
            plugin = f"""<build><plugins><plugin>{common}<artifactId>missing</artifactId>
                <executions><execution><phase>validate</phase><goals><goal>fail</goal></goals></execution></executions>
                </plugin></plugins></build>"""
            broken.write_text(broken.read_text(encoding='utf8').replace('</project>', plugin + '</project>'),
                              encoding='utf8')
            self.assertCountEqual(build(False, ':join', '-am'), [
                'PixivDownload ProjectStarted', 'PixivDownload ProjectFailed', 'right ProjectStarted', 'right ProjectSucceeded',
                'cheap ProjectStarted', 'cheap ProjectSucceeded', 'tail ProjectStarted', 'tail ProjectSucceeded',
                'long ProjectSkipped', 'join ProjectSkipped',
            ])


if __name__ == '__main__':
    unittest.main()
