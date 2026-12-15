# SPDX-License-Identifier: Apache-2.0
"""make_variants.py: builds what the Android app carries instead of a firmware package: our loader in a few variants, the app-list icon and the example apps (.f3x). Only our own code ends up here;
the stock package (Samsung's) is never in the APK, the phone patches the user's copy at run time with these loaders (build_package.build).

    python3 -I android/tools/make_variants.py OUT_DIR            # needs arm-none-eabi-gcc, numpy, Pillow and a Roboto TTF (--kb-font), like src/build_firmware.py

OUT_DIR gets loader-<id>.bin, icon.bin, apps/*.f3x and manifest.json (symbols, sizes, labels)."""
import argparse, json, os, subprocess, sys, tempfile
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..")
SRC = os.path.join(ROOT, "src")
for d in ("", "watch", "assets", "firmware", "f3x"): sys.path.insert(0, os.path.join(SRC, d))
import build_firmware, build_package, mkicon, kblang, build_f3x

WINDOW = 0x2b                                           # World Clock: the one entry verified on a watch
# the loader has two forms: without the reply keyboard, and with every layout. The phone chooses the layouts in use by rewriting KB_ORDER (src/watch/kblang.py) in the package it builds, so any
# subset, in any order, costs nothing extra; the first layout of the order is the fallback. The unused layouts stay in the flash (about 28 kB more than English alone, 42 of 62 kB in all).
VARIANTS = [("plain", "No reply keyboard", None), ("keyboard", "Reply keyboard", list(kblang.LANGS))]
# What the user picks: one entry per language, alphabetically. Several languages share a layout (the layout covers the system languages listed in kblang.LANGS), so a pick is mapped to its layout
# and the layouts go into KB_ORDER (in the order of the first pick of each).
DISPLAY = {"sq": "Albanian", "az": "Azerbaijani", "eu": "Basque", "bs": "Bosnian", "ca": "Catalan", "hr": "Croatian", "cs": "Czech", "da": "Danish", "nl": "Dutch", "en": "English", "et": "Estonian",
           "tl": "Filipino", "fi": "Finnish", "fr": "French", "gl": "Galician", "de": "German", "hu": "Hungarian", "is": "Icelandic", "in": "Indonesian", "ga": "Irish", "it": "Italian", "lv": "Latvian",
           "lt": "Lithuanian", "ms": "Malay", "nb": "Norwegian", "pl": "Polish", "pt": "Portuguese", "ro": "Romanian", "sk": "Slovak", "sl": "Slovenian", "es": "Spanish", "sv": "Swedish", "tr": "Turkish"}


def display_languages():
    """[{id, name, layout}] sorted by name; the layout is the one of kblang.LANGS whose system languages include the language"""
    out = []
    for code, name in DISPLAY.items():
        layout = next(n for n, (_, prefixes, _, _) in kblang.LANGS.items() if code in prefixes)
        out.append({"id": code, "name": name, "layout": layout})
    assert {x["layout"] for x in out} == set(kblang.LANGS), "a layout of kblang.py has no language to pick it by"
    return sorted(out, key=lambda x: x["name"])


APPS = [("tennis", "tennis.c"), ("counter", "counter.c"), ("dice", "dice.c"), ("mars", "mars.c"), ("music_remote", "music_remote.c"), ("notes", "notes.c")]


def build(out, kb_font=None):
    os.makedirs(os.path.join(out, "apps"), exist_ok=True); work = tempfile.mkdtemp(prefix="fit3_variants_")
    ttf = kb_font or subprocess.run(["fc-match", "-f", "%{file}", "Roboto:medium"], capture_output=True, text=True).stdout
    if not ttf or not os.path.isfile(ttf): sys.exit("a Roboto TTF with the Polish letters is needed for the keyboard variants: install Roboto or pass --kb-font")
    icon = mkicon.encode(*mkicon.draw("hub")); open(os.path.join(out, "icon.bin"), "wb").write(icon)
    free = build_package.FREE_END - build_package.FREE_START; variants = []
    for vid, label, langs in VARIANTS:
        w = os.path.join(work, vid); os.makedirs(w)
        loader, syms = build_firmware.make_loader(w, WINDOW, [], True, True, True, ttf if langs else None, langs or ["en"])
        open(os.path.join(out, "loader-%s.bin" % vid), "wb").write(loader); used = len(loader) + 16 + len(icon) + 15
        variants.append({"id": vid, "label": label, "file": "loader-%s.bin" % vid, "size": len(loader), "free_used": used, "free": free, "keyboard": langs,
                         "kb_order": (syms["KB_ORDER"] - build_package.FREE_START) if langs else None, "layouts": langs, "languages": display_languages() if langs else None,
                         "world_create": syms["world_create"] | 1, "world_event": syms["world_event"] | 1,
                         "reply_page": (syms["reply_page"] | 1) if langs else None, "reply_refresh": (syms["reply_refresh"] | 1) if langs else None})
    apps = []
    for kind, src in APPS:
        f = "apps/%s.f3x" % kind
        if build_f3x.main([os.path.join(SRC, "watch", "apps", src), os.path.join(out, f), "--icon-kind", kind]): sys.exit("building %s failed" % src)
        apps.append({"id": kind, "file": f, "size": os.path.getsize(os.path.join(out, f))})
    json.dump({"window": WINDOW, "label": "Application Hub", "icon": "icon.bin", "icon_size": len(icon), "variants": variants, "apps": apps}, open(os.path.join(out, "manifest.json"), "w"), indent=1)
    print("variants:", ", ".join("%s %d B" % (v["id"], v["size"]) for v in variants), "| apps:", ", ".join(a["id"] for a in apps))


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0]); ap.add_argument("out"); ap.add_argument("--kb-font"); a = ap.parse_args(); build(a.out, a.kb_font)
