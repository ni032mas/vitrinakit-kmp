import hashlib
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch


publish = runpy.run_path(str(Path(__file__).with_name('resume-publication.py')))['publish_missing']


class ResumePublicationTest(unittest.TestCase):
    def test_registry_sidecars_are_checked_not_overwritten(self):
        data = b'published jar'
        digest = hashlib.sha256(data).hexdigest().encode()
        remote = {}
        writes = []

        def transfer(key, source=None):
            if source is None:
                return remote.get(key)
            writes.append(key)
            remote[key] = source.read_bytes()
            remote[key + '.sha256'] = digest

        with tempfile.TemporaryDirectory() as directory, patch.dict(publish.__globals__, transfer=transfer):
            root = Path(directory)
            jar = root / 'artifact.jar'
            checksum = root / 'artifact.jar.sha256'
            jar.write_bytes(data)
            checksum.write_bytes(digest)
            publish(root, [jar, checksum])
            self.assertEqual(writes, [jar.name])
            remote[checksum.name] = b'unexpected'
            for path in (checksum, jar):
                with self.assertRaisesRegex(RuntimeError, 'Concurrent publication'):
                    publish(root, [path])
            self.assertEqual(writes, [jar.name])


if __name__ == '__main__':
    unittest.main()
