"""Upload a PKCS#12 release keystore to an existing GitHub release environment."""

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


ENVIRONMENT = "android-release"
ALIAS = "lunavane-release"
CERT_VARIABLE = "LUNAVANE_RELEASE_CERT_SHA256"
SIGNING_SECRET_NAMES = tuple(
    f"LUNAVANE_RELEASE_{suffix}"
    for suffix in ("KEYSTORE_BASE64", "STORE_PASSWORD", "KEY_PASSWORD")
)


def gh(*args, **kwargs):
    return subprocess.run(("gh", *args), check=True, **kwargs).stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repository", help="GitHub repository as OWNER/REPO")
    parser.add_argument("--keystore", type=Path,
                        default=Path.home() / ".lunavane-signing" / "lunavane-release.p12")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9-]+/[a-zA-Z0-9_.-]+", args.repository):
        parser.error("repository must be in OWNER/REPO format")
    if not sys.stdin.isatty():
        parser.error("run this command in an interactive terminal")
    if not args.keystore.is_file():
        parser.error(f"keystore not found: {args.keystore}")

    api = f"repos/{args.repository}/environments/{ENVIRONMENT}"
    protection = json.loads(gh("api", api, capture_output=True))
    policy = protection.get("deployment_branch_policy") or {}
    rules = {rule["type"] for rule in protection["protection_rules"]}
    if "required_reviewers" not in rules or not policy.get("custom_branch_policies"):
        raise SystemExit(f"Configure required reviewers and tag restrictions in {ENVIRONMENT} first.")
    policies = json.loads(gh("api", f"{api}/deployment-branch-policies", capture_output=True))
    if not policies["branch_policies"] or any(
        rule["type"] != "tag" or rule["name"] not in {"v*", "v*.*.*"}
        for rule in policies["branch_policies"]
    ):
        raise SystemExit(f"Restrict {ENVIRONMENT} to version tags only.")

    print(f"Signing environment: {args.repository}/{ENVIRONMENT}")
    with warnings.catch_warnings():
        warnings.simplefilter("error", GetPassWarning)
        try:
            password = getpass("PKCS#12 password (hidden): ")
        except GetPassWarning:
            raise SystemExit("Cannot securely prompt for the password in this terminal.") from None
    if not password:
        raise SystemExit("Password must not be empty.")

    # Export only the public certificate. The password is passed to keytool's environment,
    # never included in command-line arguments, and sent to gh only via stdin.
    password_name = "LUNAVANE_KEYTOOL_PASSWORD"
    certificate = subprocess.check_output((
        "keytool", "-exportcert", "-storetype", "PKCS12", "-keystore", args.keystore,
        "-alias", ALIAS, "-storepass:env", password_name,
    ), env=dict(os.environ, **{password_name: password}))
    fingerprint = hashlib.sha256(certificate).hexdigest()

    target = ("--repo", args.repository, "--env", ENVIRONMENT)
    variables = json.loads(gh("variable", "list", *target, "--json", "name,value", capture_output=True))
    previous = next((var["value"] for var in variables if var["name"] == CERT_VARIABLE), "")
    previous = previous.strip().replace(":", "").lower()
    if previous and previous != fingerprint:
        raise SystemExit("The environment already pins a different certificate. Refusing to replace it.")
    secrets = json.loads(gh("secret", "list", *target, "--json", "name", capture_output=True))
    has_existing_signing = any(secret["name"] in SIGNING_SECRET_NAMES for secret in secrets)
    if has_existing_signing and not previous:
        raise SystemExit("Existing signing secrets have no pinned certificate. Verify the original signer before making changes.")
    print(f"Release certificate SHA-256: {fingerprint}")
    action = "Replace existing" if has_existing_signing else "Upload"
    if input(f"{action} signing credentials in this environment? [y/N] ").strip().lower() != "y":
        raise SystemExit("No credentials were uploaded.")

    gh("variable", "set", CERT_VARIABLE, *target, "--body", fingerprint)
    gh("variable", "set", "LUNAVANE_RELEASE_KEY_ALIAS", *target, "--body", ALIAS)
    keystore_name, *password_names = SIGNING_SECRET_NAMES
    gh("secret", "set", keystore_name, *target, input=base64.b64encode(args.keystore.read_bytes()))
    for name in password_names:
        gh("secret", "set", name, *target, input=password.encode("utf-8"))
    print("GitHub signing credentials configured. No tag or release was created.")


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, OSError) as error:
        raise SystemExit(str(error)) from None
