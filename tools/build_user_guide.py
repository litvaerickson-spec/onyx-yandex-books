#!/usr/bin/env python3
"""Генератор офлайн-руководства пользователя в форматах EPUB (для ридеров и APK) и PDF (для GitHub).

Читает `docs/guides/user_guide.md`, `VERSION` и `docs/app_icon.png`, после чего собирает:
  1. `docs/guides/YandexBooksLite_UserGuide_v<VERSION>.epub` + копию `app/src/main/assets/user_guide.epub`
  2. `docs/guides/YandexBooksLite_UserGuide_v<VERSION>.pdf` (через локальный headless Chromium)
"""

from __future__ import annotations

import glob
import html
import os
import re
import shutil
import subprocess
import tempfile
import uuid
import zipfile
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple


PROJECT_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GUIDE_MD_PATH = os.path.join(PROJECT_DIR, "docs", "guides", "user_guide.md")
VERSION_FILE = os.path.join(PROJECT_DIR, "VERSION")
ICON_PATH = os.path.join(PROJECT_DIR, "docs", "app_icon.png")
ASSETS_EPUB_PATH = os.path.join(PROJECT_DIR, "app", "src", "main", "assets", "user_guide.epub")
ASSETS_LEGACY_PDF_PATH = os.path.join(PROJECT_DIR, "app", "src", "main", "assets", "user_guide.pdf")


def read_version() -> str:
    if os.path.exists(VERSION_FILE):
        with open(VERSION_FILE, "r", encoding="utf-8") as f:
            v = f.read().strip()
            if v:
                return v
    return "2.0.8"


def slugify_heading(text: str) -> str:
    clean = re.sub(r"[`*_~]", "", text)
    clean = re.sub(r"[^\w\s-]", "", clean, flags=re.UNICODE).strip().lower()
    clean = re.sub(r"[\s_]+", "-", clean)
    clean = re.sub(r"-{2,}", "-", clean).strip("-")
    return clean or "sec"


def strip_leading_emoji(text: str) -> str:
    # Убираем декоративные emoji в начале заголовков для чистоты E-Ink шрифтов без цветных глифов
    return re.sub(r"^[\U0001F300-\U0001FAFF\u2600-\u27BF\uFE0F\s]+", "", text).strip()


def clean_toc_label(text: str) -> str:
    return re.sub(r"`([^`]+)`", r"\1", strip_leading_emoji(text)).strip()


def strip_all_emojis(text: str) -> str:
    # Убираем декоративные пиктограммы для чистоты E-Ink шрифтов (Android 4.4 не имеет цветного Emoji-шрифта)
    return re.sub(r"[\U0001F300-\U0001FAFF\u2600-\u27BF\uFE0F]+", "", text)


def format_inline_html(text: str, anchor_map: Dict[str, Tuple[str, str]], for_epub: bool) -> str:
    if for_epub:
        text = strip_all_emojis(text)
    # Защищаем inline code
    code_tokens: List[str] = []

    def repl_code(m: re.Match) -> str:
        inner = html.escape(m.group(1), quote=False)
        code_tokens.append(f"<code>{inner}</code>")
        return f"\x00CODE{len(code_tokens) - 1}\x00"

    s = re.sub(r"`([^`]+)`", repl_code, text)

    # Ссылки [label](href)
    link_tokens: List[str] = []

    def repl_link(m: re.Match) -> str:
        label_raw = m.group(1)
        href = m.group(2).strip()
        label_html = format_inline_simple(label_raw)
        if href.startswith("#"):
            target_id = href[1:]
            if for_epub and target_id in anchor_map:
                fname, real_id = anchor_map[target_id]
                href = f"{fname}#{real_id}"
            elif not for_epub and target_id in anchor_map:
                _, real_id = anchor_map[target_id]
                href = f"#{real_id}"
        elif for_epub and not href.startswith(("http://", "https://", "mailto:")):
            # Локальные относительные ссылки GitHub переводим в прямые ссылки на репозиторий
            href = "https://github.com/litvaerickson-spec/onyx-yandex-books/blob/main/docs/guides/" + href.lstrip("./")
        link_tokens.append(f'<a href="{html.escape(href, quote=True)}">{label_html}</a>')
        return f"\x00LINK{len(link_tokens) - 1}\x00"

    s = re.sub(r"\[([^\]]+)\]\(([^)]+)\)", repl_link, s)

    s = format_inline_simple(s)

    for idx, tok in enumerate(link_tokens):
        # Восстанавливаем code внутри ссылок
        for cidx, ctok in enumerate(code_tokens):
            tok = tok.replace(f"\x00CODE{cidx}\x00", ctok)
        s = s.replace(f"\x00LINK{idx}\x00", tok)
    for idx, tok in enumerate(code_tokens):
        s = s.replace(f"\x00CODE{idx}\x00", tok)

    return s


