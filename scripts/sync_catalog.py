#!/usr/bin/env python3
"""Daily catalog crawler & optional Google Sheet sync pusher for TruyenAudio.

Uses Python 3 standard library only (zero external pip dependencies).
Never prints secret values (--sheet-url / --sync-token) to stdout or stderr.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime as dt
import html
import json
import os
import re
import sys
import time
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
from html.parser import HTMLParser
from typing import Any

MOBILE_UA = (
    "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
)
DESKTOP_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)

TRUYEN_ORG_GENRES: list[tuple[str, str]] = [
    ("truyen-ma", "Truyện ma"),
    ("ngon-tinh", "Ngôn tình"),
    ("truyen-doi-thuc", "Đời thực"),
    ("kiem-hiep", "Kiếm hiệp"),
    ("tien-hiep", "Tiên hiệp"),
    ("lich-su", "Lịch sử"),
    ("trinh-tham", "Trinh thám"),
    ("van-hoc", "Văn học"),
]

TRUYEN_SBS_GENRES: list[tuple[str, str]] = [
    ("/danh-sach/truyen-moi", "Mới cập nhật"),
    ("/danh-sach/truyen-hot", "Truyện Hot"),
    ("/the-loai/tat-ca", "Tất cả"),
    ("/the-loai/audio-dai", "Audio dài"),
    ("/the-loai/audio-ngan", "Audio ngắn"),
    ("/the-loai/ngon-tinh", "Ngôn tình"),
    ("/the-loai/truyen-ma", "Truyện ma"),
    ("/the-loai/drama-audio", "Drama Audio"),
]

YOUTUBE_AUDIO_GENRES: list[tuple[str, str, str]] = [
    ("tiên hiệp", "Tiên Hiệp", "truyện audio tiên hiệp full"),
    ("ngôn tình", "Ngôn Tình", "truyện audio ngôn tình full"),
    ("xuyên không", "Xuyên Không", "truyện audio xuyên không full"),
    ("kiếm hiệp", "Kiếm Hiệp", "truyện audio kiếm hiệp full"),
    ("đô thị", "Đô Thị", "truyện audio đô thị full"),
    ("huyền huyễn", "Huyền Huyễn", "truyện audio huyền huyễn full"),
    ("trinh thám", "Trinh Thám", "truyện audio trinh thám full"),
    ("thao-lac", "Kênh Thảo Lác", "Thảo Lác truyện audio"),
]

SHORT_DRAMA_CATEGORIES: list[tuple[str, str, str]] = [
    ("tong-tai", "Tổng Tài", "phim ngắn tổng tài thuyết minh full"),
    ("ngon-tinh", "Ngôn Tình", "phim ngắn ngôn tình ngọt sủng thuyết minh full"),
    ("co-trang", "Cổ Trang", "phim ngắn cổ trang trung quốc thuyết minh full"),
    ("xuyen-khong", "Xuyên Không", "phim ngắn xuyên không thuyết minh full"),
    ("trung-sinh", "Trùng Sinh", "phim ngắn trùng sinh báo thù thuyết minh full"),
    ("nguoc-tam", "Ngược Tâm", "phim ngắn ngược tâm thuyết minh full"),
    ("bao-thu", "Báo Thù", "phim ngắn báo thù vả mặt thuyết minh full"),
    ("chien-than", "Chiến Thần", "phim ngắn chiến thần đô thị thuyết minh full"),
    ("hoc-duong", "Học Đường", "phim ngắn học đường thanh xuân thuyết minh full"),
    ("gia-dinh", "Gia Đình", "phim ngắn gia đình cảm động thuyết minh full"),
    ("hai-huoc", "Hài Hước", "phim ngắn hài hước vui nhộn full"),
    ("hanh-dong", "Hành Động", "phim ngắn hành động võ thuật thuyết minh full"),
    ("tien-hiep", "Tiên Hiệp", "phim ngắn tiên hiệp huyền huyễn thuyết minh full"),
    ("kinh-di", "Kinh Dị", "phim ngắn kinh dị trinh thám thuyết minh full"),
    ("phim-viet", "Phim Việt", "phim ngắn việt nam hay nhất full"),
    ("han-thai", "Hàn - Thái", "phim ngắn hàn quốc thái lan vietsub thuyết minh"),
    ("hoat-hinh", "Hoạt Hình 3D", "hoạt hình 3d trung quốc thuyết minh full"),
    ("silkendrama", "SilkenDrama", "silkendrama phim ngắn vietsub"),
]

INFERRED_GENRES: list[tuple[str, str, list[str]]] = [
    ("ngon-tinh", "Ngôn Tình", ["ngon tinh", "tong tai", "vo yeu", "tinh yeu", "nu than", "chong", "cuoi", "hon nhan", "ngot sung", "ban gai", "tham thuong"]),
    ("tien-hiep", "Tiên Hiệp", ["tien hiep", "tu tien", "linh khi", "tien ton", "phi thang", "tong mon", "dao lu", "kiem tien", "tiem ma", "ma ton"]),
    ("xuyen-khong", "Xuyên Không", ["xuyen khong", "xuyen sach", "xuyen vao", "xuyen thanh", "ve qua khu"]),
    ("co-dai", "Cổ Đại", ["co dai", "co trang", "hoang hau", "vuong gia", "thai tu", "cung dau", "phu quan", "tuong quan", "trieu dinh"]),
    ("do-thi", "Đô Thị", ["do thi", "hien dai", "dai gia", "chu tich", "ty phu", "than hao", "sinh vien", "cong ty", "showbiz"]),
    ("huyen-huyen", "Huyền Huyễn", ["huyen huyen", "di gioi", "vu tru", "than ma", "long toc", "yeu thu", "linh hon", "cao vo"]),
    ("he-thong", "Hệ Thống", ["he thong", "diem danh", "thuc tinh", "kich hoat", "sieu cap"]),
    ("trung-sinh", "Trùng Sinh", ["trung sinh", "trong sinh", "song lai", "quay tro ve", "bao thu", "va mat"]),
    ("trinh-tham", "Trinh Thám", ["trinh tham", "pha an", "vu an", "sat nhan", "bi an", "mat tham", "hinh su"]),
    ("truyen-ma", "Truyện Ma", ["truyen ma", "linh di", "kinh di", "am hon", "ngoi mo", "ma quai", "quy", "tam linh", "huyen bi", "mo ma"]),
]

RE_WS = re.compile(r"\s+")
RE_COMBINING = re.compile(r"[\u0300-\u036f]+")
RE_CHAPTER_COUNT = re.compile(r"(\d+\s*Chương)", re.IGNORECASE)
RE_FULL = re.compile(r"\bFULL\b", re.IGNORECASE)
RE_PAGE_NUM = re.compile(r"page=(\d+)")


def log(msg: str) -> None:
    print(msg, flush=True)


def clean_text(raw: str) -> str:
    return RE_WS.sub(" ", html.unescape(raw or "")).strip()


def strip_tags(raw_html: str) -> str:
    return clean_text(re.sub(r"<[^>]+>", " ", raw_html or ""))


def norm_vn(text: str) -> str:
    nfd = unicodedata.normalize("NFD", (text or "").lower())
    no_marks = RE_COMBINING.sub("", nfd).replace("đ", "d")
    cleaned = re.sub(r"[^a-z0-9\s]", " ", no_marks)
    return RE_WS.sub(" ", cleaned).strip()


def infer_genres(title: str, extra: str = "") -> list[str]:
    hay = norm_vn(f"{title} {extra}")
    if not hay:
        return []
    hits: list[str] = []
    for slug, _name, keywords in INFERRED_GENRES:
        if any(kw in hay for kw in keywords):
            hits.append(slug)
    return hits


def fetch_url(url: str, timeout: int = 25, retries: int = 2, headers: dict[str, str] | None = None) -> str:
    hdrs = {
        "User-Agent": MOBILE_UA,
        "Accept-Language": "vi-VN,vi;q=0.9,en-US;q=0.7",
    }
    if headers:
        hdrs.update(headers)
    last_err: Exception | None = None
    for attempt in range(retries):
        try:
            req = urllib.request.Request(url, headers=hdrs)
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return resp.read().decode("utf-8", "ignore")
        except Exception as exc:
            last_err = exc
            if attempt + 1 < retries:
                time.sleep(0.8 * (attempt + 1))
    raise last_err or RuntimeError(f"Failed to fetch {url}")


def abs_url(base: str, href: str) -> str:
    href = html.unescape((href or "").strip())
    if not href:
        return ""
    return urllib.parse.urljoin(base, href)


def strip_query_frag(url: str) -> str:
    return url.split("?", 1)[0].split("#", 1)[0].strip()


def build_genres_summary(
    stories: list[dict[str, Any]],
    genre_names: dict[str, str],
) -> list[dict[str, Any]]:
    counts: dict[str, int] = {}
    for s in stories:
        seen_for_story = set()
        for slug in s.get("gs", []):
            slug = (slug or "").strip()
            if not slug or slug in seen_for_story:
                continue
            seen_for_story.add(slug)
            counts[slug] = counts.get(slug, 0) + 1

    items = [
        {"slug": slug, "name": genre_names.get(slug, slug), "count": cnt}
        for slug, cnt in counts.items()
        if cnt > 0
    ]
    items.sort(key=lambda x: (-x["count"], x["name"].lower()))
    return [{"slug": "", "name": "Tất cả", "count": len(stories)}] + items


def make_source_block(
    stories: list[dict[str, Any]],
    genre_names: dict[str, str],
) -> dict[str, Any]:
    return {
        "total": len(stories),
        "genres": build_genres_summary(stories, genre_names),
        "stories": stories,
    }


def extract_assigned_json_array(page_html: str, var_name: str) -> str | None:
    marker_idx = page_html.find(var_name)
    if marker_idx < 0:
        return None
    start = page_html.find("[", marker_idx)
    if start < 0:
        return None
    depth = 0
    in_str = False
    esc = False
    for i in range(start, len(page_html)):
        ch = page_html[i]
        if in_str:
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == '"':
                in_str = False
        else:
            if ch == '"':
                in_str = True
            elif ch == "[":
                depth += 1
            elif ch == "]":
                depth -= 1
                if depth == 0:
                    return page_html[start : i + 1]
    return None


# ---------------------------------------------------------------------------
# 1. truyenreviewhay.com
# ---------------------------------------------------------------------------

def _parse_truyenreviewhay_cards(page_html: str, base_url: str) -> list[dict[str, Any]]:
    stories: list[dict[str, Any]] = []
    seen: set[str] = set()
    anchor_re = re.compile(
        r'<a\s+[^>]*href="([^"]*/stories/[^"]+)"[^>]*>(.*?)</a>',
        re.IGNORECASE | re.DOTALL,
    )
    img_re = re.compile(r"<img\s+([^>]+)>", re.IGNORECASE | re.DOTALL)
    src_re = re.compile(r'\b(?:src|data-src)="([^"]+)"', re.IGNORECASE)
    alt_re = re.compile(r'\balt="([^"]*)"', re.IGNORECASE)
    heading_re = re.compile(r"<h[234][^>]*>(.*?)</h[234]>", re.IGNORECASE | re.DOTALL)
    genre_span_re = re.compile(r'<span[^>]*text-blue-400[^>]*>(.*?)</span>', re.IGNORECASE | re.DOTALL)

    for m in anchor_re.finditer(page_html):
        raw_href, inner = m.group(1), m.group(2)
        href = strip_query_frag(abs_url(base_url, raw_href))
        if "/stories/" not in href or "/chapters/" in href or href in seen:
            continue
        img_m = img_re.search(inner)
        if not img_m:
            continue
        seen.add(href)

        img_attrs = img_m.group(1)
        src_m = src_re.search(img_attrs)
        alt_m = alt_re.search(img_attrs)
        cover_url = abs_url(base_url, src_m.group(1)) if src_m else ""

        h_m = heading_re.search(inner)
        title = strip_tags(h_m.group(1)) if h_m else ""
        if not title and alt_m:
            title = clean_text(alt_m.group(1))
        if not title:
            continue

        plain = strip_tags(inner)
        is_full = 1 if RE_FULL.search(plain) else 0
        ch_m = RE_CHAPTER_COUNT.search(plain)
        ch_text = clean_text(ch_m.group(1)) if ch_m else ""
        g_m = genre_span_re.search(inner)
        genre_label = strip_tags(g_m.group(1)) if g_m else ""

        stories.append({
            "u": href,
            "t": title,
            "c": cover_url,
            "f": is_full,
            "ch": ch_text,
            "g": genre_label,
            "gs": [],
        })
    return stories


def crawl_truyenreviewhay() -> dict[str, Any]:
    base_url = "https://www.truyenreviewhay.com"
    p1_url = f"{base_url}/stories"
    p1_html = fetch_url(p1_url, timeout=25, retries=3)

    genre_names: dict[str, str] = {}
    sel_m = re.search(r'<select[^>]*name="genre"[^>]*>(.*?)</select>', p1_html, re.IGNORECASE | re.DOTALL)
    if sel_m:
        for val, label in re.findall(r'<option[^>]*value="([^"]*)"[^>]*>([^<]+)</option>', sel_m.group(1)):
            slug = clean_text(val)
            name = clean_text(label)
            if slug and name:
                genre_names[slug] = name

    max_page = max((int(x) for x in RE_PAGE_NUM.findall(p1_html)), default=1)
    max_page = min(max_page, 60)

    story_map: dict[str, dict[str, Any]] = {}
    order: list[str] = []

    def add_story(item: dict[str, Any], genre_slug: str = "") -> None:
        u = item["u"]
        if u not in story_map:
            story_map[u] = item
            order.append(u)
        else:
            existing = story_map[u]
            if not existing["c"] and item["c"]:
                existing["c"] = item["c"]
            if not existing["ch"] and item["ch"]:
                existing["ch"] = item["ch"]
            if not existing["g"] and item["g"]:
                existing["g"] = item["g"]
            if item["f"] and not existing["f"]:
                existing["f"] = 1
        if genre_slug and genre_slug not in story_map[u]["gs"]:
            story_map[u]["gs"].append(genre_slug)

    for s in _parse_truyenreviewhay_cards(p1_html, base_url):
        add_story(s)

    def fetch_main_page(p: int) -> tuple[int, list[dict[str, Any]]]:
        try:
            h = fetch_url(f"{base_url}/stories?page={p}", timeout=20, retries=2)
            return p, _parse_truyenreviewhay_cards(h, base_url)
        except Exception:
            return p, []

    if max_page > 1:
        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as ex:
            results = list(ex.map(fetch_main_page, range(2, max_page + 1)))
        results.sort(key=lambda x: x[0])
        for _p, items in results:
            for item in items:
                add_story(item)

    def fetch_genre_all(slug: str) -> tuple[str, list[dict[str, Any]]]:
        collected: list[dict[str, Any]] = []
        try:
            first_html = fetch_url(f"{base_url}/stories?genre={urllib.parse.quote(slug)}&page=1", timeout=20, retries=2)
            collected.extend(_parse_truyenreviewhay_cards(first_html, base_url))
            g_max = max((int(x) for x in RE_PAGE_NUM.findall(first_html)), default=1)
            g_max = min(g_max, 20)
            for p in range(2, g_max + 1):
                try:
                    h = fetch_url(f"{base_url}/stories?genre={urllib.parse.quote(slug)}&page={p}", timeout=20, retries=2)
                    page_items = _parse_truyenreviewhay_cards(h, base_url)
                    if not page_items:
                        break
                    collected.extend(page_items)
                except Exception:
                    break
        except Exception:
            pass
        return slug, collected

    if genre_names:
        with concurrent.futures.ThreadPoolExecutor(max_workers=5) as ex:
            g_results = list(ex.map(fetch_genre_all, list(genre_names.keys())))
        for slug, items in g_results:
            for item in items:
                add_story(item, genre_slug=slug)

    stories = []
    for u in order:
        item = story_map[u]
        if not item["g"] and item["gs"]:
            item["g"] = " • ".join(genre_names.get(gs, gs) for gs in item["gs"][:2])
        elif item["g"] and not item["gs"]:
            item["gs"] = infer_genres(item["t"], item["g"])
            for gs in item["gs"]:
                if gs not in genre_names:
                    for s_slug, s_name, _ in INFERRED_GENRES:
                        if s_slug == gs:
                            genre_names[gs] = s_name
                            break
        stories.append(item)

    log(f"[OK] truyenreviewhay: {len(stories)} stories, {len(genre_names)} genres")
    return make_source_block(stories, genre_names)


# ---------------------------------------------------------------------------
# 2. echop.site
# ---------------------------------------------------------------------------

def crawl_echop() -> dict[str, Any]:
    page_html = fetch_url("https://echop.site/kho-truyen/", timeout=25, retries=2)
    genre_names = {slug: name for slug, name, _ in INFERRED_GENRES}

    stories: list[dict[str, Any]] = []
    primary = extract_assigned_json_array(page_html, "ECHOP_STORIES")
    if primary:
        arr = json.loads(primary)
        for o in arr[:500]:
            if not isinstance(o, dict):
                continue
            url = str(o.get("u") or "").strip()
            title = clean_text(str(o.get("t") or ""))
            if not url or not title:
                continue
            cover = str(o.get("m") or "").strip()
            ep_count = int(o.get("e") or 1)
            ch_text = f"{ep_count} Tập" if ep_count > 1 else "1 Tập (Full)"
            code = clean_text(str(o.get("c") or ""))
            listens = clean_text(str(o.get("l") or ""))
            g_label = " • ".join(x for x in (code, listens) if x)
            stories.append({
                "u": url,
                "t": title,
                "c": cover,
                "f": 1,
                "ch": ch_text,
                "g": g_label,
                "gs": infer_genres(title),
            })
    if not stories:
        fallback = extract_assigned_json_array(page_html, "ECHOP_SEARCH_STORIES")
        if fallback:
            arr = json.loads(fallback)
            for o in arr[:500]:
                if not isinstance(o, dict):
                    continue
                url = str(o.get("link") or "").strip()
                title = clean_text(str(o.get("title") or ""))
                if not url or not title:
                    continue
                cover = str(o.get("image") or "").strip()
                stories.append({
                    "u": url,
                    "t": title,
                    "c": cover,
                    "f": 1,
                    "ch": "1 Tập (Full)",
                    "g": "",
                    "gs": infer_genres(title),
                })

    if not stories:
        raise RuntimeError("No ECHOP_STORIES found")
    log(f"[OK] echop: {len(stories)} stories")
    return make_source_block(stories, genre_names)


# ---------------------------------------------------------------------------
# 3. truyenaudio.org
# ---------------------------------------------------------------------------

def _parse_truyenaudio_org_cards(page_html: str, base_url: str, default_genre_name: str) -> list[dict[str, Any]]:
    stories: list[dict[str, Any]] = []
    seen: set[str] = set()
    article_re = re.compile(r'<article[^>]*class="[^"]*\bcard\b[^"]*"[^>]*>(.*?)</article>', re.IGNORECASE | re.DOTALL)
    cover_a_re = re.compile(r'<a[^>]*class="[^"]*cover[^"]*"[^>]*href="([^"]+)"', re.IGNORECASE)
    any_a_re = re.compile(r'<a[^>]*href="([^"]+)"', re.IGNORECASE)
    img_re = re.compile(r"<img\s+([^>]+)>", re.IGNORECASE | re.DOTALL)
    src_re = re.compile(r'\b(?:src|data-src)="([^"]+)"', re.IGNORECASE)
    alt_re = re.compile(r'\balt="([^"]*)"', re.IGNORECASE)
    h_re = re.compile(r"<h[234][^>]*>(.*?)</h[234]>", re.IGNORECASE | re.DOTALL)
    len_re = re.compile(r'<p[^>]*class="[^"]*\blen\b[^"]*"[^>]*>(.*?)</p>', re.IGNORECASE | re.DOTALL)

    for m in article_re.finditer(page_html):
        block = m.group(1)
        a_m = cover_a_re.search(block) or any_a_re.search(block)
        if not a_m:
            continue
        href = strip_query_frag(abs_url(base_url, a_m.group(1)))
        if not href.startswith(base_url) or href in seen:
            continue
        seen.add(href)

        img_m = img_re.search(block)
        cover_url = ""
        alt_title = ""
        if img_m:
            attrs = img_m.group(1)
            sm = src_re.search(attrs)
            am = alt_re.search(attrs)
            if sm:
                cover_url = abs_url(base_url, sm.group(1))
            if am:
                alt_title = clean_text(am.group(1)).removeprefix("Bìa truyện ").strip()

        hm = h_re.search(block)
        title = strip_tags(hm.group(1)) if hm else alt_title
        if not title or len(title) < 2:
            continue

        lm = len_re.search(block)
        ch_text = strip_tags(lm.group(1)) if lm else ""

        stories.append({
            "u": href,
            "t": title,
            "c": cover_url,
            "f": 1,
            "ch": ch_text,
            "g": default_genre_name,
            "gs": [],
        })
    return stories


def crawl_truyenaudio_org() -> dict[str, Any]:
    base_url = "https://truyenaudio.org"
    genre_names = {slug: name for slug, name in TRUYEN_ORG_GENRES}

    tasks: list[tuple[str, int]] = [("all", p) for p in range(1, 6)]
    for slug, _name in TRUYEN_ORG_GENRES:
        for p in range(1, 5):
            tasks.append((slug, p))

    def fetch_task(arg: tuple[str, int]) -> tuple[str, int, list[dict[str, Any]]]:
        slug, page = arg
        url = f"{base_url}/{slug}/?page={page}"
        g_name = "" if slug == "all" else genre_names.get(slug, "")
        try:
            h = fetch_url(url, timeout=20, retries=2, headers={"Referer": f"{base_url}/"})
            return slug, page, _parse_truyenaudio_org_cards(h, base_url, g_name)
        except Exception:
            return slug, page, []

    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as ex:
        results = list(ex.map(fetch_task, tasks))

    # Keep 'all' pages first in page order, then interleave all genres by page so none get starved by the cap
    results.sort(key=lambda r: (0 if r[0] == "all" else 1, r[1], r[0]))

    story_map: dict[str, dict[str, Any]] = {}
    order: list[str] = []
    cap = 600

    for slug, _page, items in results:
        for item in items:
            u = item["u"]
            if u not in story_map:
                if len(order) >= cap:
                    continue
                story_map[u] = item
                order.append(u)
            else:
                ex_item = story_map[u]
                if not ex_item["c"] and item["c"]:
                    ex_item["c"] = item["c"]
                if not ex_item["ch"] and item["ch"]:
                    ex_item["ch"] = item["ch"]
                if not ex_item["g"] and item["g"]:
                    ex_item["g"] = item["g"]
            if slug != "all" and slug not in story_map[u]["gs"]:
                story_map[u]["gs"].append(slug)

    stories = []
    for u in order:
        it = story_map[u]
        if not it["g"] and it["gs"]:
            it["g"] = genre_names.get(it["gs"][0], "")
        stories.append(it)

    log(f"[OK] truyenaudio_org: {len(stories)} stories")
    return make_source_block(stories, genre_names)


# ---------------------------------------------------------------------------
# 4. truyenaudio.sbs
# ---------------------------------------------------------------------------

def _parse_truyenaudio_sbs_cards(page_html: str, base_url: str, genre_name: str) -> list[dict[str, Any]]:
    stories: list[dict[str, Any]] = []
    seen: set[str] = set()
    anchor_re = re.compile(r'<a[^>]*href="(/truyen/[^"?#]+)"[^>]*>(.*?)</a>', re.IGNORECASE | re.DOTALL)
    img_re = re.compile(r"<img\s+([^>]+)>", re.IGNORECASE | re.DOTALL)
    src_re = re.compile(r'\bsrc="([^"]+)"', re.IGNORECASE)
    alt_re = re.compile(r'\balt="([^"]*)"', re.IGNORECASE)
    h_re = re.compile(r"<h[234][^>]*>(.*?)</h[234]>", re.IGNORECASE | re.DOTALL)

    for m in anchor_re.finditer(page_html):
        rel, inner = m.group(1), m.group(2)
        href = strip_query_frag(abs_url(base_url, rel))
        if href in seen:
            continue

        img_m = img_re.search(inner)
        cover_url = ""
        alt_title = ""
        if img_m:
            attrs = img_m.group(1)
            sm = src_re.search(attrs)
            am = alt_re.search(attrs)
            if sm:
                cover_url = abs_url(base_url, sm.group(1))
            if am:
                alt_title = clean_text(am.group(1))

        hm = h_re.search(inner)
        title = strip_tags(hm.group(1)) if hm else (alt_title or strip_tags(inner))
        if not title or len(title) < 2:
            continue

        seen.add(href)
        stories.append({
            "u": href,
            "t": title,
            "c": cover_url,
            "f": 1,
            "ch": "",
            "g": genre_name,
            "gs": [],
        })
    return stories


def crawl_truyenaudio_sbs() -> dict[str, Any]:
    base_url = "https://truyenaudio.sbs"
    genre_names = {slug: name for slug, name in TRUYEN_SBS_GENRES if slug != "/the-loai/tat-ca"}

    def fetch_path(pair: tuple[str, str]) -> tuple[str, str, list[dict[str, Any]]]:
        slug, name = pair
        try:
            h = fetch_url(f"{base_url}{slug}", timeout=20, retries=2, headers={"Referer": f"{base_url}/"})
            return slug, name, _parse_truyenaudio_sbs_cards(h, base_url, "" if slug == "/the-loai/tat-ca" else name)
        except Exception:
            return slug, name, []

    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        results = list(ex.map(fetch_path, TRUYEN_SBS_GENRES))

    story_map: dict[str, dict[str, Any]] = {}
    order: list[str] = []
    for slug, name, items in results:
        for item in items:
            u = item["u"]
            if u not in story_map:
                story_map[u] = item
                order.append(u)
            else:
                ex_item = story_map[u]
                if not ex_item["c"] and item["c"]:
                    ex_item["c"] = item["c"]
                if not ex_item["g"] and item["g"]:
                    ex_item["g"] = item["g"]
            if slug != "/the-loai/tat-ca" and slug not in story_map[u]["gs"]:
                story_map[u]["gs"].append(slug)

    stories = [story_map[u] for u in order]
    log(f"[OK] truyenaudio_sbs: {len(stories)} stories")
    return make_source_block(stories, genre_names)


# ---------------------------------------------------------------------------
# 5. audiostory.store
# ---------------------------------------------------------------------------

def crawl_audio_story() -> dict[str, Any]:
    base_url = "https://audiostory.store"
    genre_names = {slug: name for slug, name, _ in INFERRED_GENRES}
    stories: list[dict[str, Any]] = []
    seen: set[str] = set()

    for page in range(1, 6):
        url = f"{base_url}/wp-json/wp/v2/audio?per_page=100&page={page}&_embed=wp:featuredmedia"
        try:
            body = fetch_url(url, timeout=20, retries=2, headers={"Accept": "application/json"})
        except urllib.error.HTTPError as e:
            if e.code == 400:
                break
            raise
        arr = json.loads(body)
        if not isinstance(arr, list) or not arr:
            break
        for o in arr:
            if not isinstance(o, dict):
                continue
            link = str(o.get("link") or "").strip()
            raw_title = (o.get("title") or {}).get("rendered", "") if isinstance(o.get("title"), dict) else ""
            title = strip_tags(str(raw_title))
            if not link or not title or link in seen:
                continue
            seen.add(link)
            cover_url = ""
            embedded = o.get("_embedded")
            if isinstance(embedded, dict):
                media_list = embedded.get("wp:featuredmedia")
                if isinstance(media_list, list) and media_list and isinstance(media_list[0], dict):
                    cover_url = str(media_list[0].get("source_url") or "").strip()
            stories.append({
                "u": link,
                "t": title,
                "c": cover_url,
                "f": 1,
                "ch": "",
                "g": "AudioStory",
                "gs": infer_genres(title),
            })
        if len(arr) < 100:
            break

    log(f"[OK] audio_story: {len(stories)} stories")
    return make_source_block(stories, genre_names)


# ---------------------------------------------------------------------------
# 6 & 7. YouTube Audio & Phim ngắn (InnerTube API — zero dependencies)
# ---------------------------------------------------------------------------

def _parse_duration_text(dur_text: str) -> int:
    if not dur_text:
        return 0
    parts = [p for p in dur_text.strip().split(":") if p.isdigit()]
    if not parts:
        return 0
    nums = [int(p) for p in parts]
    if len(nums) == 3:
        return nums[0] * 3600 + nums[1] * 60 + nums[2]
    if len(nums) == 2:
        return nums[0] * 60 + nums[1]
    return nums[0]


def _format_duration_short(sec: int) -> str:
    if sec <= 0:
        return "Audio"
    hours = sec // 3600
    mins = (sec % 3600) // 60
    if hours > 0 and mins > 0:
        return f"{hours}g {mins}p"
    if hours > 0:
        return f"{hours}g"
    if mins > 0:
        return f"{mins}p"
    return f"{sec}s"


def _runs_text(obj: Any) -> str:
    if not isinstance(obj, dict):
        return ""
    if "simpleText" in obj and isinstance(obj["simpleText"], str):
        return clean_text(obj["simpleText"])
    runs = obj.get("runs")
    if isinstance(runs, list):
        return clean_text("".join(str(r.get("text") or "") for r in runs if isinstance(r, dict)))
    return ""


def innertube_search(query: str, min_duration_sec: int, label_prefix: str, max_items: int = 22) -> list[dict[str, Any]]:
    payload = json.dumps({
        "context": {
            "client": {
                "clientName": "WEB",
                "clientVersion": "2.20250101.00.00",
                "hl": "vi",
                "gl": "VN",
            }
        },
        "query": query,
    }).encode("utf-8")

    req = urllib.request.Request(
        "https://www.youtube.com/youtubei/v1/search?prettyPrint=false",
        data=payload,
        headers={
            "Content-Type": "application/json",
            "User-Agent": DESKTOP_UA,
            "Accept-Language": "vi-VN,vi;q=0.9",
        },
    )
    with urllib.request.urlopen(req, timeout=20) as resp:
        data = json.loads(resp.read().decode("utf-8", "ignore"))

    items: list[dict[str, Any]] = []
    seen: set[str] = set()

    def walk(node: Any) -> None:
        if len(items) >= max_items:
            return
        if isinstance(node, dict):
            if "videoRenderer" in node and isinstance(node["videoRenderer"], dict):
                vr = node["videoRenderer"]
                vid = str(vr.get("videoId") or "").strip()
                if not vid or len(vid) != 11:
                    return
                # Skip live streams
                badges = json.dumps(vr.get("badges", [])).upper()
                if "LIVE" in badges and "LIVE_NOW" in badges:
                    return
                dur_text = _runs_text(vr.get("lengthText"))
                dur_sec = _parse_duration_text(dur_text)
                if dur_sec < min_duration_sec:
                    return
                title = _runs_text(vr.get("title"))
                if not title:
                    return
                url = f"https://www.youtube.com/watch?v={vid}"
                if url in seen:
                    return
                seen.add(url)
                uploader = _runs_text(vr.get("ownerText")) or _runs_text(vr.get("shortBylineText"))
                g_label = f"{label_prefix} • {uploader}".rstrip(" •") if uploader else label_prefix
                items.append({
                    "u": url,
                    "t": title,
                    "c": f"https://i.ytimg.com/vi/{vid}/hqdefault.jpg",
                    "f": 1,
                    "ch": _format_duration_short(dur_sec),
                    "g": g_label,
                    "gs": [],
                })
                return
            if "playlistRenderer" in node and isinstance(node["playlistRenderer"], dict):
                pr = node["playlistRenderer"]
                pid = str(pr.get("playlistId") or "").strip()
                if not pid:
                    return
                title = _runs_text(pr.get("title"))
                if not title:
                    return
                url = f"https://www.youtube.com/playlist?list={pid}"
                if url in seen:
                    return
                seen.add(url)
                vid_cnt = str(pr.get("videoCount") or "").strip()
                ch_text = f"{vid_cnt} Tập" if vid_cnt.isdigit() and int(vid_cnt) > 0 else "Danh sách phát"
                uploader = _runs_text(pr.get("shortBylineText"))
                g_label = f"{label_prefix} • {uploader}".rstrip(" •") if uploader else label_prefix
                thumbs = pr.get("thumbnails") or []
                cover = ""
                if isinstance(thumbs, list) and thumbs and isinstance(thumbs[0], dict):
                    t_list = thumbs[0].get("thumbnails") or []
                    if isinstance(t_list, list) and t_list:
                        cover = str(t_list[-1].get("url") or "").strip()
                items.append({
                    "u": url,
                    "t": title,
                    "c": cover,
                    "f": 1,
                    "ch": ch_text,
                    "g": g_label,
                    "gs": [],
                })
                return
            for val in node.values():
                walk(val)
        elif isinstance(node, list):
            for val in node:
                walk(val)

    walk(data)
    return items


def crawl_youtube_audio() -> dict[str, Any]:
    genre_names = {slug: name for slug, name, _ in YOUTUBE_AUDIO_GENRES}
    queries: list[tuple[str, str]] = [("", "truyện audio full hay")]
    queries.extend((slug, q) for slug, _name, q in YOUTUBE_AUDIO_GENRES)

    def run_q(arg: tuple[str, str]) -> tuple[str, list[dict[str, Any]]]:
        slug, q = arg
        try:
            return slug, innertube_search(q, min_duration_sec=60, label_prefix="YouTube", max_items=24)
        except Exception as exc:
            log(f"[WARN] youtube query failed ({slug or 'all'}): {exc}")
            return slug, []

    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        results = list(ex.map(run_q, queries))

    story_map: dict[str, dict[str, Any]] = {}
    order: list[str] = []
    cap = 320

    for slug, items in results:
        for item in items:
            u = item["u"]
            if u not in story_map:
                if len(order) >= cap:
                    continue
                story_map[u] = item
                order.append(u)
            if slug and slug not in story_map[u]["gs"]:
                story_map[u]["gs"].append(slug)

    stories = [story_map[u] for u in order]
    log(f"[OK] youtube: {len(stories)} stories")
    return make_source_block(stories, genre_names)


def crawl_short_drama() -> dict[str, Any]:
    genre_names = {slug: name for slug, name, _ in SHORT_DRAMA_CATEGORIES}
    queries: list[tuple[str, str, str]] = [("", "Phim ngắn", "phim ngắn trung quốc thuyết minh full")]
    queries.extend((slug, f"Phim ngắn • {name}", q) for slug, name, q in SHORT_DRAMA_CATEGORIES)

    def run_q(arg: tuple[str, str, str]) -> tuple[str, list[dict[str, Any]]]:
        slug, label, q = arg
        try:
            return slug, innertube_search(q, min_duration_sec=30, label_prefix=label, max_items=22)
        except Exception as exc:
            log(f"[WARN] short_drama query failed ({slug or 'all'}): {exc}")
            return slug, []

    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        results = list(ex.map(run_q, queries))

    story_map: dict[str, dict[str, Any]] = {}
    order: list[str] = []
    cap = 450

    for slug, items in results:
        for item in items:
            u = item["u"]
            if u not in story_map:
                if len(order) >= cap:
                    continue
                story_map[u] = item
                order.append(u)
            if slug and slug not in story_map[u]["gs"]:
                story_map[u]["gs"].append(slug)

    stories = [story_map[u] for u in order]
    log(f"[OK] short_drama: {len(stories)} items")
    return make_source_block(stories, genre_names)


# ---------------------------------------------------------------------------
# Google Sheet sync pusher (never prints URL or token!)
# ---------------------------------------------------------------------------

def post_sheet_json(url: str, payload: dict[str, Any], timeout: int = 60, retries: int = 2) -> dict[str, Any]:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    last_err: Exception | None = None
    for attempt in range(retries + 1):
        try:
            req = urllib.request.Request(
                url,
                data=data,
                headers={
                    "Content-Type": "application/json; charset=utf-8",
                    "User-Agent": "TruyenAudioCatalogSync/1.0",
                },
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                raw = resp.read().decode("utf-8", "ignore")
                return json.loads(raw) if raw.strip() else {}
        except Exception as exc:
            last_err = exc
            if attempt < retries:
                time.sleep(1.5 * (attempt + 1))
    raise last_err or RuntimeError("Sheet POST failed")


def push_to_google_sheet(sheet_url: str, sync_token: str, snapshot: dict[str, Any]) -> None:
    if not sheet_url:
        log("[INFO] No sheet URL provided; skipping Google Sheet upload.")
        return

    sync_id = f"sync-{int(time.time())}"
    source_counts = {k: len(v.get("stories", [])) for k, v in snapshot["sources"].items()}
    begin_payload = {
        "action": "sync_begin",
        "syncId": sync_id,
        "updatedAt": snapshot["updatedAt"],
        "updatedAtDisplay": snapshot["updatedAtDisplay"],
        "totalStories": snapshot["totalStories"],
        "token": sync_token,
    }
    try:
        resp = post_sheet_json(sheet_url, begin_payload)
    except Exception as exc:
        log(f"[WARN] Google Sheet sync_begin failed ({type(exc).__name__}); skipping Sheet upload.")
        return

    if not resp.get("syncAccepted"):
        log("Google Sheet Apps Script does not have sync_catalog enabled yet; skipped Sheet upload.")
        return

    chunk_size = 250
    total_sent = 0
    for src_key, src_block in snapshot["sources"].items():
        stories = src_block.get("stories", [])
        genres = src_block.get("genres", [])
        if not stories:
            continue
        for i in range(0, len(stories), chunk_size):
            chunk = stories[i : i + chunk_size]
            payload: dict[str, Any] = {
                "action": "sync_chunk",
                "syncId": sync_id,
                "source": src_key,
                "items": chunk,
                "token": sync_token,
            }
            if i == 0:
                payload["genres"] = genres
            c_resp = post_sheet_json(sheet_url, payload)
            if not c_resp.get("ok"):
                log(f"[WARN] Google Sheet sync_chunk failed for {src_key} offset {i}.")
                return
            total_sent += len(chunk)

    commit_resp = post_sheet_json(sheet_url, {
        "action": "sync_commit",
        "syncId": sync_id,
        "updatedAt": snapshot["updatedAt"],
        "updatedAtDisplay": snapshot["updatedAtDisplay"],
        "totalStories": snapshot["totalStories"],
        "sourceCounts": source_counts,
        "token": sync_token,
    })
    if commit_resp.get("ok"):
        log(f"[OK] Google Sheet updated atomically ({total_sent} rows across {len(source_counts)} sources).")
    else:
        log("[WARN] Google Sheet sync_commit did not return ok=true.")


def load_previous_sources(path: str) -> dict[str, Any]:
    if not path or not os.path.isfile(path):
        return {}
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        sources = data.get("sources")
        return sources if isinstance(sources, dict) else {}
    except Exception:
        return {}


def main() -> int:
    parser = argparse.ArgumentParser(description="Sync TruyenAudio catalog across 7 sources.")
    parser.add_argument("--output", required=True, help="Output path for catalog_index.json")
    parser.add_argument("--meta-output", default="", help="Optional output path for catalog_meta.json")
    parser.add_argument("--previous", default="", help="Optional previous catalog_index.json for fallback")
    parser.add_argument("--sheet-url", default="", help="Optional Google Apps Script Web App URL")
    parser.add_argument("--sync-token", default="", help="Optional shared token for Sheet sync")
    args = parser.parse_args()

    prev_sources = load_previous_sources(args.previous)
    crawlers = {
        "truyenreviewhay": crawl_truyenreviewhay,
        "echop": crawl_echop,
        "truyenaudio_org": crawl_truyenaudio_org,
        "truyenaudio_sbs": crawl_truyenaudio_sbs,
        "audio_story": crawl_audio_story,
        "youtube": crawl_youtube_audio,
        "short_drama": crawl_short_drama,
    }

    sources_out: dict[str, Any] = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=7) as ex:
        future_map = {ex.submit(fn): key for key, fn in crawlers.items()}
        for fut in concurrent.futures.as_completed(future_map):
            key = future_map[fut]
            try:
                block = fut.result()
                if block.get("stories"):
                    sources_out[key] = block
                elif key in prev_sources and prev_sources[key].get("stories"):
                    log(f"[WARN] {key} returned 0 items; keeping previous snapshot.")
                    sources_out[key] = prev_sources[key]
                else:
                    sources_out[key] = block
            except Exception as exc:
                log(f"[ERR] {key}: {exc}")
                if key in prev_sources and prev_sources[key].get("stories"):
                    log(f"[INFO] Preserving previous snapshot for {key} ({len(prev_sources[key]['stories'])} items).")
                    sources_out[key] = prev_sources[key]
                else:
                    sources_out[key] = {"total": 0, "genres": [], "stories": []}

    # Deterministic key ordering
    ordered_keys = [
        "truyenreviewhay",
        "echop",
        "truyenaudio_org",
        "truyenaudio_sbs",
        "audio_story",
        "youtube",
        "short_drama",
    ]
    sources_ordered = {k: sources_out.get(k, {"total": 0, "genres": [], "stories": []}) for k in ordered_keys}
    total_stories = sum(len(v.get("stories", [])) for v in sources_ordered.values())
    source_counts = {k: len(v.get("stories", [])) for k, v in sources_ordered.items()}

    now_utc = dt.datetime.now(dt.timezone.utc)
    now_vn = now_utc + dt.timedelta(hours=7)
    updated_at_iso = now_utc.strftime("%Y-%m-%dT%H:%M:%SZ")
    updated_at_display = now_vn.strftime("%H:%M %d/%m/%Y")

    snapshot = {
        "ok": total_stories > 0,
        "schemaVersion": 1,
        "updatedAt": updated_at_iso,
        "updatedAtDisplay": updated_at_display,
        "totalStories": total_stories,
        "sources": sources_ordered,
    }

    os.makedirs(os.path.dirname(os.path.abspath(args.output)), exist_ok=True)
    with open(args.output, "w", encoding="utf-8") as f:
        json.dump(snapshot, f, ensure_ascii=False, separators=(",", ":"))

    size_kb = os.path.getsize(args.output) / 1024.0
    log(f"[DONE] Wrote {args.output}: {total_stories} total stories, {size_kb:.1f} KB, counts={source_counts}")

    if args.meta_output:
        meta = {
            "ok": snapshot["ok"],
            "schemaVersion": 1,
            "updatedAt": updated_at_iso,
            "updatedAtDisplay": updated_at_display,
            "totalStories": total_stories,
            "sourceCounts": source_counts,
        }
        os.makedirs(os.path.dirname(os.path.abspath(args.meta_output)), exist_ok=True)
        with open(args.meta_output, "w", encoding="utf-8") as f:
            json.dump(meta, f, ensure_ascii=False, indent=2)

    if args.sheet_url.strip():
        push_to_google_sheet(args.sheet_url.strip(), args.sync_token.strip(), snapshot)

    return 0 if total_stories > 0 else 1


if __name__ == "__main__":
    sys.exit(main())
