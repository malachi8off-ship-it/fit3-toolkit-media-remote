/* SPDX-License-Identifier: Apache-2.0 */
/* apps/notes.c: Two-way Notes for Galaxy Fit3 (R390XXU0AZA3).
 *
 * Communicates with the Android Fit3 Toolkit companion bridge via notification + RemoteInput:
 *   - Phone -> Watch: scans RAM notices via 0x2c0eb840 / 0x2c0ed1f8 for "F3N|" and parses
 *     title "F3N|<index>|<total>|<page>/<pages>|<note_title>" and text "<note_body_chunk>".
 *   - Watch -> Phone: sends "N+", "N-", "P+", "P-", "DEL", and "NEW|<text>" via 0x2c112f58.
 *
 * Includes an on-watch QWERTY / T9 multi-tap keyboard overlay (reusing kbd.c's layout and
 * interaction model) for creating new notes directly from the watch.
 *
 * Freestanding C: no globals, no .data/.bss, no libc/libgcc; all state lives in app_malloc. */
#include "ui.h"

#define lv_label_set_long_mode(o, m) F(0x2c28eb48, void, (lv_obj_t *, u32))(o, m)
#define phone_linked()               F(0x2c0e6ef4, u32, (void))()
#define fetch_group(b, maxc, g, m, idx, cnt) F(0x2c0eb840, u32, (void *, u32, u32, u32, u32, void *))(b, maxc, g, m, idx, cnt)
#define fetch_notice(b, g, i, cnt)   F(0x2c0ed1f8, u32, (void *, u32, u32, u32, void *))(b, 1, g, i, cnt)
#define send_reply(seq, txt, n)      F(0x2c112f58, u32, (u32, const char *, u32))(seq, txt, n)

#define LV_LABEL_LONG_SCROLL_CIRCULAR 3u

#define NOTICE_BUF_SZ 0x600
#define OFF_GROUP     0x118
#define OFF_SEQ_ID    0x124
#define OFF_TITLE     0x1b8
#define OFF_TEXT      0x25a

#define HDR_MAX   128
#define TITLE_MAX 64
#define BODY_MAX  280
#define KB_MAX    100
#define KB_KEYS   40
#define KB_VIEW_H 58
#define KB_RADIUS 6
#define KB_SAVE   "/user/kbd.sav"

#define C_GOOD    0x3e6c

enum { K_CHAR, K_SHIFT, K_SYM, K_ABC, K_DEL, K_SPACE, K_GROUP };

typedef struct {
    lv_obj_t *o;
    char s[12];
    u8 code;
} Key;

typedef struct {
    lv_obj_t *root;
    lv_obj_t *badge, *l_status, *l_title, *body_card, *l_body;
    lv_obj_t *b_prev, *b_new, *b_next, *b_pg_prev, *b_del, *b_pg_next;
    lv_timer_t *timer;

    u32 seq_id;
    u32 idx, total, page, pages;
    u8 has_notice;

    char title[TITLE_MAX], body[BODY_MAX];
    char c_status[TXT_MAX], c_title[TITLE_MAX], c_body[BODY_MAX];
    char last_hdr[HDR_MAX], last_body[BODY_MAX];

    /* On-watch keyboard overlay */
    lv_obj_t *kb_root, *kb_field, *kb_view, *kb_txt, *kb_pad;
    lv_obj_t *kb_b_mode, *kb_l_mode, *kb_b_cancel, *kb_b_send, *kb_l_cnt, *kb_over;
    u32 tap_t, over_t;
    i32 tap_key;
    u8 tap_i, kb_mode, kb_layer, kb_shift, kb_len, kb_ok, kb_pending, kb_tap_up;
    Key keys[KB_KEYS];
    int nkeys;
    char kb_buf[KB_MAX + 4], kb_disp[KB_MAX + 8], kb_t_cnt[TXT_MAX];

    u8 nbuf[NOTICE_BUF_SZ];
} NotesState;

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