def format_inline_simple(text: str) -> str:
    esc = html.escape(text, quote=False)
    esc = re.sub(r"\*\*\*([^*]+)\*\*\*", r"<strong><em>\1</em></strong>", esc)
    esc = re.sub(r"\*\*([^*]+)\*\*", r"<strong>\1</strong>", esc)
    esc = re.sub(r"(?<!\*)\*([^*]+)\*(?!\*)", r"<em>\1</em>", esc)
    return esc


@dataclass
class SectionItem:
    id: str
    title: str
    level: int


@dataclass
class ChapterDoc:
    filename: str
    title: str
    raw_lines: List[str] = field(default_factory=list)
    subheadings: List[SectionItem] = field(default_factory=list)


def split_markdown_chapters(md_text: str) -> Tuple[str, List[ChapterDoc]]:
    lines = md_text.splitlines()
    doc_title = "Яндекс Книги Lite — Руководство пользователя"
    chapters: List[ChapterDoc] = []

    current = ChapterDoc(filename="ch00.xhtml", title="Введение и навигация")
    chapters.append(current)

    ch_idx = 0
    for line in lines:
        if line.startswith("# ") and not chapters[0].raw_lines and len(chapters) == 1:
            doc_title = strip_leading_emoji(line[2:].strip())
            continue
        if line.startswith("## "):
            raw_heading = line[3:].strip()
            clean_heading = strip_leading_emoji(raw_heading)
            # Первая секция ## Карта экранов и навигации остаётся в главе 0 если текущая пустая,
            # остальные разделы становятся самостоятельными главами EPUB
            if ch_idx == 0 and "карта" in clean_heading.lower():
                current.title = clean_heading
                current.raw_lines.append(line)
            else:
                ch_idx += 1
                current = ChapterDoc(
                    filename=f"ch{ch_idx:02d}.xhtml",
                    title=clean_heading,
                    raw_lines=[line],
                )
                chapters.append(current)
        else:
            current.raw_lines.append(line)

    return doc_title, [c for c in chapters if c.raw_lines]


def collect_anchor_map(chapters: List[ChapterDoc]) -> Dict[str, Tuple[str, str]]:
    anchor_map: Dict[str, Tuple[str, str]] = {}
    for ch in chapters:
        for line in ch.raw_lines:
            m = re.match(r"^(#{2,4})\s+(.+)$", line)
            if m:
                level = len(m.group(1))
                raw = m.group(2).strip()
                clean = strip_leading_emoji(raw)
                slug = slugify_heading(clean)
                anchor_map[slug] = (ch.filename, slug)
                # Вариант слагов GitHub (сохраняет двойные дефисы)
                gh_slug = re.sub(r"[^\w\s-]", "", raw.lower(), flags=re.UNICODE).strip().replace(" ", "-")
                anchor_map[gh_slug] = (ch.filename, slug)
                if level == 3:
                    ch.subheadings.append(SectionItem(id=slug, title=clean, level=level))
    return anchor_map


def parse_table_rows(table_lines: List[str]) -> Tuple[List[str], List[List[str]]]:
    def split_row(row: str) -> List[str]:
        parts = [c.strip() for c in row.strip().strip("|").split("|")]
        return parts

    headers = split_row(table_lines[0])
    rows: List[List[str]] = []
    for ln in table_lines[1:]:
        cells = split_row(ln)
        if all(re.match(r"^:?-{2,}:?$", c.replace(" ", "")) for c in cells if c):
            continue
        rows.append(cells)
    return headers, rows


