"""Regression tests for the CI Debug signing configuration and verification gates."""

import importlib.util
from pathlib import Path
import unittest


spec = importlib.util.spec_from_file_location("sign_ci_debug", Path(__file__).with_name("sign-ci-debug.py"))
signing = importlib.util.module_from_spec(spec)
spec.loader.exec_module(signing)


class DebugSigningTests(unittest.TestCase):
    def setUp(self):
        self.fingerprint = "ab" * 32
        self.config = {
            signing.KEYSTORE_SECRET: "a2V5c3RvcmU=",
            signing.PASSWORD_SECRET: "a password",
            signing.CERT_VARIABLE: self.fingerprint,
        }

    def test_unconfigured_ci_builds_without_upload(self):
        self.assertIsNone(signing.signing_configuration({}))

    def test_partial_config_is_rejected(self):
        for name in self.config:
            with self.subTest(name=name), self.assertRaises(ValueError):
                signing.signing_configuration({k: v for k, v in self.config.items() if k != name})

    def test_valid_config_normalizes_fingerprint(self):
        self.config[signing.CERT_VARIABLE] = ":".join(["AB"] * 32)
        self.assertEqual(signing.signing_configuration(self.config),
                         (b"keystore", "a password", self.fingerprint))

    def test_bad_base64_and_fingerprint_are_rejected(self):
        for name in (signing.KEYSTORE_SECRET, signing.CERT_VARIABLE):
            with self.subTest(name=name), self.assertRaises(ValueError):
                signing.signing_configuration(dict(self.config, **{name: "invalid!"}))

    def test_exactly_one_pinned_certificate(self):
        first = f"Signer #1 certificate SHA-256 digest: {self.fingerprint}\n"
        signing.check_certificate(first, self.fingerprint)
        for output in ("", first + first, first.replace(self.fingerprint, "00" * 32)):
            with self.subTest(output=output), self.assertRaises(ValueError):
                signing.check_certificate(output, self.fingerprint)

    def test_release_and_non_debuggable_apks_are_rejected(self):
        signing.check_package("package: name='nova.lunavane.debug'\napplication-debuggable\n")
        for badging in ("package: name='nova.lunavane'\napplication-debuggable\n",
                        "package: name='nova.lunavane.debug'\n"):
            with self.subTest(badging=badging), self.assertRaises(ValueError):
                signing.check_package(badging)


if __name__ == "__main__":
    unittest.main()
