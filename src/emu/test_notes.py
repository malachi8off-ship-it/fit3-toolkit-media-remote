# SPDX-License-Identifier: Apache-2.0
"""test_notes.py: tests src/watch/apps/notes.c (via local/f3x/notes.f3x or fresh compile) in the
Unicorn firmware emulator (local/re/main-stock.bin): notice parsing, paging/nav buttons,
on-watch QWERTY/T9 keyboard, NEW|<text> dispatch, back() overlay handling, and cleanup.

    local/venv/Scripts/python.exe -I src/emu/test_notes.py
"""
import os
import shutil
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
SRC = os.path.join(ROOT, "src", "watch", "apps", "notes.c")
F3X_PATH = os.path.join(ROOT, "local", "f3x", "notes.f3x")

EV_CLICKED = 7


def load_f3x():
    if shutil.which("arm-none-eabi-gcc"):
        wd = tempfile.mkdtemp(prefix="t_notes_")
        image, off, rel = f3x.compile_app(SRC, wd, [gen.generate(list(gen.APPS), False, os.path.join(wd, "gen"))])
        blob = f3x.pack(f3x.default_name(SRC), image, off, rel, mkicon.encode_indexed4(*mkicon.draw("notes", 64)))
        parsed = f3x.parse(blob)
        return parsed, image, off, rel
    parsed = f3x.parse(open(F3X_PATH, "rb").read())
    return parsed, parsed["image"], parsed["app_off"], parsed["relocs"]


