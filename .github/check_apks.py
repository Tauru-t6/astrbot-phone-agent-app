"""Verify the packaged listener, including the R8 output used by release builds."""
import os
import subprocess
import sys
from pathlib import Path
from zipfile import ZipFile

OUTPUT = Path(__file__).resolve().parents[1] / "app/build/outputs"
LISTENER = "com.tauru.astrbotphoneagent.logic.NotificationRelayService"
DESCRIPTOR = ("L" + LISTENER.replace(".", "/") + ";").encode()


def check_apk(aapt, flavor, variant):
    apk, = (OUTPUT / "apk" / flavor / variant).glob("*.apk")
    manifest = subprocess.check_output([aapt, "dump", "xmltree", "--file", "AndroidManifest.xml", apk])
    checks = {"manifest": LISTENER.encode() in manifest,
              "listener permission": b"android.permission.BIND_NOTIFICATION_LISTENER_SERVICE" in manifest}
    with ZipFile(apk) as archive:
        dex_files = [name for name in archive.namelist() if name.startswith("classes") and name.endswith(".dex")]
        if not dex_files:
            raise SystemExit(f"Missing DEX in {apk.name}")
        checks["dex"] = any(DESCRIPTOR in archive.read(name) for name in dex_files)
    if variant == "release":
        mapping = OUTPUT / "mapping" / (flavor + "Release") / "mapping.txt"
        with mapping.open(encoding="utf-8") as stream:
            checks["mapping"] = any(line.startswith(LISTENER + " -> ") for line in stream)
    print(apk.name, checks)
    if any(present != (flavor == "personal") for present in checks.values()):
        raise SystemExit(f"Unexpected notification listener packaging in {apk.name}")


if __name__ == "__main__":
    sdk = Path(sys.argv[1] if len(sys.argv) > 1 else os.environ["ANDROID_HOME"])
    tool = "aapt2.exe" if os.name == "nt" else "aapt2"
    aapt = max((sdk / "build-tools").glob(f"*/{tool}"), key=lambda path: path.parent.name)
    for flavor in ("personal", "bot"):
        for variant in ("debug", "release"):
            check_apk(aapt, flavor, variant)