def render_code_block_epub(lang: str, code_lines: List[str], anchor_map: Dict[str, Tuple[str, str]]) -> str:
    joined = "\n".join(code_lines)
    if lang == "mermaid":
        items = [
            ("1. Вход в аккаунт", "Встроенный браузер на самом ридере, QR-код через смартфон, локальный Wi-Fi, файл с ключом или ручной ввод."),
            ("2. Главный экран библиотеки", "4 верхние вкладки: «Читаю», «Мои книги», «Каталог» и «Поиск»; кнопка «Меню» и выбор программы чтения (Lite / NeoReader / AlReader / Выбор)."),
            ("3. Раздел «Мои книги» и окна меню", "10 разделов библиотеки, окно «О книге», «Статистика чтения», «Внешний вид и интерфейс ПО», «Скачать полку», «Архив версий и откат ПО», «О программе / Сообщить об ошибке» и встроенное руководство."),
            ("4. Чтение книги", "Страница книги, центральное меню управления, «Содержание» (оглавление, закладки, цитаты), «Прогресс», «Формат» и сетка касаний 3×3."),
        ]
        out = ['<p class="block-label"><strong>Схема переходов между экранами:</strong></p>', "<ul>"]
        for title, desc in items:
            out.append(f"<li><strong>{html.escape(title)}</strong> — {html.escape(desc)}</li>")
        out.append("</ul>")
        return "\n".join(out)

    if "Вход в Яндекс Книги" in joined:
        return (
            '<p class="block-label"><strong>Как устроен экран входа (сверху вниз):</strong></p>'
            "<ul>"
            "<li><strong>Верхняя кнопка:</strong> <code>1. Войти на этом устройстве (Яндекс ID)</code>.</li>"
            "<li><strong>Центр экрана:</strong> QR-код, адрес для локального Wi-Fi (<code>http://&lt;IP&gt;:8888</code>) и ссылка для входа со смартфона.</li>"
            "<li><strong>Нижний ряд кнопок:</strong> <code>Из файла</code> · <code>Ввести токен</code> · <code>Повтор</code>.</li>"
            "</ul>"
        )
    if "Мои книги" in joined and "Каталог" in joined and "Поиск" in joined:
        return (
            '<p class="block-label"><strong>Как устроен главный экран (сверху вниз):</strong></p>'
            "<ul>"
            "<li><strong>Верхняя строка:</strong> название <code>Яндекс Книги Lite</code>, выбор программы чтения (<code>Lite</code>), кнопка <code>Обновить</code> (появляется при выходе новой версии) и <code>Меню</code>.</li>"
            "<li><strong>4 вкладки:</strong> <code>Читаю</code> · <code>Мои книги</code> · <code>Каталог</code> · <code>Поиск</code>.</li>"
            "<li><strong>Список книг:</strong> обложка, название, автор, шкала прогресса и кнопки <code>Читать</code> / <code>О книге</code>.</li>"
            "<li><strong>Нижняя строка:</strong> счётчик и версия слева, кнопки <code>&lt; Стр</code> и <code>Стр &gt;</code> справа.</li>"
            "</ul>"
        )
    if "Название читаемой книги" in joined:
        return (
            '<p class="block-label"><strong>Как устроены панели при чтении (нажмите в центр страницы):</strong></p>'
            "<ul>"
            "<li><strong>Верхняя строка:</strong> возврат в библиотеку <code>&lt;</code>, название книги, <code>Сброс</code> (очистка экрана) и <code>X</code> (скрыть меню).</li>"
            "<li><strong>Навигация внизу:</strong> текущая глава с кнопками <code>&lt;&lt;</code> / <code>&gt;&gt;</code>, ползунок страниц с кнопками <code>&lt;</code> / <code>&gt;</code> и счётчиком.</li>"
            "<li><strong>Нижние вкладки:</strong> <code>Содержание</code> · <code>Прогресс</code> · <code>Формат</code>.</li>"
            "</ul>"
        )
    if "71_01_onyx" in joined or "README.md" in joined:
        return ""
    return "<pre>" + html.escape(joined) + "</pre>"


def render_code_block_pdf(lang: str, code_lines: List[str]) -> str:
    joined = "\n".join(code_lines)
    if lang == "mermaid":
        ver = read_version()
        return (
            '<div class="diagram-card">'
            f'<div class="diagram-title">Схема экранов и навигации v{html.escape(ver)}</div>'
            '<div class="flow-grid">'
            '<div class="flow-node"><strong>1. Вход в аккаунт</strong><span>На самом ридере, по QR-коду, Wi-Fi или из файла</span></div>'
            '<div class="flow-arrow">→</div>'
            '<div class="flow-node"><strong>2. Библиотека</strong><span>4 вкладки, 10 разделов «Мои книги» и 9 пунктов «Меню»</span></div>'
            '<div class="flow-arrow">→</div>'
            '<div class="flow-node"><strong>3. Чтение книги</strong><span>Содержание, Прогресс, Формат (3 подвкладки) и сетка 3×3</span></div>'
            "</div>"
            '<div class="flow-sub">Из «Меню» также открываются: «Скачать полку», «Синхронизация», «Статистика чтения», «Внешний вид и интерфейс ПО», «Обновление ПО», «Архив версий и откат ПО» и «О программе / Сообщить об ошибке» (встроенное руководство).</div>'
            "</div>"
        )
    return f'<pre class="screen-box">{html.escape(joined)}</pre>'