def main():
    if not os.path.exists(IMG):
        print("SKIP: need local/re/main-stock.bin")
        return 0
    if not shutil.which("arm-none-eabi-gcc") and not os.path.exists(F3X_PATH):
        print("SKIP: need arm-none-eabi-gcc or local/f3x/notes.f3x")
        return 0

    res = []
    ok = lambda name, cond, obs="": (res.append(bool(cond)), print("%s %s %s" % ("PASS" if cond else "FAIL", name, obs)))

    parsed, image, app_off, rel = load_f3x()
    ok("loaded notes.f3x cleanly (%d B image, %d relocs)" % (len(image), len(rel)), len(image) > 0 and parsed["name"] == "Notes")

    p = Probe(IMG)
    e = p.e
    e.max_insns = 300_000_000
    tick = [1000]
    heap_next = [0x20600000]
    freed = []
    sent = []
    motors = []
    linked = [1]
    files = {}
    fds = {}
    next_fd = [10]
    notices = {}  # group -> list of (seq_id, pkg, title, text)

    def malloc_cb(em):
        a = heap_next[0]
        n = (em.arg(0) + 15) & ~15
        heap_next[0] += n
        em.write(a, bytes(n))
        return a

    def fetch_group_cb(em):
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
            buf_reg = em.arg(0)
            em.w32(buf_reg, 0x23)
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

    def f_open_cb(em):
        path = em.cstr(em.arg(0))
        mode = em.cstr(em.arg(1))
        if mode.startswith("r"):
            if path not in files:
                return 0xffffffff
            fd = next_fd[0]; next_fd[0] += 1
            fds[fd] = [path, 0, "r"]
            return fd
        fd = next_fd[0]; next_fd[0] += 1
        files[path] = bytearray()
        fds[fd] = [path, 0, "w"]
        return fd

    def f_read_cb(em):
        fd, buf, n = em.arg(0), em.arg(1), em.arg(2)
        if fd not in fds:
            return 0
        path, pos, _ = fds[fd]
        data = files.get(path, b"")
        chunk = data[pos:pos + n]
        em.write(buf, bytes(chunk))
        fds[fd][1] += len(chunk)
        return len(chunk)

    def f_write_cb(em):
        fd, buf, n = em.arg(0), em.arg(1), em.arg(2)
        if fd not in fds:
            return 0
        path, _, _ = fds[fd]
        files[path].extend(em.read(buf, n))
        return n

    def f_close_cb(em):
        fds.pop(em.arg(0), None)
        return 0

    e.hook(0x2c288ef4, lambda em: tick[0])
    e.hook(0x2c0eb00c, malloc_cb)
    e.hook(0x2c0eb018, lambda em: freed.append(em.arg(0)) or 0)
    e.hook(0x2c1423f8, lambda em: motors.append((em.arg(0), em.arg(1))) or 1)
    e.hook(0x2c0e6ef4, lambda em: linked[0])
    e.hook(0x2c0eb840, fetch_group_cb)
    e.hook(0x2c0ed1f8, fetch_notice_cb)
    e.hook(0x2c112f58, lambda em: sent.append((em.arg(0), em.cstr(em.arg(1), 256), em.arg(2))) or 1)
    e.hook(0x2c0c575c, f_open_cb)
    e.hook(0x2c142dcc, f_read_cb)
    e.hook(0x2c142ee0, f_write_cb)
    e.hook(0x2c142c24, f_close_cb)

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

    def texts(o=None):
        return [e.cstr(e.u32(l + 0x2c), 300) for l in labels(o or scr)]

    def find_btn(root_obj, caption):
        for c in children(root_obj):
            if caption in texts(c):
                return c
            found = find_btn(c, caption)
            if found:
                return found
        return 0

    def run_timer():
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

    ok("initial screen shows waiting state", "Open Bridge on Phone" in texts() and "Notes" in texts(), texts())

    # Inject an F3N notice in group 900
    notices[900] = [(0x5100, "dev.fit3.toolkit", "F3N|1|3|1/2|Shopping List", "Milk\nEggs\nBread")]
    run_timer()
    ok("F3N notice parsed: status, title, and body",
       "Note 1/3  Pg 1/2" in texts() and "Shopping List" in texts() and "Milk\nEggs\nBread" in texts(), texts())

    # Empty state notice
    notices[900] = [(0x5101, "dev.fit3.toolkit", "F3N|0|0|0/0|No Notes", "Tap + New on watch or add a note on phone.")]
    run_timer()
    ok("empty F3N notice shows No Notes", "No Notes" in texts(), texts())

    # Restore active note
    notices[900] = [(0x5102, "dev.fit3.toolkit", "F3N|2|3|2/2|Grocery", "Apples and Bananas")]
    run_timer()
    seq_active = 0x5102
    ok("updated F3N notice parsed", "Note 2/3  Pg 2/2" in texts() and "Grocery" in texts(), texts())

    # Test nav & delete buttons: children of scr: badge(0), l_title(1), body_card(2), b_prev(3), b_new(4), b_next(5), b_pg_prev(6), b_del(7), b_pg_next(8)
    kids = children(scr)
    for idx, expected in [(3, "N-"), (5, "N+"), (6, "P-"), (8, "P+"), (7, "DEL")]:
        e.call(A["event_send"], kids[idx], EV_CLICKED, 0)
        ok("button %s sends %r" % (idx, expected), sent[-1] == (seq_active, expected, len(expected)), sent[-1])

    # Open + New keyboard overlay
    n_before = len(children(scr))
    e.call(A["event_send"], kids[4], EV_CLICKED, 0)
    ok("+ New opens keyboard overlay", len(children(scr)) == n_before + 1)

    # back() closes keyboard overlay and returns 1
    ok("back() closes keyboard overlay and returns 1", e.call(fn_back, st) == 1 and len(children(scr)) == n_before)

    # Re-open + New, type "Hi" on QWERTY (auto-cap gives 'H', then 'i'), and Send
    e.call(A["event_send"], kids[4], EV_CLICKED, 0)
    kb_root = children(scr)[-1]
    kb_pad = children(kb_root)[4]
    btn_h = find_btn(kb_pad, "H")
    ok("found 'H' key on QWERTY pad", btn_h != 0)
    e.call(A["event_send"], btn_h, EV_CLICKED, 0)
    btn_i = find_btn(kb_pad, "i")
    ok("found 'i' key after auto-cap lowered", btn_i != 0)
    e.call(A["event_send"], btn_i, EV_CLICKED, 0)
    ok("typed text preview shows Hi_", "Hi_" in texts(kb_root) and "2/100" in texts(kb_root), texts(kb_root))

    btn_send = find_btn(kb_root, "Send")
    e.call(A["event_send"], btn_send, EV_CLICKED, 0)
    ok("Send dispatches NEW|Hi", sent[-1] == (seq_active, "NEW|Hi", 6), sent[-1])

    # Advance tick > 700ms and run timer to auto-close Sent overlay
    tick[0] += 800
    run_timer()
    ok("keyboard closes after Sent timeout", len(children(scr)) == n_before)

    # Test T9 mode: open + New, switch to T9, tap 'abc' twice -> 'B' (auto-cap), Send -> NEW|B
    e.call(A["event_send"], kids[4], EV_CLICKED, 0)
    kb_root = children(scr)[-1]
    btn_mode = find_btn(kb_root, "QWE")
    e.call(A["event_send"], btn_mode, EV_CLICKED, 0)
    ok("switched keyboard to T9 mode", find_btn(kb_root, "T9") != 0)
    kb_pad = children(kb_root)[4]
    btn_abc = find_btn(kb_pad, "abc")
    e.call(A["event_send"], btn_abc, EV_CLICKED, 0)
    tick[0] += 200
    btn_abc = find_btn(kb_pad, "abc")
    e.call(A["event_send"], btn_abc, EV_CLICKED, 0)
    ok("T9 multi-tap 'abc' x2 produces 'B_'", "B_" in texts(kb_root), texts(kb_root))
    e.call(A["event_send"], find_btn(kb_root, "Send"), EV_CLICKED, 0)
    ok("T9 Send dispatches NEW|B", sent[-1] == (seq_active, "NEW|B", 5), sent[-1])
    tick[0] += 800
    run_timer()

    # Back & destroy
    ok("back() returns 0 when keyboard closed", e.call(fn_back, st) == 0)
    freed.clear()
    e.call(fn_destroy, st)
    ok("destroy() frees state", st in freed, [hex(x) for x in freed])

    print("%d/%d passed" % (sum(res), len(res)))
    return 0 if all(res) else 1


if __name__ == "__main__":
    sys.exit(main())
