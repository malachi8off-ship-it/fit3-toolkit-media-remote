/* SPDX-License-Identifier: Apache-2.0 */
/* apps/music_remote.c: Phone Media Remote + Earbud Battery for Galaxy Fit3 (R390XXU0AZA3).
 *
 * Communicates with the Android Fit3 Toolkit companion bridge via the documented notification +
 * RemoteInput path (docs/details.md section 8):
 *   - Phone -> Watch: scans RAM notices via 0x2c0ed1f8 for package "dev.fit3.toolkit" and parses
 *     title "F3M|<play>|<pos_s>|<dur_s>|<bat>" and text "<Title> - <Artist>".
 *   - Watch -> Phone: sends short ASCII commands ("T", "N", "P", "V+", "V-", "S:<sec>", "R") via
 *     send_reply (0x2c112f58) to the active notice's seq_id.
 *
 * Freestanding C: no globals, no .data/.bss, no libc/libgcc; all state lives in app_malloc. */
#include "ui.h"
#include "icons.h"

#define lv_indev_get_point(i, p)     F(0x2c279310, void, (lv_indev_t *, i32 *))(i, p)
#define lv_label_set_long_mode(o, m) F(0x2c28eb48, void, (lv_obj_t *, u32))(o, m)
#define phone_linked()               F(0x2c0e6ef4, u32, (void))()
#define fetch_group(b, maxc, g, m, idx, cnt) F(0x2c0eb840, u32, (void *, u32, u32, u32, u32, void *))(b, maxc, g, m, idx, cnt)
#define fetch_notice(b, g, i, cnt)   F(0x2c0ed1f8, u32, (void *, u32, u32, u32, void *))(b, 1, g, i, cnt)
#define send_reply(seq, txt, n)      F(0x2c112f58, u32, (u32, const char *, u32))(seq, txt, n)

#define LV_LABEL_LONG_SCROLL_CIRCULAR 3u
#define FL_GESTURE_BUBBLE (1u << 15)
#define EV_PRESSING 2u
#define EV_PRESS_LOST 3u
#define EV_RELEASED 8u

#define NOTICE_GROUPS 64
#define NOTICE_BUF_SZ 0x600
#define OFF_GROUP     0x118
#define OFF_SEQ_ID    0x124
#define OFF_TITLE     0x1b8
#define OFF_TEXT      0x25a
#define OFF_PKG       0x524

#define BAR_X 14
#define BAR_Y 176
#define BAR_W 228
#define BAR_H 8
#define KNOB_D 18

#define STR_MAX 64
#define C_GOOD 0x3e6c

typedef struct {
    u32 seq_id;
    u32 pos_s, dur_s, sync_tick, drag_s;
    i32 bat;
    u8 playing, has_notice, dragging, pad;
    lv_obj_t *badge, *l_bat, *l_title, *l_artist, *l_time;
    lv_obj_t *bar_bg, *bar_fill, *bar_knob, *bar_hit;
    lv_obj_t *b_prev, *b_play, *l_play, *b_next, *b_voldn, *b_volup, *b_sync;
    lv_timer_t *timer;
    char title[STR_MAX], artist[STR_MAX], dbg[STR_MAX];
    char c_bat[TXT_MAX], c_time[TXT_MAX], c_play[TXT_MAX];
    char c_title[STR_MAX], c_artist[STR_MAX];
    char last_hdr[STR_MAX], last_body[STR_MAX];
    u8 nbuf[NOTICE_BUF_SZ];
} MusicRemote;

static int str_eq(const char *a, const char *b) {
    while (*a && *a == *b) { a++; b++; }
    return *a == *b;
}

static void str_copy(char *dst, const char *src, int cap) {
    int i = 0;
    while (i < cap - 1 && src[i]) { dst[i] = src[i]; i++; }
    dst[i] = 0;
}

