# SPDX-License-Identifier: Apache-2.0
"""test_music_remote.py: compiles src/watch/apps/music_remote.c to .f3x, relocates it into the
Unicorn firmware emulator (local/re/main-stock.bin), and tests notice parsing, time interpolation,
FL_GESTURE_BUBBLE clearing, drag-to-seek, button commands, and cleanup.

    local/venv/Scripts/python.exe -I src/emu/test_music_remote.py
"""
import os
import struct
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(ROOT, "src", "f3x"))

from probe_lvgl import Probe, A
from unicorn.arm_const import UC_ARM_REG_SP
import f3x
import gen
import mkicon

IMG = os.path.join(ROOT, "local", "re", "main-stock.bin")
SRC = os.path.join(ROOT, "src", "watch", "apps", "music_remote.c")

EV_PRESSED, EV_PRESSING, EV_CLICKED, EV_RELEASED, EV_GESTURE = 1, 2, 7, 8, 12
FL_GESTURE_BUBBLE = 1 << 15


def build_f3x():
    wd = tempfile.mkdtemp(prefix="t_music_")
    image, off, rel = f3x.compile_app(SRC, wd, [gen.generate(list(gen.APPS), False, os.path.join(wd, "gen"))])
    blob = f3x.pack(f3x.default_name(SRC), image, off, rel, mkicon.encode_indexed4(*mkicon.draw("music_remote", 64)))
    parsed = f3x.parse(blob)
    return parsed, image, off, rel


