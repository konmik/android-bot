import faulthandler
import sys
import unittest


class TimedResult(unittest.TextTestResult):
    def startTest(self, test):
        super().startTest(test)
        faulthandler.dump_traceback_later(timeout_seconds, exit=True)

    def stopTest(self, test):
        faulthandler.cancel_dump_traceback_later()
        super().stopTest(test)


if __name__ == "__main__":
    timeout_seconds = int(sys.argv[1])
    suite = unittest.defaultTestLoader.discover(sys.argv[2], pattern="test_*.py")
    result = unittest.TextTestRunner(resultclass=TimedResult, verbosity=0).run(suite)
    sys.exit(not result.wasSuccessful())