static void set_long_txt(lv_obj_t *lab, char *cache, const char *t, int cap) {
    int i = 0;
    while (i < cap - 1 && t[i] && cache[i] == t[i]) i++;
    if (cache[i] == t[i] && (i == cap - 1 || !t[i])) return;
    str_copy(cache, t, cap);
    lv_label_set_text(lab, cache);
}

static char *fmt_mmss(char *b, u32 s) {
    u32 m = s / 60u;
    b = putn(b, m, 2);
    b = put(b, ":");
    return putn(b, s % 60u, 2);
}

static const char *parse_int(const char *p, i32 *out) {
    i32 sign = 1, v = 0;
    if (*p == '-') { sign = -1; p++; }
    if (*p < '0' || *p > '9') return 0;
    while (*p >= '0' && *p <= '9') { v = v * 10 + (*p - '0'); p++; }
    *out = v * sign;
    return p;
}

static int is_bridge_hdr(const char *t) {
    return t[0] == 'F' && t[1] == '3' && (t[2] == 'M' || t[2] == 'N') && t[3] == '|';
}

static int parse_header(const char *hdr, u8 *play, u32 *pos, u32 *dur, i32 *bat) {
    i32 p0 = 0, p1 = 0, p2 = 0, p3 = 0;
    if (!is_bridge_hdr(hdr)) return 0;
    const char *p = parse_int(hdr + 4, &p0);
    if (!p || *p != '|') return 0;
    p = parse_int(p + 1, &p1);
    if (!p || *p != '|') return 0;
    p = parse_int(p + 1, &p2);
    if (!p || *p != '|') return 0;
    p = parse_int(p + 1, &p3);
    if (!p) return 0;
    *play = (u8)(p0 ? 1 : 0);
    *pos = p1 > 0 ? (u32)p1 : 0u;
    *dur = p2 > 0 ? (u32)p2 : 0u;
    *bat = p3;
    return 1;
}

static void parse_body(const char *body, char *title, char *artist) {
    const char *sep = 0;
    for (const char *p = body; p[0] && p[1] && p[2]; p++) {
        if (p[0] == ' ' && p[1] == '-' && p[2] == ' ') { sep = p; break; }
    }
    if (sep) {
        int n = (int)(sep - body);
        if (n >= STR_MAX) n = STR_MAX - 1;
        for (int i = 0; i < n; i++) title[i] = body[i];
        title[n] = 0;
        str_copy(artist, sep + 3, STR_MAX);
    } else {
        str_copy(title, body[0] ? body : "No Media", STR_MAX);
        artist[0] = 0;
    }
}

static u32 current_pos(const MusicRemote *s) {
    if (s->dragging) return s->drag_s;
    u32 pos = s->pos_s;
    if (s->playing && s->dur_s > 0) {
        pos += (lv_tick_get() - s->sync_tick) / 1000u;
    }
    if (s->dur_s > 0 && pos > s->dur_s) pos = s->dur_s;
    return pos;
}