def markdown_lines_to_html(lines: List[str], anchor_map: Dict[str, Tuple[str, str]], for_epub: bool) -> str:
    out: List[str] = []
    i = 0
    n = len(lines)

    while i < n:
        line = lines[i]
        stripped = line.strip()

        if not stripped:
            i += 1
            continue

        if stripped == "---":
            if not for_epub:
                out.append("<hr/>")
            i += 1
            continue

        # Заголовки ##, ###, ####
        hm = re.match(r"^(#{1,4})\s+(.+)$", stripped)
        if hm:
            lvl = len(hm.group(1))
            raw_txt = hm.group(2).strip()
            clean_txt = strip_leading_emoji(raw_txt) if for_epub else raw_txt
            slug = slugify_heading(strip_leading_emoji(raw_txt))
            if for_epub and lvl == 2:
                # Главный заголовок главы в EPUB делаем <h1>
                out.append(f'<h1 id="{html.escape(slug, quote=True)}">{format_inline_html(clean_txt, anchor_map, for_epub)}</h1>')
            else:
                out.append(f'<h{lvl} id="{html.escape(slug, quote=True)}">{format_inline_html(clean_txt, anchor_map, for_epub)}</h{lvl}>')
            i += 1
            continue

        # Кодовые блоки / диаграммы ```
        if stripped.startswith("```"):
            lang = stripped[3:].strip().lower()
            i += 1
            code_lines: List[str] = []
            while i < n and not lines[i].strip().startswith("```"):
                code_lines.append(lines[i])
                i += 1
            i += 1  # пропустить закрывающий ```
            block_html = render_code_block_epub(lang, code_lines, anchor_map) if for_epub else render_code_block_pdf(lang, code_lines)
            if block_html:
                out.append(block_html)
            continue

        # Блочные цитаты и GitHub callouts (> ...)
        if stripped.startswith(">"):
            q_lines: List[str] = []
            while i < n and lines[i].strip().startswith(">"):
                q_lines.append(re.sub(r"^>\s?", "", lines[i].strip()))
                i += 1
            callout_kind = "note"
            if q_lines and re.match(r"^\[!(TIP|NOTE|WARNING|IMPORTANT)\]$", q_lines[0], re.I):
                callout_kind = q_lines[0][2:-1].lower()
                q_lines = q_lines[1:]
            inner_html = markdown_lines_to_html(q_lines, anchor_map, for_epub)
            if for_epub:
                out.append(f"<blockquote>{inner_html}</blockquote>")
            else:
                out.append(f'<div class="callout callout-{callout_kind}">{inner_html}</div>')
            continue

        # Таблицы Markdown (| ... |)
        if stripped.startswith("|") and i + 1 < n and lines[i + 1].strip().startswith("|"):
            t_lines: List[str] = []
            while i < n and lines[i].strip().startswith("|"):
                t_lines.append(lines[i])
                i += 1
            headers, rows = parse_table_rows(t_lines)
            if for_epub:
                # В EPUB каждую строку таблицы выводим структурированным абзацем-карточкой,
                # чтобы на узком 6" E-Ink экране ничего не ломалось и не сжималось
                for row in rows:
                    if not row:
                        continue
                    c0 = format_inline_html(row[0], anchor_map, True)
                    rest_parts: List[str] = []
                    for col_idx in range(1, len(row)):
                        cell_val = row[col_idx].strip()
                        if not cell_val or cell_val == "—":
                            continue
                        cell_html = format_inline_html(cell_val, anchor_map, True)
                        hdr = headers[col_idx] if col_idx < len(headers) else ""
                        if len(row) >= 3 and hdr and hdr not in ("Действие", "Что делает", "Назначение", "Описание"):
                            rest_parts.append(f"<em>{html.escape(hdr)}:</em> {cell_html}")
                        else:
                            rest_parts.append(cell_html)
                    joined_rest = ". ".join(rest_parts) if rest_parts else ""
                    if joined_rest:
                        out.append(f'<p class="card-row"><strong>{c0}</strong> — {joined_rest}</p>')
                    else:
                        out.append(f'<p class="card-row"><strong>{c0}</strong></p>')
            else:
                tbl = ['<table><thead><tr>']
                for h in headers:
                    tbl.append(f"<th>{format_inline_html(h, anchor_map, False)}</th>")
                tbl.append("</tr></thead><tbody>")
                for row in rows:
                    tbl.append("<tr>")
                    for cell in row:
                        tbl.append(f"<td>{format_inline_html(cell, anchor_map, False)}</td>")
                    tbl.append("</tr>")
                tbl.append("</tbody></table>")
                out.append("".join(tbl))
            continue

        # Списки (маркированные и нумерованные, включая вложенные отступы)
        if re.match(r"^\s*(?:[-*]|\d+\.)\s+", line):
            list_html, new_i = parse_list_block(lines, i, anchor_map, for_epub)
            out.append(list_html)
            i = new_i
            continue

        # Обычный абзац (может занимать несколько смежных строк)
        p_lines: List[str] = [stripped]
        i += 1
        while i < n:
            nxt = lines[i].strip()
            if (
                not nxt
                or nxt == "---"
                or nxt.startswith("#")
                or nxt.startswith("```")
                or nxt.startswith(">")
                or nxt.startswith("|")
                or re.match(r"^\s*(?:[-*]|\d+\.)\s+", lines[i])
            ):
                break
            p_lines.append(nxt)
            i += 1
        out.append(f"<p>{format_inline_html(' '.join(p_lines), anchor_map, for_epub)}</p>")

    return "\n".join(out)


