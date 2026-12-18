#!/usr/bin/env python3
"""Automatic APK dex-inspection release gate (Swype 0.3.17).

Guards against the 0.3.14 launch crash: R8 (debug builds are minified) removed the
(Context, AttributeSet) constructor of UpdatePillView, so inflating activity_main.xml
crashed the app on start.

Checks the FINAL APK dex files:
  * every custom View referenced in res/layout/*.xml has a PUBLIC
    <init>(Landroid/content/Context;Landroid/util/AttributeSet;)V
  * every <activity>, <activity-alias target>, <service>, <receiver> and <provider>
    declared in AndroidManifest.xml has a PUBLIC <init>()V

Usage:
  python3 tools/verify_apk_dex.py <apk> [AndroidManifest.xml] [res/layout dir]
         [--dexdump PATH]

Defaults: app/src/main/AndroidManifest.xml and app/src/main/res/layout relative to the
repo root (parent of tools/). Exit code 0 = pass, 1 = failure, 2 = usage/tool error.
"""
import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
import xml.etree.ElementTree as ET

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_DEXDUMP = "/workspace/phone-controller-tools/sdk/build-tools/34.0.0/dexdump"

VIEW_CTOR = "(Landroid/content/Context;Landroid/util/AttributeSet;)V"
VIEW_CTOR3 = "(Landroid/content/Context;Landroid/util/AttributeSet;I)V"
NOARG_CTOR = "()V"

# Tags that are not class names.
NON_CLASS_TAGS = {"merge", "include", "requestFocus", "tag", "fragment", "view"}
# Framework packages whose views ship in the platform, not in the APK.
FRAMEWORK_PREFIXES = ("android.", "java.", "javax.")
COMPONENTS = {"activity", "service", "receiver", "provider"}


def find_dexdump(explicit):
    for c in (explicit, os.environ.get("DEXDUMP"), DEFAULT_DEXDUMP):
        if c and os.path.isfile(c) and os.access(c, os.X_OK):
            return c
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if sdk:
        bt = os.path.join(sdk, "build-tools")
        if os.path.isdir(bt):
            for v in sorted(os.listdir(bt), reverse=True):
                p = os.path.join(bt, v, "dexdump")
                if os.path.isfile(p):
                    return p
    return shutil.which("dexdump")


def parse_dexdump(text):
    """Return {class_descriptor: {"super": desc, "ctors": {signature: access_flags}}}."""
    classes = {}
    cur = None
    in_methods = False
    pending_name = None
    for line in text.splitlines():
        m = re.match(r"\s*Class descriptor\s*:\s*'([^']+)'", line)
        if m:
            cur = {"super": None, "ctors": {}, "methods": []}
            classes[m.group(1)] = cur
            in_methods = False
            pending_name = None
            continue
        if cur is None:
            continue
        m = re.match(r"\s*Superclass\s*:\s*'([^']+)'", line)
        if m:
            cur["super"] = m.group(1)
            continue
        if re.match(r"\s*(Direct|Virtual) methods\s*-", line):
            in_methods = True
            pending_name = None
            continue
        if not in_methods:
            continue
        m = re.match(r"\s*name\s*:\s*'([^']*)'", line)
        if m:
            pending_name = m.group(1)
            continue
        m = re.match(r"\s*type\s*:\s*'([^']*)'", line)
        if m and pending_name is not None:
            cur["methods"].append([pending_name, m.group(1), None])
            pending_name = None
            continue
        m = re.match(r"\s*access\s*:\s*0x([0-9a-fA-F]+)", line)
        if m and cur["methods"] and cur["methods"][-1][2] is None:
            cur["methods"][-1][2] = int(m.group(1), 16)
    for c in classes.values():
        for name, sig, acc in c["methods"]:
            if name == "<init>":
                c["ctors"][sig] = acc if acc is not None else 0
        del c["methods"]
    return classes


def is_public(acc):
    return acc is not None and bool(acc & 0x0001)


def local_name(tag):
    return tag.split("}", 1)[-1] if isinstance(tag, str) else ""


def custom_views(layout_dir):
    views = {}
    files = sorted(f for f in os.listdir(layout_dir) if f.endswith(".xml"))
    for f in files:
        root = ET.parse(os.path.join(layout_dir, f)).getroot()
        for el in root.iter():
            tag = local_name(el.tag)
            cls = None
            if tag == "view":
                cls = el.get("class") or el.get(ANDROID_NS + "class")
            elif tag not in NON_CLASS_TAGS and "." in tag:
                cls = tag
            if not cls:
                continue
            cls = cls.strip()
            if cls.startswith(FRAMEWORK_PREFIXES):
                continue
            views.setdefault(cls, set()).add(f)
    return views, files


