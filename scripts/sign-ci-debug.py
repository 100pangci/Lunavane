"""Sign CI Debug APKs using the dedicated, fingerprint-pinned test identity."""

import argparse
import base64
import binascii
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile


KEYSTORE_SECRET = "LUNAVANE_DEBUG_KEYSTORE_BASE64"
PASSWORD_SECRET = "LUNAVANE_DEBUG_STORE_PASSWORD"
CERT_VARIABLE = "LUNAVANE_DEBUG_CERT_SHA256"
ALIAS = "lunavane-ci-debug"
APPLICATION_ID = "nova.lunavane.debug"
BUILD_TOOLS = "36.0.0"


def normalize_fingerprint(value):
    fingerprint = value.strip().replace(":", "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", fingerprint):
        raise ValueError(f"{CERT_VARIABLE} must be a SHA-256 certificate fingerprint.")
    return fingerprint


def signing_configuration(environment):
    values = tuple(environment.get(name, "") for name in
                   (KEYSTORE_SECRET, PASSWORD_SECRET, CERT_VARIABLE))
    if not any(values):
        return None
    if not all(values):
        raise ValueError("Incomplete Debug signing configuration. Configure both Secrets and the certificate Variable.")
    try:
        keystore = base64.b64decode(values[0], validate=True)
    except (ValueError, binascii.Error):
        raise ValueError("The Debug keystore Secret is not valid Base64.") from None
    if not keystore:
        raise ValueError("The Debug keystore Secret is empty.")
    return keystore, values[1], normalize_fingerprint(values[2])


def check_certificate(output, expected):
    fingerprints = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$",
                              output, re.MULTILINE)
    if [value.lower() for value in fingerprints] != [expected]:
        raise ValueError("APK must have exactly the pinned Debug signing certificate.")


def check_package(badging):
    match = re.search(r"^package: name='([^']+)'", badging, re.MULTILINE)
    if not match or match.group(1) != APPLICATION_ID:
        raise ValueError("Refusing to sign an APK that is not nova.lunavane.debug.")
    if "application-debuggable" not in badging.splitlines():
        raise ValueError("Refusing to sign a non-debuggable APK with the CI Debug key.")


def run(*args, env=None, binary=False):
    # Do not echo commands, passwords, keystore bytes or subprocess output on failure.
    try:
        return subprocess.check_output(args, stderr=subprocess.PIPE, env=env,
                                       text=not binary)
    except subprocess.CalledProcessError:
        raise ValueError(f"{Path(args[0]).name} failed during Debug signing or verification.") from None


def sign(input_apk, output_apk, configuration):
    keystore, password, expected = configuration
    if not input_apk.is_file():
        raise ValueError("Input Debug APK does not exist.")
    if input_apk.resolve() == output_apk.resolve():
        raise ValueError("Input and output APK paths must differ.")
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        raise ValueError("ANDROID_HOME is not configured.")
    tools = Path(sdk) / "build-tools" / BUILD_TOOLS
    signer = ("java", "-jar", tools / "lib" / "apksigner.jar")
    env = {name: value for name, value in os.environ.items()
           if name not in {KEYSTORE_SECRET, PASSWORD_SECRET}}
    password_env = dict(env, **{PASSWORD_SECRET: password})

    check_package(run(tools / "aapt2", "dump", "badging", input_apk, env=env))
    output_apk.parent.mkdir(parents=True, exist_ok=True)
    if output_apk.exists():
        raise ValueError("Refusing to overwrite an existing staged APK.")
    with tempfile.TemporaryDirectory(prefix="lunavane-ci-debug-", dir=os.environ.get("RUNNER_TEMP")) as temporary:
        key_path = Path(temporary) / "debug.p12"
        fd = os.open(key_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "wb") as file:
            file.write(keystore)
        cert = run("keytool", "-exportcert", "-storetype", "PKCS12", "-keystore", key_path,
                   "-alias", ALIAS, "-storepass:env", PASSWORD_SECRET, env=password_env, binary=True)
        if hashlib.sha256(cert).hexdigest() != expected:
            raise ValueError("Keystore certificate does not match the pinned Debug fingerprint.")
        # Stage privately until every verification succeeds; never upload the temporary signer.
        staged = Path(temporary) / "app-debug.apk"
        run(*signer, "sign", "--ks", key_path, "--ks-type", "PKCS12",
            "--ks-key-alias", ALIAS, "--ks-pass", f"env:{PASSWORD_SECRET}",
            "--key-pass", f"env:{PASSWORD_SECRET}", "--v4-signing-enabled", "false",
            "--out", staged, input_apk, env=password_env)
        run(tools / "zipalign", "-c", "-P", "16", "4", staged, env=env)
        check_package(run(tools / "aapt2", "dump", "badging", staged, env=env))
        check_certificate(run(*signer, "verify", "--print-certs", "-Werr", staged, env=env), expected)
        # Runner temp and workspace may be on different filesystems.
        import shutil
        shutil.copyfile(staged, output_apk)
    print(f"Verified Debug APK with certificate SHA-256: {expected}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    try:
        configuration = signing_configuration(os.environ)
        # Remove private material from this process environment before invoking tools.
        os.environ.pop(KEYSTORE_SECRET, None)
        os.environ.pop(PASSWORD_SECRET, None)
        if configuration is None:
            print("::notice::Fixed Debug signing is not configured; no downloadable APK will be uploaded.")
            signed = False
        else:
            sign(args.input, args.output, configuration)
            signed = True
        if output_file := os.environ.get("GITHUB_OUTPUT"):
            with open(output_file, "a", encoding="utf-8") as file:
                file.write(f"signed={str(signed).lower()}\n")
    except (ValueError, OSError) as error:
        raise SystemExit(str(error)) from None


if __name__ == "__main__":
    main()