def parse_list_block(lines: List[str], start: int, anchor_map: Dict[str, Tuple[str, str]], for_epub: bool) -> Tuple[str, int]:
    first = lines[start]
    is_ol = bool(re.match(r"^\s*\d+\.\s+", first))
    tag = "ol" if is_ol else "ul"
    base_indent = len(first) - len(first.lstrip(" "))
    out = [f"<{tag}>"]
    i = start
    n = len(lines)

    while i < n:
        raw = lines[i]
        if not raw.strip():
            break
        indent = len(raw) - len(raw.lstrip(" "))
        m_item = re.match(r"^\s*(?:[-*]|\d+\.)\s+(.+)$", raw)
        if not m_item:
            break
        item_is_ol = bool(re.match(r"^\s*\d+\.\s+", raw))
        if indent == base_indent and item_is_ol != is_ol:
            break
        if indent < base_indent:
            break

        item_text = m_item.group(1).strip()
        i += 1
        # Вложенный список с большим отступом
        nested_html = ""
        if i < n and re.match(r"^\s*(?:[-*]|\d+\.)\s+", lines[i]):
            nxt_indent = len(lines[i]) - len(lines[i].lstrip(" "))
            if nxt_indent > base_indent:
                nested_html, i = parse_list_block(lines, i, anchor_map, for_epub)
        out.append(f"<li>{format_inline_html(item_text, anchor_map, for_epub)}{nested_html}</li>")

    out.append(f"</{tag}>")
    return "\n".join(out), i


EPUB_CSS = """\
@page { margin: 0.6em; }
body {
  font-family: serif;
  line-height: 1.45;
  color: #000000;
  margin: 0;
  padding: 0;
}
h1 {
  font-size: 1.35em;
  font-weight: bold;
  text-align: center;
  margin: 0.6em 0 0.8em 0;
}
h2, h3, h4 {
  font-weight: bold;
  text-align: left;
  margin: 1.0em 0 0.45em 0;
}
h3 { font-size: 1.12em; }
h4 { font-size: 1.04em; }
p {
  margin: 0.35em 0;
  text-align: left;
}
p.card-row {
  margin: 0.45em 0;
  text-indent: 0;
}
p.block-label {
  margin: 0.7em 0 0.3em 0;
  text-indent: 0;
}
ul, ol {
  margin: 0.3em 0 0.6em 1.2em;
  padding: 0;
}
li {
  margin: 0.25em 0;
}
blockquote {
  margin: 0.6em 0 0.6em 0.6em;
  padding-left: 0.6em;
  border-left: 2px solid #000000;
  font-style: normal;
}
.cover-wrap {
  text-align: center;
  margin-top: 1.5em;
}
.cover-sub {
  text-align: center;
  font-style: italic;
  margin-top: 0.6em;
}
"""


