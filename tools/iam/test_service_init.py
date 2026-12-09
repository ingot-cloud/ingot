"""空库初装文件只保留正式结构和种子。"""

import unittest

from service_init import check


class ServiceInitTest(unittest.TestCase):
    def test_committed_init_files_keep_formal_seeds_only(self):
        check()


if __name__ == '__main__':
    unittest.main()
