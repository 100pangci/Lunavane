"""Create or reuse a maintainer-owned Debug identity and configure GitHub Actions."""

import argparse
import base64
from getpass import getpass, GetPassWarning
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import warnings


ALIAS = "lunavane-ci-debug"
CERT_VARIABLE = "LUNAVANE_DEBUG_CERT_SHA256"
KEYSTORE_SECRET = "LUNAVANE_DEBUG_KEYSTORE_BASE64"
PASSWORD_SECRET = "LUNAVANE_DEBUG_STORE_PASSWORD"


def gh(*args, **kwargs):
    return subprocess.run(("gh", *args), check=True, **kwargs).stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repository", help="GitHub repository in OWNER/REPO format")
    parser.add_argument("--keystore", type=Path,
                        default=Path.home() / ".lunavane-signing" / "lunavane-ci-debug.p12")
    parser.add_argument("--generate", action="store_true", help="Generate the key once if it does not exist")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9-]+/[a-zA-Z0-9_.-]+", args.repository):
        parser.error("repository must be in OWNER/REPO format")
    if not sys.stdin.isatty():
        parser.error("run this command in an interactive terminal")

    target = ("--repo", args.repository)
    variables = json.loads(gh("variable", "list", *target, "--json", "name,value", capture_output=True))
    previous = next((var["value"] for var in variables if var["name"] == CERT_VARIABLE), "")
    previous = previous.strip().replace(":", "").lower()
    secrets = json.loads(gh("secret", "list", *target, "--json", "name", capture_output=True))
    existing = any(secret["name"] in {KEYSTORE_SECRET, PASSWORD_SECRET} for secret in secrets)
    if existing and not previous:
        raise SystemExit("Existing Debug Secrets lack a pinned certificate. Verify the original identity before proceeding.")
    if args.generate and (args.keystore.exists() or previous or existing):
        raise SystemExit("An existing local or GitHub signing identity was found. Reuse it; do not generate a replacement.")
    if not args.generate and not args.keystore.is_file():
        raise SystemExit("Keystore not found. Restore the original key, or use --generate for the first setup only.")

    with warnings.catch_warnings():
        warnings.simplefilter("error", GetPassWarning)
        try:
            password = getpass("Debug PKCS#12 password (hidden): ")
            if args.generate and password != getpass("Confirm new password (hidden): "):
                raise SystemExit("Passwords do not match.")
        except GetPassWarning:
            raise SystemExit("Cannot securely prompt for a password in this terminal.") from None
    if len(password) < 10:
        raise SystemExit("Use a strong password of at least 10 characters.")

    password_name = "LUNAVANE_KEYTOOL_PASSWORD"
    env = dict(os.environ, **{password_name: password})
    if args.generate:
        umask = os.umask(0o077)
        try:
            args.keystore.parent.mkdir(parents=True, exist_ok=True)
            subprocess.run(("keytool", "-genkeypair", "-storetype", "PKCS12", "-keystore", args.keystore,
                            "-alias", ALIAS, "-keyalg", "RSA", "-keysize", "3072", "-validity", "36525",
                            "-dname", "CN=Lunavane CI Debug", "-storepass:env", password_name,
                            "-keypass:env", password_name), check=True, env=env)
        finally:
            os.umask(umask)
        print(f"Created private keystore: {args.keystore}. Back it up securely before continuing.")

    cert = subprocess.check_output(("keytool", "-exportcert", "-storetype", "PKCS12",
                                    "-keystore", args.keystore, "-alias", ALIAS,
                                    "-storepass:env", password_name), env=env)
    fingerprint = hashlib.sha256(cert).hexdigest()
    if previous and previous != fingerprint:
        raise SystemExit("GitHub already pins a different Debug certificate. Refusing to rotate the key.")
    print(f"Repository: {args.repository}")
    print(f"Debug certificate SHA-256: {fingerprint}")
    if input("Upload this Debug identity to GitHub Actions? [y/N] ").strip().lower() != "y":
        raise SystemExit("No credentials were uploaded.")

    gh("variable", "set", CERT_VARIABLE, *target, "--body", fingerprint)
    gh("secret", "set", KEYSTORE_SECRET, *target, input=base64.b64encode(args.keystore.read_bytes()))
    gh("secret", "set", PASSWORD_SECRET, *target, input=password.encode("utf-8"))
    print("Fixed Debug signing configured. Re-run Android CI to create an update-compatible APK.")


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, OSError) as error:
        raise SystemExit(str(error)) from None