static void render(MusicRemote *s) {
    char b[TXT_MAX], *p;
    u32 linked = phone_linked();

    if (!linked) {
        set_txt(s->l_bat, s->c_bat, "Watch Disconnected");
        set_text_color(s->l_bat, C_WARN);
    } else if (!s->has_notice) {
        set_txt(s->l_bat, s->c_bat, "Open Bridge on Phone");
        set_text_color(s->l_bat, C_MUTED);
    } else if (s->bat >= 0 && s->bat <= 100) {
        p = put(b, "Earbuds: ");
        p = putn(p, (u32)s->bat, 1);
        put(p, "%");
        set_txt(s->l_bat, s->c_bat, b);
        set_text_color(s->l_bat, C_GOOD);
    } else {
        set_txt(s->l_bat, s->c_bat, "Phone Audio");
        set_text_color(s->l_bat, C_WHITE);
    }

    set_long_txt(s->l_title, s->c_title, s->has_notice ? s->title : "Media Remote", STR_MAX);
    set_long_txt(s->l_artist, s->c_artist, s->has_notice ? s->artist : (s->dbg[0] ? s->dbg : "Waiting for bridge..."), STR_MAX);

    u32 cur = current_pos(s);
    p = fmt_mmss(b, cur);
    p = put(p, " / ");
    fmt_mmss(p, s->dur_s);
    set_txt(s->l_time, s->c_time, b);

    i32 fill_w = 0;
    if (s->dur_s > 0) {
        u32 cl = cur > s->dur_s ? s->dur_s : cur;
        fill_w = (i32)((cl * (u32)BAR_W) / s->dur_s);
    }
    if (fill_w < 0) fill_w = 0;
    if (fill_w > BAR_W) fill_w = BAR_W;
    lv_obj_set_size(s->bar_fill, fill_w > 0 ? fill_w : 1, BAR_H);
    if (fill_w == 0) lv_obj_add_flag(s->bar_fill, FL_HIDDEN);
    else lv_obj_clear_flag(s->bar_fill, FL_HIDDEN);

    i32 kx = BAR_X + fill_w - KNOB_D / 2;
    if (kx < BAR_X - KNOB_D / 2) kx = BAR_X - KNOB_D / 2;
    if (kx > BAR_X + BAR_W - KNOB_D / 2) kx = BAR_X + BAR_W - KNOB_D / 2;
    lv_obj_set_pos(s->bar_knob, kx, BAR_Y + BAR_H / 2 - KNOB_D / 2);

    set_txt(s->l_play, s->c_play, s->playing ? "Pause" : "Play");
    set_bg_color(s->b_play, (linked && s->has_notice) ? C_BTN : C_BTN_OFF);
}

static void check_record(const u8 *nbuf, int *found, u32 *best_seq, char *hdr, char *body) {
    u32 seq = *(const u32 *)(nbuf + OFF_SEQ_ID);
    const char *t = (const char *)(nbuf + OFF_TITLE);
    const char *x = (const char *)(nbuf + OFF_TEXT);
    const char *h = 0, *b = 0;
    if (is_bridge_hdr(t)) { h = t; b = x; }
    else if (is_bridge_hdr(x)) { h = x; b = t; }
    if (h && (!*found || seq >= *best_seq)) {
        *found = 1;
        *best_seq = seq;
        str_copy(hdr, h, STR_MAX);
        str_copy(body, b, STR_MAX);
    }
}

static void fmt_diag(char *out, u8 gcnt, u32 gid, const u8 *nbuf) {
    char *p = put(out, "G=");
    p = putn(p, gcnt, 1);
    p = put(p, " id=");
    p = putn(p, gid, 1);
    p = put(p, " ");
    const char *t = (const char *)(nbuf + OFF_TITLE);
    const char *x = (const char *)(nbuf + OFF_TEXT);
    const char *s = t[0] ? t : x;
    int left = STR_MAX - 1 - (int)(p - out);
    for (int i = 0; i < left && s[i]; i++) *p++ = s[i];
    *p = 0;
}