static const char *parse_uint(const char *p, u32 *out) {
    u32 v = 0;
    if (*p < '0' || *p > '9') return 0;
    while (*p >= '0' && *p <= '9') { v = v * 10u + (u32)(*p - '0'); p++; }
    *out = v;
    return p;
}

static int is_f3n_hdr(const char *t) {
    return t[0] == 'F' && t[1] == '3' && t[2] == 'N' && t[3] == '|';
}

/* Parses "F3N|<index>|<total>|<page>/<pages>|<note_title>" */
static int parse_f3n_header(const char *hdr, u32 *idx, u32 *total, u32 *page, u32 *pages, char *title) {
    if (!is_f3n_hdr(hdr)) return 0;
    u32 i = 0, tot = 0, pg = 0, pgs = 0;
    const char *p = parse_uint(hdr + 4, &i);
    if (!p || *p != '|') return 0;
    p = parse_uint(p + 1, &tot);
    if (!p || *p != '|') return 0;
    p = parse_uint(p + 1, &pg);
    if (!p || *p != '/') return 0;
    p = parse_uint(p + 1, &pgs);
    if (!p || *p != '|') return 0;
    *idx = i;
    *total = tot;
    *page = pg;
    *pages = pgs;
    str_copy(title, p + 1, TITLE_MAX);
    return 1;
}

static void check_record(const u8 *nbuf, int *found, u32 *best_seq, char *hdr, char *body) {
    u32 seq = *(const u32 *)(nbuf + OFF_SEQ_ID);
    const char *t = (const char *)(nbuf + OFF_TITLE);
    const char *x = (const char *)(nbuf + OFF_TEXT);
    const char *h = 0, *b = 0;
    if (is_f3n_hdr(t)) { h = t; b = x; }
    else if (is_f3n_hdr(x)) { h = x; b = t; }
    if (h && (!*found || seq >= *best_seq)) {
        *found = 1;
        *best_seq = seq;
        str_copy(hdr, h, HDR_MAX);
        str_copy(body, b, BODY_MAX);
    }
}

static void poll_notices(NotesState *s) {
    u32 best_seq = 0;
    int found = 0;
    char hdr[HDR_MAX], body[BODY_MAX];
    hdr[0] = 0;
    body[0] = 0;

    u8 gcnt = 0;
    for (u32 gi = 0; gi == 0 || gi < gcnt; gi++) {
        fill8(s->nbuf, 0, NOTICE_BUF_SZ);
        if (!fetch_group(s->nbuf, 1, 0, 0, gi, &gcnt) || gcnt == 0) break;
        u32 gid = *(const u32 *)(s->nbuf + OFF_GROUP);
        check_record(s->nbuf, &found, &best_seq, hdr, body);

        u8 ccnt = 0;
        fill8(s->nbuf, 0, NOTICE_BUF_SZ);
        fetch_notice(s->nbuf, gid, 0, &ccnt);
        for (u32 ci = 0; ci < ccnt; ci++) {
            if (ci > 0) {
                fill8(s->nbuf, 0, NOTICE_BUF_SZ);
                fetch_notice(s->nbuf, gid, ci, &ccnt);
            }
            check_record(s->nbuf, &found, &best_seq, hdr, body);
        }
    }

    if (!found) return;

    u32 idx = 0, tot = 0, pg = 0, pgs = 0;
    char parsed_title[TITLE_MAX];
    if (!parse_f3n_header(hdr, &idx, &tot, &pg, &pgs, parsed_title)) return;

    s->has_notice = 1;
    if (best_seq != s->seq_id || !str_eq(hdr, s->last_hdr) || !str_eq(body, s->last_body)) {
        s->seq_id = best_seq;
        str_copy(s->last_hdr, hdr, HDR_MAX);
        str_copy(s->last_body, body, BODY_MAX);
        s->idx = idx;
        s->total = tot;
        s->page = pg;
        s->pages = pgs;
        str_copy(s->title, parsed_title[0] ? parsed_title : "Notes", TITLE_MAX);
        str_copy(s->body, body, BODY_MAX);
        lv_obj_scroll_to_y(s->body_card, 0, 0);
    }
}