def manifest_components(manifest):
    tree = ET.parse(manifest).getroot()
    pkg = tree.get("package")
    if not pkg:
        # AGP manifests usually omit package=; fall back to the module namespace / applicationId.
        g = os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(manifest)))), "build.gradle.kts")
        if os.path.isfile(g):
            m = re.search(r'(?:namespace|applicationId)\s*=\s*"([^"]+)"', open(g).read())
            if m:
                pkg = m.group(1)
        pkg = pkg or "com.draven.phonecontroller"
    comps = []
    for el in tree.iter():
        tag = local_name(el.tag)
        name = el.get(ANDROID_NS + "name")
        if tag == "activity-alias":
            name = el.get(ANDROID_NS + "targetActivity") or name
        elif tag not in COMPONENTS:
            continue
        if not name:
            continue
        name = name.strip()
        if name.startswith("."):
            if not pkg:
                raise SystemExit(f"relative component name {name} but manifest has no package")
            name = pkg + name
        elif "." not in name and pkg:
            name = pkg + "." + name
        comps.append((tag, name))
    return comps


def desc(cls):
    return "L" + cls.replace(".", "/") + ";"


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("apk")
    ap.add_argument("manifest", nargs="?", default=os.path.join(REPO, "app/src/main/AndroidManifest.xml"))
    ap.add_argument("layout_dir", nargs="?", default=os.path.join(REPO, "app/src/main/res/layout"))
    ap.add_argument("--dexdump")
    a = ap.parse_args(argv)

    for p, what in ((a.apk, "APK"), (a.manifest, "manifest"), (a.layout_dir, "layout dir")):
        if not os.path.exists(p):
            print(f"ERROR: {what} not found: {p}", file=sys.stderr)
            return 2
    dexdump = find_dexdump(a.dexdump)
    if not dexdump:
        print("ERROR: dexdump not found", file=sys.stderr)
        return 2

    classes = {}
    with tempfile.TemporaryDirectory() as tmp, zipfile.ZipFile(a.apk) as z:
        dexes = sorted(n for n in z.namelist() if re.fullmatch(r"classes\d*\.dex", n))
        if not dexes:
            print(f"FAIL: no classes*.dex in {a.apk}")
            return 1
        for n in dexes:
            z.extract(n, tmp)
            out = subprocess.run([dexdump, os.path.join(tmp, n)], capture_output=True, text=True)
            if out.returncode != 0:
                print(f"ERROR: dexdump failed on {n}: {out.stderr.strip()}", file=sys.stderr)
                return 2
            for k, v in parse_dexdump(out.stdout).items():
                classes.setdefault(k, v)

    failures = []
    print(f"APK: {a.apk}")
    print(f"dex files: {', '.join(dexes)} ({len(classes)} classes)")

    views, layout_files = custom_views(a.layout_dir)
    print(f"layout files: {', '.join(layout_files) or '(none)'}; custom views: {len(views)}")
    for cls in sorted(views):
        d = desc(cls)
        where = ", ".join(sorted(views[cls]))
        c = classes.get(d)
        if c is None:
            failures.append(f"custom view {cls} ({where}) is missing from the APK dex")
            print(f"  FAIL view {cls} ({where}): class missing")
            continue
        acc = c["ctors"].get(VIEW_CTOR)
        if is_public(acc):
            extra = " + (Context, AttributeSet, int)" if VIEW_CTOR3 in c["ctors"] else ""
            print(f"  OK   view {cls} ({where}): public (Context, AttributeSet){extra}")
        else:
            have = ", ".join(f"{s}@0x{x:x}" for s, x in sorted(c["ctors"].items())) or "none"
            reason = "not public" if acc is not None else "missing"
            failures.append(f"custom view {cls} ({where}) has no public (Context, AttributeSet) constructor ({reason}; constructors: {have})")
            print(f"  FAIL view {cls} ({where}): (Context, AttributeSet) constructor {reason}; constructors: {have}")

    comps = manifest_components(a.manifest)
    print(f"manifest components: {len(comps)}")
    for kind, cls in comps:
        d = desc(cls)
        c = classes.get(d)
        if c is None:
            failures.append(f"manifest {kind} {cls} is missing from the APK dex")
            print(f"  FAIL {kind} {cls}: class missing")
            continue
        acc = c["ctors"].get(NOARG_CTOR)
        if is_public(acc):
            print(f"  OK   {kind} {cls}: public <init>()V")
        else:
            have = ", ".join(f"{s}@0x{x:x}" for s, x in sorted(c["ctors"].items())) or "none (implicit default constructor is not kept)"
            reason = "not public" if acc is not None else "missing"
            failures.append(f"manifest {kind} {cls} has no public <init>()V ({reason}; constructors: {have})")
            print(f"  FAIL {kind} {cls}: <init>()V {reason}; constructors: {have}")

    if failures:
        print(f"\nDEX GATE FAILED ({len(failures)} problem(s)):")
        for f in failures:
            print("  - " + f)
        return 1
    print(f"\nDEX GATE PASSED: {len(views)} custom view(s), {len(comps)} manifest component(s)")
    return 0


if __name__ == "__main__":
    sys.exit(main())

