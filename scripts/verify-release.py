"""Verify the signed Android release artifacts before uploading them."""

import argparse
import os
from pathlib import Path
import re
import subprocess
from zipfile import ZipFile


ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")
LOCALE = ("-J-Duser.language=en", "-J-Duser.country=US")


def output(*command):
    try:
        return subprocess.check_output(command, stderr=subprocess.STDOUT, text=True,
                                       encoding="utf-8", errors="replace")
    except subprocess.CalledProcessError as failure:
        raise SystemExit(f"{command[0]} failed: {failure.output.strip()}") from None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("aab", type=Path)
    parser.add_argument("version_name")
    parser.add_argument("version_code", type=int)
    args = parser.parse_args()

    expected = os.environ.get("LUNAVANE_RELEASE_CERT_SHA256", "").strip().replace(":", "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", expected):
        raise SystemExit("Set LUNAVANE_RELEASE_CERT_SHA256 to the official certificate fingerprint.")

    sdk_home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk_home:
        raise SystemExit("ANDROID_HOME is not configured.")
    build_tools = Path(sdk_home) / "build-tools" / "36.0.0"
    suffix = ".exe" if os.name == "nt" else ""

    badging = output(build_tools / f"aapt2{suffix}", "dump", "badging", args.apk)
    package = re.search(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'",
                        badging, re.MULTILINE)
    if not package or package.groups() != ("nova.lunavane", str(args.version_code), args.version_name):
        raise SystemExit("APK app ID or version does not match the intended release.")
    for artifact, prefix in ((args.apk, ""), (args.aab, "base/")):
        with ZipFile(artifact) as archive:
            entries = set(archive.namelist())
        for abi in ABIS:
            if f"{prefix}lib/{abi}/libzerotiernova.so" not in entries:
                raise SystemExit(f"{artifact.name} is missing the ZeroTier library for {abi}.")

    subprocess.run((build_tools / f"zipalign{suffix}", "-c", "-P", "16", "4", args.apk), check=True)
    apk_signature = output("java", "-jar", build_tools / "lib" / "apksigner.jar", "verify",
                           "--print-certs", "-Werr", args.apk)
    fingerprints = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$",
                              apk_signature, re.MULTILINE)
    if fingerprints != [expected]:
        raise SystemExit("APK signing certificate does not match the official certificate.")

    # Android signing certificates are self-signed; jarsigner's trust/timestamp warnings
    # are expected, but failed signatures or unsigned entries are not.
    verification = output("jarsigner", *LOCALE, "-verify", args.aab)
    if "jar verified." not in verification.splitlines() or "unsigned entries" in verification:
        raise SystemExit("AAB signature verification failed.")
    certificates = output("keytool", *LOCALE, "-printcert", "-jarfile", args.aab)
    fingerprints = [digest.replace(":", "").lower() for digest in
                    re.findall(r"^\s*SHA256: ([0-9A-F:]+)$", certificates, re.MULTILINE)]
    if fingerprints != [expected]:
        raise SystemExit("AAB signing certificate does not match the official certificate.")

    print(f"Verified APK and AAB with release certificate SHA-256: {expected}")


if __name__ == "__main__":
    main()