static void render(NotesState *s) {
    char b[TXT_MAX], *p;
    u32 linked = phone_linked();

    if (!linked) {
        set_txt(s->l_status, s->c_status, "Watch Disconnected");
        set_text_color(s->l_status, C_WARN);
    } else if (!s->has_notice) {
        set_txt(s->l_status, s->c_status, "Open Bridge on Phone");
        set_text_color(s->l_status, C_MUTED);
    } else if (s->total == 0) {
        set_txt(s->l_status, s->c_status, "No Notes");
        set_text_color(s->l_status, C_MUTED);
    } else {
        p = put(b, "Note ");
        p = putn(p, s->idx, 1);
        p = put(p, "/");
        p = putn(p, s->total, 1);
        if (s->pages > 1) {
            p = put(p, "  Pg ");
            p = putn(p, s->page, 1);
            p = put(p, "/");
            putn(p, s->pages, 1);
        }
        set_txt(s->l_status, s->c_status, b);
        set_text_color(s->l_status, C_GOOD);
    }

    set_long_txt(s->l_title, s->c_title, s->has_notice ? s->title : "Notes", TITLE_MAX);
    set_long_txt(
        s->l_body,
        s->c_body,
        s->has_notice ? s->body : "Enable Fit3 Toolkit notifications in Galaxy Wearable, then add a note on your phone or tap + New.",
        BODY_MAX
    );

    u8 can_nav = (u8)(linked && s->has_notice && s->total > 0);
    set_bg_color(s->b_prev, can_nav ? C_BTN : C_BTN_OFF);
    set_bg_color(s->b_next, can_nav ? C_BTN : C_BTN_OFF);
    set_bg_color(s->b_del, can_nav ? C_CARD : C_BTN_OFF);
    set_bg_color(s->b_pg_prev, (can_nav && s->pages > 1) ? C_BTN : C_BTN_OFF);
    set_bg_color(s->b_pg_next, (can_nav && s->pages > 1) ? C_BTN : C_BTN_OFF);
}

static void send_cmd(NotesState *s, const char *cmd) {
    if (!phone_linked() || !s->has_notice) {
        motor_once(4, 1);
        return;
    }
    u32 n = 0;
    while (cmd[n]) n++;
    send_reply(s->seq_id, cmd, n);
    motor_once(1, 1);
}

/* ---- On-watch QWERTY / T9 multi-tap keyboard overlay ---- */

static i32 kb_lh(const void *font) { return *(const i32 *)((const u8 *)font + 8); }

static void kb_show(NotesState *s) {
    int n = 0;
    for (int i = 0; i < s->kb_len; i++) s->kb_disp[n++] = s->kb_buf[i];
    s->kb_disp[n++] = '_';
    s->kb_disp[n] = 0;
    lv_label_set_text(s->kb_txt, s->kb_disp);
    lv_obj_update_layout(s->kb_txt);
    i32 *c = (i32 *)((u8 *)s->kb_txt + 0x14);
    i32 h = c[3] - c[1] + 1;
    lv_obj_set_pos(s->kb_txt, 0, h > KB_VIEW_H ? KB_VIEW_H - h : 0);
    char b[TXT_MAX], *p = putn(b, s->kb_len, 1);
    p = put(p, "/");
    putn(p, KB_MAX, 1);
    set_txt(s->kb_l_cnt, s->kb_t_cnt, b);
}

static int kb_insert(NotesState *s, char ch) {
    if (s->kb_len + 1 > KB_MAX) {
        motor_once(4, 1);
        return 0;
    }
    s->kb_buf[s->kb_len++] = ch;
    s->kb_buf[s->kb_len] = 0;
    return 1;
}

static void kb_erase(NotesState *s) {
    if (!s->kb_len) return;
    s->kb_len--;
    s->kb_buf[s->kb_len] = 0;
}

static void kb_autocap(NotesState *s) {
    if (!s->kb_len || (s->kb_len >= 2 && s->kb_buf[s->kb_len - 1] == ' ' &&
        (s->kb_buf[s->kb_len - 2] == '.' || s->kb_buf[s->kb_len - 2] == '!' || s->kb_buf[s->kb_len - 2] == '?'))) {
        s->kb_shift = 1;
    }
}