def main():
    if not os.path.exists(IMG):
        print("SKIP: need local/re/main-stock.bin")
        return 0

    res = []
    ok = lambda name, cond, obs="": (res.append(bool(cond)), print("%s %s %s" % ("PASS" if cond else "FAIL", name, obs)))

    parsed, image, app_off, rel = build_f3x()
    ok("compiled music_remote.f3x cleanly (%d B image, %d relocs)" % (len(image), len(rel)), len(image) > 0 and parsed["name"] == "Media Remote")

    p = Probe(IMG)
    e = p.e
    tick = [1000]
    heap_next = [0x20600000]
    freed = []
    sent = []
    motors = []
    consumed = [0]
    linked = [1]
    pt = [128, 180]
    notices = {}  # group -> list of (seq_id, pkg, title, text)

    def malloc_cb(em):
        a = heap_next[0]
        n = (em.arg(0) + 15) & ~15
        heap_next[0] += n
        em.write(a, bytes(n))
        return a

    def fetch_group_cb(em):
        buf = em.arg(0)
        gi = em.u32(em.u32(em.uc.reg_read(29)) if False else 0)  # placeholder
        return 0

    def fetch_group_cb(em):
        # 5th and 6th args are on stack at [sp+0] and [sp+4]
        sp = em.uc.reg_read(UC_ARM_REG_SP)
        gi = em.u32(sp)
        cnt_ptr = em.u32(sp + 4)
        gids = sorted(notices.keys())
        em.write(cnt_ptr, bytes([len(gids) & 0xff]))
        if gi >= len(gids):
            return 0
        grp = gids[gi]
        lst = notices[grp]
        if lst:
            seq, pkg, title, text = lst[0]
            em.w32(buf_reg := em.arg(0), 0x23)
            em.w32(buf_reg + 0x118, grp)
            em.w32(buf_reg + 0x124, seq)
            em.write(buf_reg + 0x1b8, title.encode("ascii") + b"\0")
            em.write(buf_reg + 0x25a, text.encode("ascii") + b"\0")
            em.write(buf_reg + 0x524, pkg.encode("ascii") + b"\0")
        return 1

    def fetch_notice_cb(em):
        buf, _, grp, idx, cnt_ptr = em.arg(0), em.arg(1), em.arg(2), em.arg(3), em.arg(4)
        lst = notices.get(grp, [])
        em.write(cnt_ptr, bytes([len(lst) & 0xff]))
        if idx < len(lst):
            seq, pkg, title, text = lst[idx]
            em.w32(buf + 0x118, grp)
            em.w32(buf + 0x124, seq)
            em.write(buf + 0x1b8, title.encode("ascii") + b"\0")
            em.write(buf + 0x25a, text.encode("ascii") + b"\0")
            em.write(buf + 0x524, pkg.encode("ascii") + b"\0")
        return 1 if idx < len(lst) else 0

    def get_point_cb(em):
        out = em.arg(1)
        em.w32(out, pt[0] & 0xffffffff)
        em.w32(out + 4, pt[1] & 0xffffffff)
        return 0

    e.hook(0x2c288ef4, lambda em: tick[0])
    e.hook(0x2c0eb00c, malloc_cb)
    e.hook(0x2c0eb018, lambda em: freed.append(em.arg(0)) or 0)
    e.hook(0x2c1423f8, lambda em: motors.append((em.arg(0), em.arg(1))) or 1)
    e.hook(0x2c224f04, lambda em: consumed.__setitem__(0, consumed[0] + 1) or 0)
    e.hook(0x2c0e6ef4, lambda em: linked[0])
    e.hook(0x2c0eb840, fetch_group_cb)
    e.hook(0x2c0ed1f8, fetch_notice_cb)
    e.hook(0x2c112f58, lambda em: sent.append((em.arg(0), em.cstr(em.arg(1), 256), em.arg(2))) or 1)
    e.hook(0x2c279240, lambda em: 0x20000400)
    e.hook(0x2c279310, get_point_cb)

    # Load and relocate image into RAM
    blk = e.alloc(len(image) + 64)
    relocated = bytearray(image)
    delta = blk - f3x.LINK_BASE
    for o in rel:
        v = struct.unpack_from("<I", relocated, o)[0]
        struct.pack_into("<I", relocated, o, (v + delta) & 0xffffffff)
    e.write_code(blk, bytes(relocated))

    fn_create = e.u32(blk + app_off + 8)
    fn_back = e.u32(blk + app_off + 12)
    fn_destroy = e.u32(blk + app_off + 16)

    scr = e.call(A["obj_create"], 0)
    st = e.call(fn_create, scr)
    ok("create() returns non-null state", st != 0, hex(st))

    def children(o):
        spec = e.u32(o + 8)
        if not spec:
            return []
        return [e.u32(e.u32(spec) + 4 * i) for i in range(e.u32(spec + 4))]

    def labels(o):
        out = []
        for c in children(o):
            if e.u32(c) == 0x2c388a94:
                out.append(c)
            out += labels(c)
        return out

    def texts():
        return [e.cstr(e.u32(l + 0x2c)) for l in labels(scr)]

    def run_timer():
        # Find timer ptr inside state struct
        for off in range(0, 256, 4):
            v = e.u32(st + off)
            if 0x20000000 <= v < 0x20800000 and v % 4 == 0:
                try:
                    cb = e.u32(v + 8)
                    if blk <= (cb & ~1) < blk + len(image) and e.u32(v + 12) == st:
                        e.call(cb, v)
                        return
                except Exception:
                    pass
        raise AssertionError("timer not found")

    ok("initial screen shows waiting state", "Open Bridge on Phone" in texts() and "00:00 / 00:00" in texts() and "Play" in texts() and "G=0 (no notices)" in texts(), texts())

    # Inject a non-matching notice -> diagnostic readout
    notices[900] = [(0x4240, "com.other.app", "Hello", "World")]
    run_timer()
    ok("non-matching notice displays diagnostic header", "G=1 id=900 Hello" in texts(), texts())

    # Inject a notice in group 900 (> 63) with clean song title in title and F3M| in text
    notices[900] = [(0x4242, "com.samsung.bridge", "Bohemian Rhapsody - Queen", "F3M|1|74|215|85")]
    run_timer()
    ok("notice parsed in group 900 (title=song, text=F3M|...): earbud battery 85%, title, artist, MM:SS, Pause",
       "Earbuds: 85%" in texts() and "Bohemian Rhapsody" in texts() and "Queen" in texts() and "01:14 / 03:35" in texts() and "Pause" in texts(), texts())

    # Local time interpolation while playing
    tick[0] += 5000
    run_timer()
    ok("elapsed time interpolates locally (+5s -> 01:19)", "01:19 / 03:35" in texts(), texts())

    # Fallback F3N| prefix support (even when swapped into body)
    notices[900] = [(0x4243, "dev.fit3.toolkit", "Fallback Track - Artist", "F3N|0|12|120|60")]
    run_timer()
    ok("fallback F3N| header in body parsed cleanly", "Earbuds: 60%" in texts() and "Fallback Track" in texts() and "Play" in texts(), texts())
    notices[900] = [(0x4244, "dev.fit3.toolkit", "F3M|1|79|215|85", "Bohemian Rhapsody - Queen")]
    run_timer()
    seq_active = 0x4244

    # Verify seek hitbox cleared FL_GESTURE_BUBBLE
    kids = children(scr)
    # Children order: badge(0), l_title(1), l_artist(2), l_time(3), bar_bg(4), bar_fill(5), bar_knob(6), bar_hit(7), b_prev(8), b_play(9), b_next(10), b_voldn(11), b_volup(12), b_sync(13)
    bar_hit = kids[7]
    flags = e.u32(bar_hit + 0x24)
    ok("seek hitbox clears FL_GESTURE_BUBBLE (bit 15)", (flags & FL_GESTURE_BUBBLE) == 0, hex(flags))

    # Drag-to-seek to midpoint (BAR_X=14, BAR_W=228 -> x=128 -> 107s)
    pt[0] = 128
    e.call(A["event_send"], bar_hit, EV_PRESSED, 0)
    e.call(A["event_send"], bar_hit, EV_PRESSING, 0)
    e.call(A["event_send"], bar_hit, EV_RELEASED, 0)
    ok("drag-to-seek sends S:107 command", len(sent) == 1 and sent[-1] == (seq_active, "S:107", 5), sent)

    # Gesture on seek hitbox is consumed
    c0 = consumed[0]
    e.call(A["event_send"], bar_hit, EV_GESTURE, 0)
    ok("gesture on seek hitbox is consumed", consumed[0] == c0 + 1)

    # Transport + volume + sync buttons
    for idx, expected in [(9, "T"), (10, "N"), (8, "P"), (12, "V+"), (11, "V-"), (13, "R")]:
        e.call(A["event_send"], kids[idx], EV_CLICKED, 0)
        ok("button %s sends %r" % (idx, expected), sent[-1][1] == expected and sent[-1][0] == seq_active, sent[-1])

    # Back & destroy
    ok("back() returns 0", e.call(fn_back, st) == 0)
    freed.clear()
    e.call(fn_destroy, st)
    ok("destroy() frees state", st in freed, [hex(x) for x in freed])

    print("%d/%d passed" % (sum(res), len(res)))
    return 0 if all(res) else 1


if __name__ == "__main__":
    sys.exit(main())