static void poll_notices(MusicRemote *s) {
    u32 best_seq = 0;
    int found = 0, have_diag = 0;
    char hdr[STR_MAX], body[STR_MAX];
    hdr[0] = 0; body[0] = 0;

    u8 gcnt = 0;
    for (u32 gi = 0; gi == 0 || gi < gcnt; gi++) {
        fill8(s->nbuf, 0, NOTICE_BUF_SZ);
        if (!fetch_group(s->nbuf, 1, 0, 0, gi, &gcnt) || gcnt == 0) break;
        u32 gid = *(const u32 *)(s->nbuf + OFF_GROUP);
        if (!have_diag) {
            have_diag = 1;
            fmt_diag(s->dbg, gcnt, gid, s->nbuf);
        }
        check_record(s->nbuf, &found, &best_seq, hdr, body);

        u8 ccnt = 0;
        fill8(s->nbuf, 0, NOTICE_BUF_SZ);
        fetch_notice(s->nbuf, gid, 0, &ccnt);
        for (u32 ci = 0; ci < ccnt; ci++) {
            if (ci > 0) {
                fill8(s->nbuf, 0, NOTICE_BUF_SZ);
                fetch_notice(s->nbuf, gid, ci, &ccnt);
            }
            if (!have_diag) {
                have_diag = 1;
                fmt_diag(s->dbg, gcnt, gid, s->nbuf);
            }
            check_record(s->nbuf, &found, &best_seq, hdr, body);
        }
    }

    if (!found) {
        if (!have_diag) put(s->dbg, "G=0 (no notices)");
        return;
    }

    u8 play = 0; u32 pos = 0, dur = 0; i32 bat = -1;
    if (!parse_header(hdr, &play, &pos, &dur, &bat)) return;

    s->has_notice = 1;
    if (best_seq != s->seq_id || !str_eq(hdr, s->last_hdr) || !str_eq(body, s->last_body)) {
        s->seq_id = best_seq;
        str_copy(s->last_hdr, hdr, STR_MAX);
        str_copy(s->last_body, body, STR_MAX);
        s->playing = play;
        s->pos_s = pos;
        s->dur_s = dur;
        s->bat = bat;
        s->sync_tick = lv_tick_get();
        parse_body(body, s->title, s->artist);
    }
}

static void send_cmd(MusicRemote *s, const char *cmd) {
    if (!phone_linked() || !s->has_notice) { motor_once(4, 1); return; }
    u32 n = 0;
    while (cmd[n]) n++;
    send_reply(s->seq_id, cmd, n);
    motor_once(1, 1);
}

static void on_btn(lv_event_t *e) {
    MusicRemote *s = (MusicRemote *)lv_event_get_user_data(e);
    lv_obj_t *t = lv_event_get_target(e);
    if (lv_event_get_code(e) != EV_CLICKED) return;
    if (t == s->b_play) {
        s->playing = !s->playing;
        if (!s->playing) s->pos_s = current_pos(s);
        else s->sync_tick = lv_tick_get();
        send_cmd(s, "T");
    } else if (t == s->b_prev) {
        send_cmd(s, "P");
    } else if (t == s->b_next) {
        send_cmd(s, "N");
    } else if (t == s->b_voldn) {
        send_cmd(s, "V-");
    } else if (t == s->b_volup) {
        send_cmd(s, "V+");
    } else if (t == s->b_sync) {
        send_cmd(s, "R");
    }
    render(s);
}

static void on_seek(lv_event_t *e) {
    MusicRemote *s = (MusicRemote *)lv_event_get_user_data(e);
    u32 code = lv_event_get_code(e);
    if (code == EV_GESTURE) { ui_gesture_consume(); return; }
    if (code == EV_PRESS_LOST) { s->dragging = 0; render(s); return; }
    if (code == EV_PRESSED || code == EV_PRESSING) {
        if (s->dur_s == 0) return;
        i32 pt[2] = { 0, 0 };
        lv_indev_t *indev = lv_indev_get_act();
        if (!indev) return;
        lv_indev_get_point(indev, pt);
        i32 x = pt[0] - BAR_X;
        if (x < 0) x = 0;
        if (x > BAR_W) x = BAR_W;
        s->dragging = 1;
        s->drag_s = (u32)x * s->dur_s / (u32)BAR_W;
        render(s);
    } else if (code == EV_RELEASED || code == EV_CLICKED) {
        if (!s->dragging) return;
        s->dragging = 0;
        s->pos_s = s->drag_s;
        s->sync_tick = lv_tick_get();
        char cmd[20], *p = put(cmd, "S:");
        putn(p, s->pos_s, 1);
        send_cmd(s, cmd);
        render(s);
    }
}

static void on_tick(lv_timer_t *t) {
    MusicRemote *s = (MusicRemote *)timer_user_data(t);
    poll_notices(s);
    render(s);
}