def build_epub(version: str, doc_title: str, chapters: List[ChapterDoc], anchor_map: Dict[str, Tuple[str, str]], out_epub: str) -> None:
    book_uuid = str(uuid.uuid5(uuid.NAMESPACE_URL, f"https://github.com/litvaerickson-spec/onyx-yandex-books/guide/{version}"))
    os.makedirs(os.path.dirname(out_epub), exist_ok=True)

    cover_bytes: Optional[bytes] = None
    if os.path.exists(ICON_PATH):
        with open(ICON_PATH, "rb") as f:
            cover_bytes = f.read()

    # Формируем XHTML глав
    chapter_xhtmls: Dict[str, str] = {}
    for idx, ch in enumerate(chapters):
        body_inner = markdown_lines_to_html(ch.raw_lines, anchor_map, for_epub=True)
        # Если в первой главе нет h1, добавим заголовок сверху
        if idx == 0 and "<h1" not in body_inner[:120]:
            body_inner = f"<h1>{html.escape(doc_title)}</h1>\n" + body_inner
        xhtml = (
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.1//EN" "http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd">\n'
            '<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="ru" lang="ru">\n'
            "<head>\n"
            '  <meta http-equiv="Content-Type" content="text/html; charset=utf-8" />\n'
            f"  <title>{html.escape(clean_toc_label(ch.title))}</title>\n"
            '  <link rel="stylesheet" type="text/css" href="style.css" />\n'
            "</head>\n"
            "<body>\n"
            f"{body_inner}\n"
            "</body>\n"
            "</html>\n"
        )
        chapter_xhtmls[ch.filename] = xhtml

    # Титульная страница
    cover_img_tag = '<p style="text-align:center;"><img src="cover.png" alt="Яндекс Книги Lite" /></p>' if cover_bytes else ""
    cover_xhtml = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.1//EN" "http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd">\n'
        '<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="ru" lang="ru">\n'
        "<head>\n"
        '  <meta http-equiv="Content-Type" content="text/html; charset=utf-8" />\n'
        f"  <title>Яндекс Книги Lite v{html.escape(version)}</title>\n"
        '  <link rel="stylesheet" type="text/css" href="style.css" />\n'
        "</head>\n"
        "<body>\n"
        '<div class="cover-wrap">\n'
        f"  {cover_img_tag}\n"
        f"  <h1>Яндекс Книги Lite v{html.escape(version)}</h1>\n"
        '  <p class="cover-sub">Подробное руководство пользователя для Onyx Boox и Android</p>\n'
        "</div>\n"
        "</body>\n"
        "</html>\n"
    )

    # toc.ncx (EPUB 2, идеально читается и нашим EpubParser, и NeoReader)
    nav_points: List[str] = []
    play_order = 1

    def add_nav_point(label: str, src: str, children: Optional[List[SectionItem]] = None) -> str:
        nonlocal play_order
        my_id = f"np_{play_order}"
        my_order = play_order
        play_order += 1
        child_xml = ""
        if children:
            parts = []
            for sub in children:
                parts.append(add_nav_point(clean_toc_label(sub.title), f"{src.split('#')[0]}#{sub.id}"))
            child_xml = "\n".join(parts)
        return (
            f'    <navPoint id="{my_id}" playOrder="{my_order}">\n'
            f"      <navLabel><text>{html.escape(clean_toc_label(label))}</text></navLabel>\n"
            f'      <content src="{html.escape(src, quote=True)}" />\n'
            f"{child_xml}\n"
            "    </navPoint>"
        )

    nav_points.append(add_nav_point("Титул", "cover.xhtml"))
    for ch in chapters:
        nav_points.append(add_nav_point(ch.title, ch.filename, ch.subheadings))

    toc_ncx = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">\n'
        "  <head>\n"
        f'    <meta name="dtb:uid" content="urn:uuid:{book_uuid}" />\n'
        '    <meta name="dtb:depth" content="2" />\n'
        '    <meta name="dtb:totalPageCount" content="0" />\n'
        '    <meta name="dtb:maxPageNumber" content="0" />\n'
        "  </head>\n"
        f"  <docTitle><text>Яндекс Книги Lite v{html.escape(version)} — Руководство</text></docTitle>\n"
        "  <navMap>\n"
        + "\n".join(nav_points)
        + "\n  </navMap>\n"
        "</ncx>\n"
    )

    # content.opf
    manifest_items = [
        '    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml" />',
        '    <item id="css" href="style.css" media-type="text/css" />',
        '    <item id="cover" href="cover.xhtml" media-type="application/xhtml+xml" />',
    ]
    if cover_bytes:
        manifest_items.append('    <item id="cover-image" href="cover.png" media-type="image/png" />')
    spine_items = ['    <itemref idref="cover" />']
    for idx, ch in enumerate(chapters):
        cid = f"ch_{idx:02d}"
        manifest_items.append(
            f'    <item id="{cid}" href="{html.escape(ch.filename, quote=True)}" media-type="application/xhtml+xml" />'
        )
        spine_items.append(f'    <itemref idref="{cid}" />')

    cover_meta = '    <meta name="cover" content="cover-image" />\n' if cover_bytes else ""
    content_opf = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<package xmlns="http://www.idpf.org/2007/opf" unique-identifier="BookId" version="2.0">\n'
        '  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">\n'
        f'    <dc:title>Яндекс Книги Lite v{html.escape(version)} — Руководство пользователя</dc:title>\n'
        "    <dc:creator>Яндекс Книги Lite</dc:creator>\n"
        "    <dc:language>ru</dc:language>\n"
        f'    <dc:identifier id="BookId">urn:uuid:{book_uuid}</dc:identifier>\n'
        f"{cover_meta}"
        "  </metadata>\n"
        "  <manifest>\n"
        + "\n".join(manifest_items)
        + "\n  </manifest>\n"
        '  <spine toc="ncx">\n'
        + "\n".join(spine_items)
        + "\n  </spine>\n"
        "</package>\n"
    )

    container_xml = (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">\n'
        "  <rootfiles>\n"
        '    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml" />\n'
        "  </rootfiles>\n"
        "</container>\n"
    )

    with zipfile.ZipFile(out_epub, "w") as zf:
        # Требование спецификации EPUB: mimetype — первый файл, строго без сжатия
        zinfo = zipfile.ZipInfo("mimetype")
        zinfo.compress_type = zipfile.ZIP_STORED
        zf.writestr(zinfo, b"application/epub+zip")
        zf.writestr("META-INF/container.xml", container_xml.encode("utf-8"), compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr("OEBPS/content.opf", content_opf.encode("utf-8"), compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr("OEBPS/toc.ncx", toc_ncx.encode("utf-8"), compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr("OEBPS/style.css", EPUB_CSS.encode("utf-8"), compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr("OEBPS/cover.xhtml", cover_xhtml.encode("utf-8"), compress_type=zipfile.ZIP_DEFLATED)
        if cover_bytes:
            zf.writestr("OEBPS/cover.png", cover_bytes, compress_type=zipfile.ZIP_DEFLATED)
        for fname, content in chapter_xhtmls.items():
            zf.writestr(f"OEBPS/{fname}", content.encode("utf-8"), compress_type=zipfile.ZIP_DEFLATED)


PDF_CSS = """\
@page {
  size: A4;
  margin: 18mm 16mm 20mm 16mm;
}
body {
  font-family: "DejaVu Sans", "Liberation Sans", sans-serif;
  font-size: 10.5pt;
  line-height: 1.48;
  color: #111827;
}
.pdf-header {
  display: flex;
  align-items: center;
  gap: 14px;
  border-bottom: 2px solid #111827;
  padding-bottom: 12px;
  margin-bottom: 14px;
}
.pdf-header img {
  width: 56px;
  height: 56px;
  border-radius: 10px;
}
h1 {
  font-size: 18pt;
  margin: 0;
  color: #000000;
}
h2 {
  font-size: 13.5pt;
  margin: 18px 0 8px 0;
  padding-bottom: 4px;
  border-bottom: 1.5px solid #374151;
  page-break-after: avoid;
}
h3 {
  font-size: 11.5pt;
  margin: 14px 0 6px 0;
  page-break-after: avoid;
}
h4 {
  font-size: 10.5pt;
  margin: 10px 0 4px 0;
  page-break-after: avoid;
}
p { margin: 6px 0; }
ul, ol { margin: 5px 0 8px 20px; padding: 0; }
li { margin: 3px 0; }
code {
  font-family: "DejaVu Sans Mono", monospace;
  font-size: 9pt;
  background: #f3f4f6;
  padding: 1px 4px;
  border-radius: 3px;
}
table {
  width: 100%;
  border-collapse: collapse;
  margin: 8px 0 12px 0;
  font-size: 9.2pt;
}
th, td {
  border: 1px solid #9ca3af;
  padding: 5px 7px;
  text-align: left;
  vertical-align: top;
}
th {
  background: #f3f4f6;
  font-weight: bold;
}
tr { page-break-inside: avoid; }
.callout {
  margin: 8px 0 10px 0;
  padding: 8px 11px;
  border-left: 4px solid #111827;
  background: #f9fafb;
  page-break-inside: avoid;
}
.callout-warning { border-left-color: #b45309; background: #fffbeb; }
.callout-tip { border-left-color: #047857; background: #ecfdf5; }
.screen-box {
  font-family: "DejaVu Sans Mono", monospace;
  font-size: 8.3pt;
  line-height: 1.32;
  background: #f8fafc;
  border: 1px solid #cbd5e1;
  padding: 8px 10px;
  border-radius: 4px;
  white-space: pre;
  page-break-inside: avoid;
}
.diagram-card {
  border: 1px solid #cbd5e1;
  background: #f8fafc;
  padding: 10px;
  border-radius: 5px;
  margin: 8px 0 12px 0;
  page-break-inside: avoid;
}
.diagram-title { font-weight: bold; margin-bottom: 8px; }
.flow-grid { display: flex; align-items: center; gap: 8px; }
.flow-node {
  flex: 1;
  border: 1.5px solid #111827;
  background: #ffffff;
  padding: 7px 8px;
  border-radius: 4px;
}
.flow-node strong { display: block; font-size: 9.5pt; }
.flow-node span { font-size: 8.5pt; color: #374151; }
.flow-arrow { font-weight: bold; font-size: 13pt; }
.flow-sub { margin-top: 8px; font-size: 8.8pt; color: #374151; }
hr { border: 0; border-top: 1px solid #d1d5db; margin: 12px 0; }
a { color: #1d4ed8; text-decoration: none; }
"""


def find_chromium_binary() -> Optional[str]:
    candidates = [
        shutil.which("google-chrome"),
        shutil.which("chromium"),
        shutil.which("chromium-browser"),
    ]
    pw_cache = os.path.expanduser("~/.cache/ms-playwright")
    candidates.extend(sorted(glob.glob(os.path.join(pw_cache, "chromium-*", "chrome-linux*", "chrome")), reverse=True))
    candidates.extend(sorted(glob.glob(os.path.join(pw_cache, "chromium_headless_shell-*", "chrome-headless-shell-*", "chrome-headless-shell")), reverse=True))
    for path in candidates:
        if path and os.path.isfile(path) and os.access(path, os.X_OK):
            return path
    return None


def build_pdf(version: str, doc_title: str, md_text: str, anchor_map: Dict[str, Tuple[str, str]], out_pdf: str) -> bool:
    chrome = find_chromium_binary()
    if not chrome:
        print("⚠️ Headless Chromium не найден — PDF-версия не пересобрана.")
        return False

    body_lines = [ln for ln in md_text.splitlines() if not ln.startswith("# ")]
    body_html = markdown_lines_to_html(body_lines, anchor_map, for_epub=False)
    icon_uri = f"file://{ICON_PATH}" if os.path.exists(ICON_PATH) else ""
    img_html = f'<img src="{icon_uri}" alt="Icon" />' if icon_uri else ""

    full_html = (
        "<!DOCTYPE html>\n"
        '<html lang="ru">\n<head>\n<meta charset="utf-8" />\n'
        f"<title>Яндекс Книги Lite v{html.escape(version)} — Подробное руководство пользователя</title>\n"
        f"<style>{PDF_CSS}</style>\n</head>\n<body>\n"
        '<div class="pdf-header">\n'
        f"  {img_html}\n"
        "  <div>\n"
        f"    <h1>{html.escape(doc_title)}</h1>\n"
        f"    <div>Версия {html.escape(version)} · Справочник для Onyx Boox и Android</div>\n"
        "  </div>\n"
        "</div>\n"
        f"{body_html}\n"
        "</body>\n</html>\n"
    )

    with tempfile.TemporaryDirectory() as tmpdir:
        html_path = os.path.join(tmpdir, "guide.html")
        with open(html_path, "w", encoding="utf-8") as f:
            f.write(full_html)
        cmd = [
            chrome,
            "--headless",
            "--disable-gpu",
            "--no-sandbox",
            "--allow-file-access-from-files",
            "--print-to-pdf-no-header",
            f"--print-to-pdf={out_pdf}",
            f"file://{html_path}",
        ]
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
        if res.returncode != 0 or not os.path.exists(out_pdf):
            print(f"❌ Ошибка генерации PDF: {res.stderr}")
            return False
    return True


def main() -> None:
    version = read_version()
    with open(GUIDE_MD_PATH, "r", encoding="utf-8") as f:
        md_text = f.read()

    doc_title, chapters = split_markdown_chapters(md_text)
    anchor_map = collect_anchor_map(chapters)

    out_epub = os.path.join(PROJECT_DIR, "docs", "guides", f"YandexBooksLite_UserGuide_v{version}.epub")
    out_pdf = os.path.join(PROJECT_DIR, "docs", "guides", f"YandexBooksLite_UserGuide_v{version}.pdf")

    build_epub(version, doc_title, chapters, anchor_map, out_epub)
    os.makedirs(os.path.dirname(ASSETS_EPUB_PATH), exist_ok=True)
    shutil.copy2(out_epub, ASSETS_EPUB_PATH)
    if os.path.exists(ASSETS_LEGACY_PDF_PATH):
        os.remove(ASSETS_LEGACY_PDF_PATH)

    print(f"✅ EPUB собран: {out_epub} ({os.path.getsize(out_epub)} байт, глав: {len(chapters)})")
    print(f"✅ EPUB скопирован в assets: {ASSETS_EPUB_PATH}")

    if build_pdf(version, doc_title, md_text, anchor_map, out_pdf):
        print(f"✅ PDF для GitHub собран: {out_pdf} ({os.path.getsize(out_pdf)} байт)")


if __name__ == "__main__":
    main()