static char to_upper(char ch) {
    return (ch >= 'a' && ch <= 'z') ? (char)(ch - 32) : ch;
}

static void kb_close(NotesState *s) {
    if (!s->kb_root) return;
    lv_obj_del(s->kb_root);
    s->kb_root = 0;
    s->kb_over = 0;
    s->kb_pending = 0;
}

static void kb_click(lv_event_t *e);

static lv_obj_t *kb_key(NotesState *s, i32 x, i32 y, i32 w, i32 h, const char *label, u8 code, const char *seq, u16 color) {
    if (s->nkeys >= KB_KEYS) return 0;
    Key *K = &s->keys[s->nkeys++];
    K->code = code;
    int i = 0;
    if (seq) {
        while (seq[i] && i < 11) { K->s[i] = seq[i]; i++; }
    }
    K->s[i] = 0;
    K->o = mk_box(s->kb_pad, x, y, w, h, KB_RADIUS, color);
    mk_text(K->o, 0, (h - kb_lh(FT_SMALL)) / 2, w, FT_SMALL, C_WHITE, ALIGN_CENTER, label);
    lv_obj_add_event_cb(K->o, kb_click, 0, s);
    return K->o;
}

static void kb_row(NotesState *s, const char *row, i32 x_lo, i32 x_hi, i32 y, int up) {
    int cnt = 0;
    while (row[cnt]) cnt++;
    i32 x0 = x_lo + ((x_hi - x_lo) - ((cnt - 1) * 25 + 24)) / 2;
    for (int i = 0; i < cnt; i++) {
        char one[2] = { row[i], 0 };
        char lab[2] = { up ? to_upper(row[i]) : row[i], 0 };
        kb_key(s, x0 + i * 25, y, 24, 50, lab, K_CHAR, one, C_BTN_OFF);
    }
}

static void kb_build(NotesState *s) {
    static const char *const QWE[3] = { "qwertyuiop", "asdfghjkl", "zxcvbnm" };
    static const char *const SYM[3] = { "1234567890", "@#$%&-+()/", ".,*\"':;!?" };
    static const char *const T9[10] = { " 0", ".,?!'-1", "abc2", "def3", "ghi4", "jkl5", "mno6", "pqrs7", "tuv8", "wxyz9" };
    static const char *const T9_CAP[10] = { "_", ".,?!", "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz" };

    lv_obj_clean(s->kb_pad);
    fill8(s->keys, 0, sizeof s->keys);
    s->nkeys = 0;

    int up = s->kb_shift && s->kb_layer == 0;
    if (s->kb_mode == 0) {
        const char *const *rows = (s->kb_layer == 1) ? SYM : QWE;
        kb_row(s, rows[0], 3, 253, 0, up);
        kb_row(s, rows[1], 3, 253, 56, up);
        int sym = (s->kb_layer == 1);
        kb_row(s, rows[2], sym ? 3 : 41, 253, 112, sym ? 0 : up);
        if (!sym) kb_key(s, 3, 112, 36, 50, s->kb_shift ? "AB" : "ab", K_SHIFT, 0, s->kb_shift ? C_BTN : C_BTN_OFF);
        kb_key(s, 3, 168, 60, 50, sym ? "abc" : "123", sym ? K_ABC : K_SYM, 0, C_BTN_OFF);
        kb_key(s, 66, 168, 153, 50, " ", K_SPACE, 0, C_BTN_OFF);
        kb_key(s, 222, 168, 31, 50, "<", K_DEL, 0, C_BTN_OFF);
    } else {
        for (int d = 1; d <= 9; d++) {
            kb_key(s, 3 + ((d - 1) % 3) * 86, ((d - 1) / 3) * 56, 82, 50, T9_CAP[d], K_GROUP, T9[d], C_BTN_OFF);
        }
        kb_key(s, 3, 168, 82, 50, s->kb_shift ? "AB" : "ab", K_SHIFT, 0, s->kb_shift ? C_BTN : C_BTN_OFF);
        kb_key(s, 89, 168, 82, 50, "_", K_GROUP, T9[0], C_BTN_OFF);
        kb_key(s, 175, 168, 78, 50, "<", K_DEL, 0, C_BTN_OFF);
    }
}

