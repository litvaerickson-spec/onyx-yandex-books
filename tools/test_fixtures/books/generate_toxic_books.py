#!/usr/bin/env python3
"""
Deterministic generator for the 32+ toxic, malformed, security-adversarial, and typography-stress
EPUB & FB2 corpus under tools/test_fixtures/books/.
"""

import os
import zlib
import zipfile

OUT_DIR = os.path.dirname(os.path.abspath(__file__))


def write_epub(filename, entries):
    path = os.path.join(OUT_DIR, filename)
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, data in entries:
            if isinstance(data, str):
                data = data.encode("utf-8")
            zf.writestr(name, data)
    return path


def minimal_container(opf_path="OEBPS/content.opf"):
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">\n'
        f'  <rootfiles><rootfile full-path="{opf_path}" media-type="application/oebps-package+xml"/></rootfiles>\n'
        '</container>\n'
    )


def minimal_opf(spine_items, extra_manifest="", head_inject=""):
    m_items = "\n".join(
        f'    <item id="{sid}" href="{href}" media-type="application/xhtml+xml"/>'
        for sid, href in spine_items
    )
    s_refs = "\n".join(f'    <itemref idref="{sid}"/>' for sid, _ in spine_items)
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        f'{head_inject}'
        '<package version="2.0" xmlns="http://www.idpf.org/2007/opf">\n'
        '  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Toxic Fixture</dc:title></metadata>\n'
        f'  <manifest>\n{m_items}\n{extra_manifest}\n  </manifest>\n'
        f'  <spine>\n{s_refs}\n  </spine>\n'
        '</package>\n'
    )


def minimal_xhtml(body_html, head_html=""):
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        '<!DOCTYPE html>\n'
        '<html xmlns="http://www.w3.org/1999/xhtml">\n'
        f'<head><title>Ch</title>{head_html}</head>\n'
        f'<body>{body_html}</body>\n'
        '</html>\n'
    )


