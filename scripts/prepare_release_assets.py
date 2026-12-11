"""Collect the five ABI/universal debug APKs and write release download guidance."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
from zipfile import ZipFile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--tag", required=True)
args = parser.parse_args()

output = Path("app/build/outputs/apk/debug")
metadata = json.loads((output / "output-metadata.json").read_text(encoding="utf-8"))
targets = {
    "universal": "通用包，推荐选择；应用内更新使用此包",
    "arm64-v8a": "ARM 64 位设备，多数较新的 Android 手机和平板",
    "armeabi-v7a": "ARM 32 位设备，含支持 32 位应用的 ARM 设备",
    "x86_64": "Intel / AMD 64 位 Android 设备或模拟器",
    "x86": "Intel 32 位 Android 设备或模拟器",
}
apks = {}
for element in metadata["elements"]:
    filters = element["filters"]
    if not filters:
        target = "universal"
    elif len(filters) == 1 and filters[0]["filterType"] == "ABI":
        target = filters[0]["value"]
    else:
        raise SystemExit(f"Unexpected APK filters: {filters}")
    if target not in targets or target in apks:
        raise SystemExit(f"Unexpected or duplicate APK target: {target}")
    if f'v{element["versionName"]}' != args.tag:
        raise SystemExit(f"APK version does not match release tag: {target}")
    apk = output / element["outputFile"]
    if not apk.is_file():
        raise SystemExit(f"Missing APK: {apk}")
    apks[target] = apk

if apks.keys() != targets.keys():
    raise SystemExit(f"Missing APK targets: {sorted(targets.keys() - apks.keys())}")
if len({element["versionCode"] for element in metadata["elements"]}) != 1:
    raise SystemExit("All APKs must use the same versionCode for cross-architecture updates")

# Read release notes before creating any attachments, so a missing file fails early.
notes = Path(f"docs/releases/{args.tag}.md").read_text(encoding="utf-8").rstrip()
with ZipFile(apks["universal"]) as apk:
    has_native_libraries = any(name.startswith("lib/") and name.endswith(".so") for name in apk.namelist())
destination = Path("release-assets")
destination.mkdir(exist_ok=True)
checksums = []
rows = []
for target, description in targets.items():
    suffix = "" if target == "universal" else f"-{target}"
    name = f"lightboat-{args.tag}{suffix}-debug.apk"
    attachment = destination / name
    shutil.copyfile(apks[target], attachment)
    with attachment.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    checksums.append(f"{digest}  {name}\n")
    rows.append(f"| `{name}` | {description} |")
    print(f"PASS: prepared {name}")

(destination / "SHA256SUMS.txt").write_text("".join(checksums), encoding="utf-8")
guidance = "\n".join([
    "## 安装包选择", "", "不确定设备架构时请选择通用包。所有安装包要求 Android 8.0 或更高版本，使用相同包名、版本号和固定签名。",
    "", "| 安装包 | 适用设备 |", "| --- | --- |", *rows, "",
    "架构专用包仅包含对应 ABI 的原生库。系统 WebView 由设备提供，选择其他架构包不会改变网页兼容性。",
    "", "可用 `SHA256SUMS.txt` 校验下载文件的 SHA-256。",
])
if not has_native_libraries:
    guidance += "\n\n本版没有内置原生库，各架构包体积接近，通用包已覆盖上述架构。"
(destination / "release-notes.md").write_text(notes + "\n\n" + guidance + "\n", encoding="utf-8")
