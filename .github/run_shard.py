"""Split Linux integration tests by case, including cases in the same file."""

import os
import sys
import unittest


def cases(suite):
    for item in suite:
        if isinstance(item, unittest.TestSuite):
            yield from cases(item)
        else:
            yield item


def shard(suite, partition):
    index, count = map(int, partition.split('/'))
    if not 1 <= index <= count:
        raise ValueError(f'Invalid shard: {partition}')
    tests = sorted(cases(suite), key=lambda test: test.id())
    selected = tests[index - 1::count]
    if not selected:
        raise ValueError(f'No tests in shard {partition}')
    return selected


if __name__ == '__main__':
    name, partition = sys.argv[1:]
    directory, pattern = {
        'tui': ('integrations/tui/tests', 'test_*.py'),
        'browser': ('integrations/web/tests', 'browser_test_*.py'),
    }[name]
    loader = unittest.TestLoader()
    suite = loader.discover(directory, pattern=pattern)
    if loader.errors:
        sys.exit('\n'.join(loader.errors))
    tests = shard(suite, partition)
    if name == 'tui':
        # Keep Textual's process isolation, timing reports and diagnostics.
        os.execv(sys.executable, [sys.executable, 'integrations/tui/run_tests.py',
                                  '-j', os.environ['SOS_BUILD_JOBS'], *(test.id() for test in tests)])
    result = unittest.TextTestRunner().run(unittest.TestSuite(tests))
    sys.exit(not result.wasSuccessful())