static lv_obj_t *mk_round_btn(lv_obj_t *root, i32 x, i32 y, i32 w, i32 h, const char *txt, lv_obj_t **lab, void (*cb)(lv_event_t *), void *ud) {
    lv_obj_t *b = mk_box(root, x, y, w, h, h / 2, C_BTN);
    lv_obj_t *l = mk_text(b, 0, (h - 24) / 2, w, FT_SMALL, C_WHITE, ALIGN_CENTER, txt);
    if (lab) *lab = l;
    lv_obj_add_event_cb(b, cb, 0, ud);
    return b;
}

static void *music_create(lv_obj_t *root) {
    MusicRemote *s = (MusicRemote *)app_malloc(sizeof(MusicRemote));
    if (!s) return 0;
    fill8(s, 0, sizeof(MusicRemote));
    s->bat = -1;

    s->badge = mk_box(root, 14, 8, 228, 30, 15, C_CARD);
    s->l_bat = mk_text(s->badge, 0, 3, 228, FT_SMALL, C_MUTED, ALIGN_CENTER, "");

    s->l_title = mk_text(root, 12, 48, 232, FT_NAME, C_WHITE, ALIGN_CENTER, "");
    lv_label_set_long_mode(s->l_title, LV_LABEL_LONG_SCROLL_CIRCULAR);

    s->l_artist = mk_text(root, 12, 88, 232, FT_SMALL, C_MUTED, ALIGN_CENTER, "");
    lv_label_set_long_mode(s->l_artist, LV_LABEL_LONG_SCROLL_CIRCULAR);

    s->l_time = mk_text(root, 0, 126, SCREEN_W, FT_SMALL, C_MUTED, ALIGN_CENTER, "00:00 / 00:00");

    s->bar_bg = mk_box(root, BAR_X, BAR_Y, BAR_W, BAR_H, BAR_H / 2, C_LINE);
    s->bar_fill = mk_box(root, BAR_X, BAR_Y, 1, BAR_H, BAR_H / 2, C_BTN);
    s->bar_knob = mk_box(root, BAR_X - KNOB_D / 2, BAR_Y + BAR_H / 2 - KNOB_D / 2, KNOB_D, KNOB_D, KNOB_D / 2, C_WHITE);
    lv_obj_clear_flag(s->bar_bg, FL_CLICKABLE);
    lv_obj_clear_flag(s->bar_fill, FL_CLICKABLE);
    lv_obj_clear_flag(s->bar_knob, FL_CLICKABLE);

    s->bar_hit = mk_box(root, 4, 152, 248, 56, 0, C_BLACK);
    set_bg_opa(s->bar_hit, 0);
    lv_obj_clear_flag(s->bar_hit, FL_GESTURE_BUBBLE);
    lv_obj_add_event_cb(s->bar_hit, on_seek, 0, s);

    s->b_prev = mk_round_btn(root, 8, 222, 72, 60, "|<", 0, on_btn, s);
    s->b_play = mk_round_btn(root, 88, 222, 80, 60, "Play", &s->l_play, on_btn, s);
    s->b_next = mk_round_btn(root, 176, 222, 72, 60, ">|", 0, on_btn, s);

    s->b_voldn = mk_round_btn(root, 8, 298, 114, 52, "Vol -", 0, on_btn, s);
    s->b_volup = mk_round_btn(root, 134, 298, 114, 52, "Vol +", 0, on_btn, s);

    s->b_sync = mk_round_btn(root, 78, 360, 100, 34, "Sync", 0, on_btn, s);
    set_bg_color(s->b_sync, C_CARD);

    poll_notices(s);
    render(s);
    s->timer = lv_timer_create(on_tick, 500, s);
    return s;
}

static int music_back(void *st) { (void)st; return 0; }

static void music_destroy(void *st) {
    MusicRemote *s = (MusicRemote *)st;
    if (s->timer) lv_timer_del(s->timer);
    s->timer = 0;
    app_free(s);
}

APP_EXPORT(music_remote, "Media Remote", 0, music_create, music_back, music_destroy)