static void kb_overlay_msg(NotesState *s, const char *msg) {
    if (s->kb_over) return;
    s->kb_over = mk_root(s->kb_root);
    mk_text(s->kb_over, 0, 170, SCREEN_W, FT_NAME, C_WHITE, ALIGN_CENTER, msg);
    s->over_t = lv_tick_get();
}

static void kb_send(NotesState *s) {
    if (!s->kb_len || s->kb_over) return;
    if (!phone_linked() || !s->has_notice) {
        motor_once(4, 1);
        s->kb_ok = 0;
        kb_overlay_msg(s, phone_linked() ? "Open Bridge" : "Disconnected");
        return;
    }
    char cmd[KB_MAX + 8];
    char *p = put(cmd, "NEW|");
    for (int i = 0; i < s->kb_len; i++) *p++ = s->kb_buf[i];
    *p = 0;
    send_reply(s->seq_id, cmd, (u32)(p - cmd));
    motor_once(1, 1);
    s->kb_ok = 1;
    kb_overlay_msg(s, "Sent");
}

static void kb_click(lv_event_t *e) {
    NotesState *s = (NotesState *)lv_event_get_user_data(e);
    lv_obj_t *t = lv_event_get_target(e);
    if (lv_event_get_code(e) != EV_CLICKED || s->kb_over) return;
    int i = 0;
    while (i < s->nkeys && s->keys[i].o != t) i++;
    if (i == s->nkeys) return;
    Key *K = &s->keys[i];
    int was = s->kb_shift;
    motor_once(1, 1);
    switch (K->code) {
    case K_CHAR: {
        char ch = (s->kb_shift && s->kb_layer == 0) ? to_upper(K->s[0]) : K->s[0];
        kb_insert(s, ch);
        s->kb_pending = 0;
        if (s->kb_layer == 0) s->kb_shift = 0;
        kb_autocap(s);
        break;
    }
    case K_SPACE:
        kb_insert(s, ' ');
        s->kb_pending = 0;
        kb_autocap(s);
        break;
    case K_SHIFT:
        s->kb_shift = !s->kb_shift;
        break;
    case K_SYM:
        s->kb_layer = 1;
        was = -1;
        break;
    case K_ABC:
        s->kb_layer = 0;
        was = -1;
        break;
    case K_DEL:
        kb_erase(s);
        s->kb_pending = 0;
        kb_autocap(s);
        break;
    case K_GROUP: {
        u32 now = lv_tick_get();
        const char *g = K->s;
        int n = 0;
        while (g[n]) n++;
        int again = s->kb_pending && s->tap_key == i && (now - s->tap_t) < 900u;
        if (again) {
            kb_erase(s);
            s->tap_i = (u8)((s->tap_i + 1) % n);
        } else {
            s->tap_i = 0;
            s->kb_tap_up = s->kb_shift;
        }
        char ch = s->kb_tap_up ? to_upper(g[s->tap_i]) : g[s->tap_i];
        if (kb_insert(s, ch)) {
            s->kb_pending = 1;
            s->tap_key = i;
            s->tap_t = now;
        }
        if (!again) s->kb_shift = 0;
        break;
    }
    }
    if (was != s->kb_shift || was == -1) kb_build(s);
    kb_show(s);
}

