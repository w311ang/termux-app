"""Stage a package variant from tracked working files, or run the POSIX wrapper."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
OPTION = "-PpackageSuffix="


def stage(suffix):
    if not re.fullmatch("[a-wyz]", suffix):
        sys.exit("Expected one lowercase letter except x")
    if suffix == "j":
        return ROOT

    name = "termu" + suffix
    build = ROOT / "build"
    build.mkdir(exist_ok=True)
    dest = Path(tempfile.mkdtemp(prefix=name + "-", dir=build))
    paths = subprocess.check_output(["git", "ls-files", "-z", "--", "app", "termux-shared",
                                     "terminal-emulator", "terminal-view", "termuj", "gradle",
                                     "*.gradle", "gradle.properties", "gradlew"], cwd=ROOT)
    for raw in filter(None, paths.split(b"\0")):
        rel = os.fsdecode(raw)
        src = ROOT / rel
        if src == Path(__file__).resolve():
            continue
        out = dest / rel.replace("/com/termuj/", "/com/" + name + "/")
        out.parent.mkdir(parents=True, exist_ok=True)
        data = src.read_bytes()
        if b"\0" not in data:
            # Keep tool names (TermujHexpatch, termuj-hexpatch) and repository paths stable.
            data = re.sub(rb"com([./_])termuj(?![a-zA-Z0-9])", rb"com\1" + name.encode(), data)
            data = re.sub(rb"\bTermuj\b", name.capitalize().encode(), data)
            data = data.replace(b"termuj-app_", name.encode() + b"-app_")
            if rel == "termuj/rename-to-termuj.py":
                data = data.replace(b"termuj-", name.encode() + b"-")
                data = data.replace(b'"termuj"', b'"' + name.encode() + b'"')
        out.write_bytes(data)
        shutil.copymode(src, out)
    # The checked-in J also works for unmodified Gradle and Android Studio builds.
    letters = json.loads((ROOT / "termuj/launcher-letters.json").read_text())
    icon = dest / "app/src/main/res/values/launcher_letter.xml"
    xml = icon.read_text()
    if xml.count(letters["J"]) != 1:
        raise ValueError("Default launcher path does not match J")
    icon.write_text(xml.replace(letters["J"], letters[suffix.upper()]))

    if (ROOT / "local.properties").is_file():
        shutil.copy(ROOT / "local.properties", dest)
    return dest


if __name__ == "__main__":
    args = sys.argv[1:]
    if len(args) == 1 and not args[0].startswith(OPTION):
        print(stage(args[0]))
    else:
        options = [arg for arg in args if arg.startswith(OPTION)]
        if len(options) != 1:
            sys.exit("Specify -PpackageSuffix exactly once")
        args.remove(options[0])
        root = stage(options[0][len(OPTION):])
        print("Building in", root, flush=True)
        os.chdir(root)
        os.execvp("sh", ["sh", "./gradlew", *args])
