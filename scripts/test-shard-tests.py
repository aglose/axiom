#!/usr/bin/env python3
import json
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).with_name('shard-tests.py')


class ShardTest(unittest.TestCase):
    def test_matrix(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            history, plan, results, success, fake = (root / x for x in ['ids', 'plan', 'parts', 'ok', 'axiom'])
            history.write_text('A#t\t10000000\nA#u\t10000000\nB#t\t20000000\n')
            selected = root / "selected"
            selected.write_text('A#t\nA#u\nB#t\n')
            fake.write_text("""#!/usr/bin/env python3
import sys
from pathlib import Path
arg = lambda k: sys.argv[sys.argv.index(k)+1]
ids = Path(arg('--tests')[1:]).read_text().splitlines()
Path(arg('--reconcile-out')).write_text('id\\toutcome\\ttasks\\tinvocations\\tdetail\\n' + ''.join(t + '\\tpassed\\t1\\t1\\t\\n' for t in ids))
""")
            fake.chmod(0o755)

            def call(command, *args, ok=True):
                proc = subprocess.run(['python3', SCRIPT, command, '--run-id', 'job', '--revision', 'head',
                                       '--plan', plan, *(['--selected', selected] if command != 'run' else []), *args], capture_output=True)
                self.assertEqual(ok, proc.returncode == 0, proc.stderr)

            for overhead, count in [('100', 1), ('1', 2)]:
                call('plan', '--machines', '8', '--transfer', overhead, '--history', history)
                shards = json.loads(plan.read_text())['shards']
                self.assertEqual(count, len(shards))
                self.assertTrue(any(set(s) >= {'A#t', 'A#u'} for s in shards))
            join = ['join', '--results', results, '--success', success]
            for i in range(2):
                call('run', '--index', str(i), '--manifest', 'manifest', '--build-status', 'stamp',
                     '--results', results, '--axiom', fake)
                call(*join, ok=i == 1)
                self.assertEqual(success.is_file(), i == 1)
            selected.write_text('A#t\n')
            call(*join, ok=False)
            self.assertFalse(success.exists())
            selected.write_text('A#t\nA#u\nB#t\n')
            (results / '0.json').write_bytes((results / '1.json').read_bytes())
            call(*join, ok=False)
            self.assertFalse(success.exists())
            fake.write_text('#!/bin/sh\nexit 1\n')
            call('run', '--index', '1', '--manifest', 'manifest', '--build-status', 'stamp',
                 '--results', results, '--axiom', fake, ok=False)
            self.assertFalse((results / '1.json').exists())


if __name__ == '__main__':
    unittest.main()