static void kb_head(lv_event_t *e) {
    NotesState *s = (NotesState *)lv_event_get_user_data(e);
    lv_obj_t *t = lv_event_get_target(e);
    if (lv_event_get_code(e) != EV_CLICKED || s->kb_over) return;
    motor_once(1, 1);
    if (t == s->kb_b_mode) {
        s->kb_mode = !s->kb_mode;
        s->kb_layer = 0;
        s->kb_pending = 0;
        u8 f[4] = { s->kb_mode, 0, 0, 0 };
        blob_save(KB_SAVE, f, 4);
        lv_label_set_text(s->kb_l_mode, s->kb_mode ? "T9" : "QWE");
        kb_autocap(s);
        kb_build(s);
        kb_show(s);
    } else if (t == s->kb_b_cancel) {
        kb_close(s);
    } else if (t == s->kb_b_send) {
        kb_send(s);
    }
}

static void kb_gesture(lv_event_t *e) {
    NotesState *s = (NotesState *)lv_event_get_user_data(e);
    if (lv_event_get_code(e) == EV_GESTURE && lv_indev_get_gesture_dir(lv_indev_get_act()) == 2) {
        kb_close(s);
        ui_gesture_consume();
    }
}

static void kb_open(NotesState *s) {
    if (s->kb_root) return;
    u8 f[4] = { 0, 0, 0, 0 };
    if (blob_load(KB_SAVE, f, 4) && f[0] < 2) s->kb_mode = f[0];
    s->kb_layer = 0;
    s->kb_len = 0;
    s->kb_buf[0] = 0;
    s->kb_pending = 0;
    s->kb_over = 0;
    s->kb_ok = 0;
    s->kb_t_cnt[0] = 0;

    s->kb_root = mk_root(s->root);
    s->kb_b_mode = mk_box(s->kb_root, 3, 4, 76, 40, KB_RADIUS + 4, C_BTN_OFF);
    s->kb_l_mode = mk_text(s->kb_b_mode, 0, (40 - kb_lh(FT_SMALL)) / 2, 76, FT_SMALL, C_WHITE, ALIGN_CENTER, s->kb_mode ? "T9" : "QWE");
    lv_obj_add_event_cb(s->kb_b_mode, kb_head, 0, s);

    s->kb_b_cancel = mk_box(s->kb_root, 88, 4, 76, 40, KB_RADIUS + 4, C_CARD);
    mk_text(s->kb_b_cancel, 0, (40 - kb_lh(FT_SMALL)) / 2, 76, FT_SMALL, C_WHITE, ALIGN_CENTER, "Cancel");
    lv_obj_add_event_cb(s->kb_b_cancel, kb_head, 0, s);

    s->kb_b_send = mk_box(s->kb_root, 176, 4, 77, 40, KB_RADIUS + 4, C_BTN);
    mk_text(s->kb_b_send, 0, (40 - kb_lh(FT_SMALL)) / 2, 77, FT_SMALL, C_WHITE, ALIGN_CENTER, "Send");
    lv_obj_add_event_cb(s->kb_b_send, kb_head, 0, s);

    s->kb_field = mk_box(s->kb_root, 3, 50, 250, 100, KB_RADIUS + 4, C_CARD);
    s->kb_view = mk_box(s->kb_field, 8, 6, 234, KB_VIEW_H, 0, C_CARD);
    s->kb_txt = mk_text(s->kb_view, 0, 0, 234, FT_SMALL, C_WHITE, ALIGN_LEFT, "_");
    s->kb_l_cnt = mk_text(s->kb_field, 142, 100 - 4 - kb_lh(FT_SMALL), 100, FT_SMALL, C_MUTED, 3, "0/100");
    s->kb_pad = mk_box(s->kb_root, 0, 156, SCREEN_W, 224, 0, C_BLACK);
    set_bg_opa(s->kb_pad, 0);

    kb_autocap(s);
    kb_build(s);
    kb_show(s);
    lv_obj_add_event_cb(s->kb_root, kb_gesture, 0, s);
}

static void on_btn(lv_event_t *e) {
    NotesState *s = (NotesState *)lv_event_get_user_data(e);
    lv_obj_t *t = lv_event_get_target(e);
    if (lv_event_get_code(e) != EV_CLICKED) return;
    if (t == s->b_new) {
        motor_once(1, 1);
        kb_open(s);
    } else if (t == s->b_prev) {
        send_cmd(s, "N-");
    } else if (t == s->b_next) {
        send_cmd(s, "N+");
    } else if (t == s->b_pg_prev) {
        send_cmd(s, "P-");
    } else if (t == s->b_pg_next) {
        send_cmd(s, "P+");
    } else if (t == s->b_del) {
        if (s->total > 0) send_cmd(s, "DEL");
        else motor_once(4, 1);
    }
}