def generate_all():
    os.makedirs(OUT_DIR, exist_ok=True)
    created = []

    # 1. Zip-Slip relative path traversal entry
    created.append(write_epub("01_zip_slip_traversal.epub", [
        ("mimetype", "application/epub+zip"),
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "../../../etc/passwd.xhtml")])),
        ("../../../etc/passwd.xhtml", minimal_xhtml("<p>Escaped</p>")),
        ("OEBPS/safe.xhtml", minimal_xhtml("<p>Safe fallback</p>")),
    ]))

    # 2. Zip-Slip Windows backslash traversal in font extraction
    created.append(write_epub("02_zip_slip_backslash_font.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")], '<item id="f1" href="..\\..\\evil.ttf" media-type="application/x-font-ttf"/>')),
        ("OEBPS/ch1.xhtml", minimal_xhtml("<p>Font traversal</p>")),
        ("..\\..\\evil.ttf", b"\x00\x01\x00\x00" + b"\x00" * 2048),
    ]))

    # 3. ZIP-bomb: > 8192 entries
    created.append(write_epub("03_zip_bomb_entry_count.epub",
        [("META-INF/container.xml", minimal_container()),
         ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")])),
         ("OEBPS/ch1.xhtml", minimal_xhtml("<p>Normal chapter</p>"))] +
        [(f"spam/f_{i}.txt", "x") for i in range(8250)]
    ))

    # 4. ZIP-bomb: huge compression ratio (20MB zeros deflated into tiny zip)
    created.append(write_epub("04_zip_bomb_high_ratio.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "bomb.xhtml")])),
        ("OEBPS/bomb.xhtml", b"<html><body><p>" + (b"A" * (20 * 1024 * 1024)) + b"</p></body></html>"),
    ]))

    # 5. XXE in META-INF/container.xml
    created.append(write_epub("05_xxe_container.epub", [
        ("META-INF/container.xml",
         '<?xml version="1.0"?><!DOCTYPE container [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>'
         '<container version="1.0"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles><leak>&xxe;</leak></container>'),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")])),
        ("OEBPS/ch1.xhtml", minimal_xhtml("<p>Safe text after XXE container</p>")),
    ]))

    # 6. Billion Laughs in content.opf & toc.ncx
    created.append(write_epub("06_billion_laughs_opf_ncx.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf(
            [("c1", "ch1.xhtml")],
            '<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>',
            '<!DOCTYPE package [<!ENTITY a "lol"><!ENTITY b "&a;&a;&a;&a;&a;&a;&a;&a;">]>\n'
        )),
        ("OEBPS/toc.ncx",
         '<?xml version="1.0"?><!DOCTYPE ncx [<!ENTITY lol "x"><!ENTITY lol2 "&lol;&lol;">]>'
         '<ncx><navMap><navPoint id="n1"><navLabel><text>Ch 1 &lol2;</text></navLabel><content src="ch1.xhtml"/></navPoint></navMap></ncx>'),
        ("OEBPS/ch1.xhtml", minimal_xhtml("<p>Clean content</p>")),
    ]))

    # 7. XXE in standalone FB2
    p7 = os.path.join(OUT_DIR, "07_xxe_standalone.fb2")
    with open(p7, "w", encoding="utf-8") as f:
        f.write(
            '<?xml version="1.0" encoding="UTF-8"?>\n'
            '<!DOCTYPE FictionBook [<!ENTITY secret SYSTEM "file:///etc/passwd">]>\n'
            '<FictionBook><description><title-info><book-title>XXE Book</book-title></title-info></description>'
            '<body><section><title><p>Глава 1</p></title><p>Текст без утечки: &secret;</p></section></body></FictionBook>'
        )
    created.append(p7)

    # 8. Malformed binary garbage pretending to be EPUB
    p8 = os.path.join(OUT_DIR, "08_corrupt_random_bytes.epub")
    with open(p8, "wb") as f:
        f.write(b"\xde\xad\xbe\xef" * 1024)
    created.append(p8)

    # 9. Truncated ZIP header (PK..)
    p9 = os.path.join(OUT_DIR, "09_truncated_zip.epub")
    with open(p9, "wb") as f:
        f.write(b"PK\x03\x04\x14\x00\x00\x00\x08\x00broken_crc_stream")
    created.append(p9)

    # 10. Empty OPF spine with fallback XHTML discovery
    created.append(write_epub("10_empty_spine_fallback.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([])),
        ("OEBPS/chapter_01.xhtml", minimal_xhtml("<h1>Введение</h1><p>Обнаружено через fallback</p>")),
    ]))

    # 11. Malrok-style <div class="chapter"> + <p style="text-indent:0">
    created.append(write_epub("11_malrok_div_chapters_noindent.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")], '<item id="css" href="s.css" media-type="text/css"/>')),
        ("OEBPS/s.css", "p { text-indent: 0; margin: 0; } .epigraph { font-style: italic; }"),
        ("OEBPS/ch1.xhtml", minimal_xhtml('<div class="chapter"><h1>Глава 1</h1><p>Первый абзац</p></div>', '<link rel="stylesheet" href="s.css"/>')),
    ]))

    # 12. ReDoS pathological CSS & link/style stress
    patho_attrs = " data-a=\"1\"" * 300
    created.append(write_epub("12_redos_pathological_html.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")])),
        ("OEBPS/ch1.xhtml", minimal_xhtml(
            f'<p><a{patho_attrs} href="#fn1">1</a> ' + ("<span class='x'>слово</span> " * 400) + '</p>'
            '<aside id="fn1"><p>Сноска проверена</p></aside>',
            "<style>" + ("p { color: black; } " * 200) + "</style>"
        )),
    ]))

    # 13. Russian typography edge cases (single letters, NBSP, soft hyphen, em-dash)
    created.append(write_epub("13_russian_typography_edge.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")])),
        ("OEBPS/ch1.xhtml", minimal_xhtml(
            "<p>Он пошёл в\u00A0дом к\u00A0ок\u00ADну и у\u00A0во\u00ADрот уви\u00ADдел кто\u2011то сто\u00ADит — ста\u0301рый друг!</p>"
        )),
    ]))

    # 14. UTF-16LE FB2 with footnotes
    p14 = os.path.join(OUT_DIR, "14_utf16le_fb2_notes.fb2")
    fb2_u16 = (
        '<?xml version="1.0" encoding="utf-16"?>'
        '<FictionBook><description><title-info><book-title>UTF16</book-title></title-info></description>'
        '<body><section><title><p>Часть 1</p></title><p>Текст сноски<a type="note" href="#n1">1</a>.</p></section></body>'
        '<body name="notes"><section id="n1"><p>Пояснение примечания.</p></section></body></FictionBook>'
    )
    with open(p14, "wb") as f:
        f.write(b"\xff\xfe" + fb2_u16.encode("utf-16-le"))
    created.append(p14)

    # 15. Windows-1251 FB2
    p15 = os.path.join(OUT_DIR, "15_cp1251_fb2.fb2")
    fb2_1251 = (
        '<?xml version="1.0" encoding="windows-1251"?>'
        '<FictionBook><description><title-info><book-title>Кириллица 1251</book-title></title-info></description>'
        '<body><section><title><p>Глава первая</p></title><p>Привет мир из windows-1251!</p></section></body></FictionBook>'
    )
    with open(p15, "wb") as f:
        f.write(fb2_1251.encode("cp1251"))
    created.append(p15)

    # 16. Fake TTF header font (should NOT be treated as valid regular font)
    created.append(write_epub("16_fake_font_magic.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")])),
        ("OEBPS/ch1.xhtml", minimal_xhtml("<p>Fake font</p>")),
        ("OEBPS/fonts/FakeFont.ttf", b"MZ\x90\x00NOT_A_TTF_HEADER_" + b"x" * 2048),
    ]))

    # 17. Cyclic footnotes + 150 footnotes
    links = " ".join(f'<a href="#fn{i}">[{i}]</a>' for i in range(1, 151))
    notes = "\n".join(f'<aside id="fn{i}"><p>Сноска номер {i}</p></aside>' for i in range(1, 151))
    created.append(write_epub("17_many_footnotes.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")])),
        ("OEBPS/ch1.xhtml", minimal_xhtml(f"<p>{links}</p>{notes}")),
    ]))

    # 18. Missing META-INF/container.xml -> auto OPF discovery
    created.append(write_epub("18_missing_container_xml.epub", [
        ("book/content.opf", minimal_opf([("c1", "text.xhtml")])),
        ("book/text.xhtml", minimal_xhtml("<p>Автопоиск OPF сработал</p>")),
    ]))

    # 19. HTML entities, surrogate emojis, and [OBJ] U+FFFC cleanup
    created.append(write_epub("19_entities_obj_strip.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")])),
        ("OEBPS/ch1.xhtml", minimal_xhtml("<p>&#65532;&#xFFFD;&#xFEFF;&laquo;Привет&raquo; &#x1F4D6; &#8212; текст!</p>")),
    ]))

    # 20. FB2 inside ZIP (.fb2.zip)
    created.append(write_epub("20_fb2_inside_zip.fb2.zip", [
        ("story.fb2",
         '<?xml version="1.0" encoding="UTF-8"?>'
         '<FictionBook><body><section><title><p>Зипованный FB2</p></title><p>Содержимое внутри fb2.zip</p></section></body></FictionBook>'),
    ]))

    # 21-32: CSS cascade edge cases, multi-level EPUB3 NAV TOC, Deep DOM CFI paths, HTML entities, empty chapters, huge single chapter split
    created.append(write_epub("21_epub3_nav_hierarchy.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml"), ("c2", "ch2.xhtml")], '<item id="nav" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/>')),
        ("OEBPS/nav.xhtml", '<?xml version="1.0"?><html xmlns:epub="http://www.idpf.org/2007/ops"><body><nav epub:type="toc"><ol><li><a href="ch1.xhtml">Часть I</a><ol><li><a href="ch2.xhtml#sec2">Секция 2</a></li></ol></li></ol></nav></body></html>'),
        ("OEBPS/ch1.xhtml", minimal_xhtml("<p>Первый том</p>")),
        ("OEBPS/ch2.xhtml", minimal_xhtml('<h2 id="sec2">Секция 2</h2><p>Текст секции</p>')),
    ]))

    created.append(write_epub("22_deep_dom_cfi.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("ch_id", "ch1.xhtml")])),
        ("OEBPS/ch1.xhtml", minimal_xhtml('<div class="section1"><div id="wrap"><p>Абзац один.</p><p>Кристальный абзац для CFI поиска.</p></div></div>')),
    ]))

    created.append(write_epub("23_css_at_media_and_important.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")])),
        ("OEBPS/ch1.xhtml", minimal_xhtml(
            '<p class="epi">Эпиграф курсив</p><p class="norm">Обычный текст</p>',
            '<style>@media screen { .epi { font-style: italic !important; } } .norm { font-style: normal; }</style>'
        )),
    ]))

    created.append(write_epub("24_css_unclosed_braces.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")])),
        ("OEBPS/ch1.xhtml", minimal_xhtml("<p>Незакрытый CSS</p>", "<style>@font-face { src: url('x'); body { {{{</style>")),
    ]))

    created.append(write_epub("25_single_huge_file_headings.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "all.xhtml")])),
        ("OEBPS/all.xhtml", minimal_xhtml("<h1>1</h1>" + "<p>Текст первой главы.</p>" * 20 + "<h2>2</h2>" + "<p>Текст второй главы.</p>" * 20)),
    ]))

    created.append(write_epub("26_empty_chapters_only.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "empty.xhtml")])),
        ("OEBPS/empty.xhtml", minimal_xhtml("   \n\t  ")),
    ]))

    created.append(write_epub("27_svg_xlink_images.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")])),
        ("OEBPS/ch1.xhtml", minimal_xhtml('<svg><image xlink:href="../img/pic.png" width="10" height="10"/></svg><p>Подпись</p>')),
    ]))

    created.append(write_epub("28_blockquote_poems_br.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "ch1.xhtml")])),
        ("OEBPS/ch1.xhtml", minimal_xhtml("<blockquote>Строка 1<br/>Строка 2<br />Строка 3</blockquote><p>Проза дальше.</p>")),
    ]))

    created.append(write_epub("29_url_encoded_hrefs.epub", [
        ("META-INF/container.xml", minimal_container()),
        ("OEBPS/content.opf", minimal_opf([("c1", "Chapter%201.xhtml")])),
        ("OEBPS/Chapter 1.xhtml", minimal_xhtml("<p>URL decoded entry name works</p>")),
    ]))

    created.append(write_epub("30_absolute_root_entry_slash.epub", [
        ("META-INF/container.xml", minimal_container("/OEBPS/content.opf")),
        ("/OEBPS/content.opf", minimal_opf([("c1", "/OEBPS/ch1.xhtml")])),
        ("/OEBPS/ch1.xhtml", minimal_xhtml("<p>Leading slash guard check</p>")),
    ]))

    p31 = os.path.join(OUT_DIR, "31_broken_xml_fb2.fb2")
    with open(p31, "w", encoding="utf-8") as f:
        f.write('<?xml version="1.0"?><FictionBook><body><section><p>Незакрытый <bold>тег & невалид</p></body>')
    created.append(p31)

    p32 = os.path.join(OUT_DIR, "32_empty_zero_bytes.epub")
    with open(p32, "wb") as f:
        pass
    created.append(p32)

    print(f"Generated {len(created)} toxic/stress book fixtures in {OUT_DIR}")


if __name__ == "__main__":
    generate_all()
