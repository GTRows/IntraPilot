import unittest
from verify_idea_targets import REQUIRED, validate


class MatrixTest(unittest.TestCase):
    def test_marketplace_and_minimum(self):
        validate({build: "Compatible. Experimental API" for build in REQUIRED})

    def test_patch_or_edition_mismatch(self):
        for target, replacement in (("IU-253.33813.136", "IU-253.33813.120"),
                                    ("IU-252.28539.187", "IC-252.28539.187")):
            builds = REQUIRED.difference([target]).union([replacement])
            with self.assertRaises(ValueError):
                validate(dict.fromkeys(builds, "Compatible."))

    def test_missing_and_critical(self):
        with self.assertRaises(ValueError):
            validate({})
        for build in REQUIRED:
            with self.assertRaises(ValueError):
                validate({**dict.fromkeys(REQUIRED, "Compatible."), build: "12 compatibility problems."})