static void on_tick(lv_timer_t *t) {
    NotesState *s = (NotesState *)timer_user_data(t);
    if (s->kb_root) {
        u32 now = lv_tick_get();
        if (s->kb_pending && (now - s->tap_t) > 900u) {
            s->kb_pending = 0;
            int was = s->kb_shift;
            kb_autocap(s);
            if (was != s->kb_shift) kb_build(s);
        }
        if (s->kb_over && (now - s->over_t) > (s->kb_ok ? 700u : 1500u)) {
            if (s->kb_ok) kb_close(s);
            else {
                lv_obj_del(s->kb_over);
                s->kb_over = 0;
            }
        }
    }
    poll_notices(s);
    render(s);
}

static lv_obj_t *mk_nav_btn(lv_obj_t *root, i32 x, i32 y, i32 w, i32 h, const char *txt, u16 color, void (*cb)(lv_event_t *), void *ud) {
    lv_obj_t *b = mk_box(root, x, y, w, h, 10, color);
    mk_text(b, 0, (h - 24) / 2, w, FT_SMALL, C_WHITE, ALIGN_CENTER, txt);
    lv_obj_add_event_cb(b, cb, 0, ud);
    return b;
}

static void *notes_create(lv_obj_t *root) {
    NotesState *s = (NotesState *)app_malloc(sizeof(NotesState));
    if (!s) return 0;
    fill8(s, 0, sizeof(NotesState));
    s->root = root;

    s->badge = mk_box(root, 8, 6, 240, 28, 14, C_CARD);
    s->l_status = mk_text(s->badge, 0, 2, 240, FT_SMALL, C_MUTED, ALIGN_CENTER, "");

    s->l_title = mk_text(root, 10, 40, 236, FT_BTN, C_WHITE, ALIGN_LEFT, "");
    lv_label_set_long_mode(s->l_title, LV_LABEL_LONG_SCROLL_CIRCULAR);

    s->body_card = mk_box(root, 8, 74, 240, 192, 12, C_CARD);
    lv_obj_add_flag(s->body_card, FL_SCROLLABLE);
    lv_obj_set_scrollbar_mode(s->body_card, 0);
    s->l_body = mk_text(s->body_card, 10, 8, 220, FT_SMALL, C_WHITE, ALIGN_LEFT, "");

    s->b_prev = mk_nav_btn(root, 8, 274, 58, 44, "<", C_BTN_OFF, on_btn, s);
    s->b_new = mk_nav_btn(root, 72, 274, 112, 44, "+ New", C_BTN, on_btn, s);
    s->b_next = mk_nav_btn(root, 190, 274, 58, 44, ">", C_BTN_OFF, on_btn, s);

    s->b_pg_prev = mk_nav_btn(root, 8, 324, 76, 40, "< Pg", C_BTN_OFF, on_btn, s);
    s->b_del = mk_nav_btn(root, 90, 324, 76, 40, "Del", C_BTN_OFF, on_btn, s);
    s->b_pg_next = mk_nav_btn(root, 172, 324, 76, 40, "Pg >", C_BTN_OFF, on_btn, s);

    poll_notices(s);
    render(s);
    s->timer = lv_timer_create(on_tick, 200, s);
    return s;
}

static int notes_back(void *st) {
    NotesState *s = (NotesState *)st;
    if (s->kb_root) {
        kb_close(s);
        return 1;
    }
    return 0;
}

static void notes_destroy(void *st) {
    NotesState *s = (NotesState *)st;
    if (s->timer) lv_timer_del(s->timer);
    s->timer = 0;
    s->kb_root = 0;
    app_free(s);
}

APP_EXPORT(notes, "Notes", 0, notes_create, notes_back, notes_destroy)
