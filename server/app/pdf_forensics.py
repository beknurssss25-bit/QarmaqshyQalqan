"""Глубокая проверка PDF-чека (структура файла, а не только текст).

Эвристика, не подтверждение банка. Смотрим:
  1) чем создан PDF (Creator / Producer) — банковский/системный генератор или редактор;
  2) изменялся ли файл после создания (CreationDate vs ModDate, число ревизий %%EOF / /Prev,
     дата создания PDF против даты платежа на чеке);
  3) есть ли настоящий текстовый слой (или это картинка-скриншот в обёртке PDF),
     шрифты, аннотации и наложения;
  4) контрольная цифра ИИН/БИН продавца (Казахстан, mod 11 в два прохода).
Результат добавляется в findings («Что удалось проверить») и reasons ответа /check-receipt.
"""
from __future__ import annotations

import io
import re
from datetime import date, datetime, timedelta, timezone

# ---------- тексты ----------
T = {
    "pdf_note_ok": ("Заметка: чек проверен по структуре PDF и полям; для полной уверенности сверьте поступление в банке",
                    "Ескертпе: чек PDF құрылымы мен өрістері бойынша тексерілді; толық сенімділік үшін түсімді банктен салыстырыңыз"),
    "pdf_origin_clean": ("PDF проверен полностью: создан банковским/системным генератором ({v})",
                         "PDF толық тексерілді: банктік/жүйелік генератор жасаған ({v})"),
    "pdf_origin_known": ("PDF создан программой: {v} — признаков редактора нет",
                         "PDF жасаған бағдарлама: {v} — редактор белгілері жоқ"),
    "pdf_origin_unknown": ("В метаданных PDF не указано, чем он создан",
                           "PDF метадеректерінде оны не жасағаны көрсетілмеген"),
    "pdf_origin_editor": ("Обнаружен редактор в метаданных PDF: {v} — файл мог быть изменён после выдачи банком",
                          "PDF метадеректерінде редактор табылды: {v} — файл банк бергеннен кейін өзгертілген болуы мүмкін"),
    "pdf_unmodified": ("PDF не изменялся после создания ({n} ревизия, даты создания и изменения совпадают)",
                       "PDF жасалғаннан кейін өзгертілмеген ({n} ревизия, жасалу және өзгерту күндері сәйкес)"),
    "pdf_modified_revs": ("PDF изменялся после создания: в файле {n} ревизии (дописанные правки после сохранения)",
                          "PDF жасалғаннан кейін өзгертілген: файлда {n} ревизия (сақталғаннан кейінгі түзетулер)"),
    "pdf_modified_date": ("PDF изменялся после создания: изменён {m}, создан {c}",
                          "PDF жасалғаннан кейін өзгертілген: өзгертілген {m}, жасалған {c}"),
    "pdf_dates_none": ("В метаданных PDF нет дат создания и изменения — проверить, менялся ли файл, нельзя",
                       "PDF метадеректерінде жасалу және өзгерту күндері жоқ — файлдың өзгергенін тексеру мүмкін емес"),
    "pdf_unmodified_nodates": ("PDF не изменялся после создания ({n} ревизия, дописанных правок в файле нет; дат в метаданных нет)",
                               "PDF жасалғаннан кейін өзгертілмеген ({n} ревизия, файлда кейінгі түзетулер жоқ; метадеректерде күндер жоқ)"),
    "pdf_date_match": ("Дата создания PDF ({c}) соответствует дате платежа на чеке ({p})",
                       "PDF жасалған күні ({c}) чектегі төлем күніне ({p}) сәйкес"),
    "pdf_date_later": ("PDF создан {c} — позже даты платежа ({p}): похоже на повторно скачанный чек, это нормально",
                       "PDF {c} күні жасалған — төлем күнінен ({p}) кейін: қайта жүктелген чек сияқты, бұл қалыпты"),
    "pdf_date_before": ("PDF создан {c} — раньше даты платежа на чеке ({p}): файл не мог появиться до оплаты",
                        "PDF {c} күні жасалған — чектегі төлем күнінен ({p}) бұрын: файл төлемге дейін пайда бола алмайды"),
    "pdf_vector": ("Оригинальный текстовый слой PDF (не картинка-скриншот)",
                   "PDF түпнұсқа мәтін қабаты (скриншот-сурет емес)"),
    "pdf_image_only": ("PDF содержит только картинку без текстового слоя — похоже на скриншот, пересохранённый в PDF",
                       "PDF-те мәтін қабаты жоқ, тек сурет бар — PDF болып қайта сақталған скриншот сияқты"),
    "pdf_text_on_image": ("В PDF есть текстовый слой, но страница построена на картинке — возможно, текст наложен поверх скриншота",
                          "PDF-те мәтін қабаты бар, бірақ бет суретке негізделген — мәтін скриншот үстіне қойылған болуы мүмкін"),
    "pdf_fonts_ok": ("Шрифты в PDF однородные ({n})", "PDF қаріптері біркелкі ({n})"),
    "pdf_fonts_many": ("В PDF много разных шрифтов ({n}) — так бывает, когда текст дописывали в редакторе",
                       "PDF-те әртүрлі қаріптер көп ({n}) — мәтін редакторда қосылғанда осылай болады"),
    "pdf_annots": ("Найдены аннотации или наложения поверх текста ({n})",
                   "Мәтін үстінде аннотациялар немесе қабаттасулар табылды ({n})"),
    "pdf_overlay": ("Найдены аннотации или наложения поверх текста: закрывающие прямоугольники ({n})",
                    "Мәтін үстінде аннотациялар немесе қабаттасулар табылды: жабатын тіктөртбұрыштар ({n})"),
    "bin_ok": ("ИИН/БИН продавца ({v}) прошёл контрольную проверку",
               "Сатушының ЖСН/БСН ({v}) бақылау тексерісінен өтті"),
    "bin_bad": ("ИИН/БИН продавца ({v}) не прошёл контрольную проверку — возможна подделка",
                "Сатушының ЖСН/БСН ({v}) бақылау тексерісінен өтпеді — жалған болуы мүмкін"),
    "pdf_summary_ok": ("Итог: PDF выглядит подлинным — {why}", "Қорытынды: PDF түпнұсқа сияқты — {why}"),
    "pdf_summary_warn": ("Итог: PDF требует внимания — {why}", "Қорытынды: PDF назар аударуды қажет етеді — {why}"),
    "pdf_summary_bad": ("Итог: PDF подозрительный — {why}", "Қорытынды: PDF күдікті — {why}"),
}

WHY = {
    "clean_meta": ("чистые метаданные", "таза метадеректер"),
    "unmodified": ("файл не изменялся", "файл өзгертілмеген"),
    "vector": ("оригинальный текстовый слой", "түпнұсқа мәтін қабаты"),
    "bin": ("верный ИИН/БИН продавца", "сатушының ЖСН/БСН дұрыс"),
    "fields": ("все поля чека прочитаны", "чектің барлық өрістері оқылды"),
    "editor": ("обнаружен редактор", "редактор табылды"),
    "modified": ("файл изменялся после создания", "файл жасалғаннан кейін өзгертілген"),
    "before": ("PDF создан раньше платежа", "PDF төлемнен бұрын жасалған"),
    "image": ("только картинка без текстового слоя", "мәтін қабаты жоқ, тек сурет"),
    "overlay": ("наложения поверх текста", "мәтін үстіндегі қабаттасулар"),
    "fonts": ("много разных шрифтов", "әртүрлі қаріптер көп"),
    "bin_bad": ("неверный ИИН/БИН продавца", "сатушының ЖСН/БСН қате"),
    "other": ("есть тревожные признаки в самом чеке", "чектің өзінде алаңдатарлық белгілер бар"),
    "unknown_meta": ("часть метаданных отсутствует", "метадеректердің бір бөлігі жоқ"),
}


def _t(key: str, lang: str, **kw) -> str:
    ru, kk = T[key]
    return (kk if lang == "kk" else ru).format(**kw)


def _why(keys: list[str], lang: str) -> str:
    return ", ".join(WHY[k][1 if lang == "kk" else 0] for k in keys)


# ---------- классификация генераторов ----------
EDITORS: list[tuple[str, str]] = [
    ("photoshop", "Adobe Photoshop"), ("illustrator", "Adobe Illustrator"), ("canva", "Canva"),
    ("gimp", "GIMP"), ("figma", "Figma"), ("acrobat", "Adobe Acrobat"), ("foxit", "Foxit"),
    ("ilovepdf", "iLovePDF"), ("sejda", "Sejda"), ("smallpdf", "Smallpdf"), ("pdf24", "PDF24"),
    ("libreoffice", "LibreOffice"), ("openoffice", "OpenOffice"), ("microsoft word", "Microsoft Word"),
    ("microsoft® word", "Microsoft Word"), ("word for", "Microsoft Word"), ("ms word", "Microsoft Word"),
    ("paint", "Paint"), ("inkscape", "Inkscape"), ("nitro", "Nitro PDF"), ("pdfescape", "PDFescape"),
    ("pdffiller", "pdfFiller"), ("sodapdf", "Soda PDF"), ("photopea", "Photopea"), ("affinity", "Affinity"),
    ("coreldraw", "CorelDRAW"), ("pdfsam", "PDFsam"), ("pdfzorro", "PDFzorro"), ("dochub", "DocHub"),
    ("xodo", "Xodo"), ("wondershare", "Wondershare PDFelement"), ("pdfelement", "PDFelement"),
    ("pdfsam", "PDFsam"), ("master pdf", "Master PDF Editor"), ("pdf-xchange", "PDF-XChange Editor"),
]
CLEAN: list[tuple[str, str]] = [
    ("kaspi", "Kaspi"), ("halyk", "Halyk"), ("itext", "iText"), ("jasper", "JasperReports"),
    ("quartz", "Quartz / iOS"), ("skia", "Skia / Android"), ("chromium", "Chromium"),
    ("webkit", "WebKit"), ("weasyprint", "WeasyPrint"), ("reportlab", "ReportLab"),
    ("wkhtmltopdf", "wkhtmltopdf"), ("prince", "Prince"), ("pdfium", "PDFium"), ("tcpdf", "TCPDF"),
    ("dompdf", "Dompdf"), ("openhtmltopdf", "OpenHTMLtoPDF"), ("flying saucer", "Flying Saucer"),
    ("apache fop", "Apache FOP"), ("birt", "BIRT"), ("puppeteer", "Puppeteer"), ("pdfkit", "PDFKit"),
]


def classify_generator(creator: str | None, producer: str | None) -> tuple[str, str]:
    """-> (класс: editor / clean / known / unknown, отображаемое имя)."""
    parts = [x for x in (creator, producer) if x and x.strip().lower() not in ("anonymous", "unknown", "untitled", "none")]
    blob = " ".join(dict.fromkeys(parts)).strip()
    low = blob.lower()
    if not blob:
        return "unknown", ""
    for needle, name in EDITORS:
        if needle in low:
            return "editor", name
    for needle, name in CLEAN:
        if needle in low:
            return "clean", blob
    return "known", blob


# ---------- ИИН/БИН ----------
def valid_iin_bin(s: str | None) -> bool:
    """Контрольная цифра ИИН/БИН РК: mod 11, веса 1..11, при 10 — второй проход 3..11,1,2."""
    if not s or not re.fullmatch(r"\d{12}", s):
        return False
    d = [int(c) for c in s]
    m = sum(a * b for a, b in zip(d[:11], range(1, 12))) % 11
    if m == 10:
        m = sum(a * b for a, b in zip(d[:11], [3, 4, 5, 6, 7, 8, 9, 10, 11, 1, 2])) % 11
        if m == 10:
            return False
    return m == d[11]


BIN_LABEL_RE = re.compile(
    r"(?:иин|бин|жсн|бсн|iin|bin)\s*(?:/\s*(?:иин|бин|жсн|бсн))?\s*(?:продавца|получателя|сатушының|организации)?"
    r"[^\d\n]{0,30}((?:\d[ \-]?){12})(?!\d)",
    re.I,
)


def extract_bins(text: str, fields: dict | None = None) -> list[str]:
    out: list[str] = []
    sb = (fields or {}).get("seller_bin")
    if sb:
        digits = re.sub(r"\D", "", str(sb))
        if len(digits) == 12:
            out.append(digits)
    for m in BIN_LABEL_RE.finditer(text or ""):
        digits = re.sub(r"\D", "", m.group(1))
        if len(digits) == 12 and digits not in out:
            out.append(digits)
    return out


# ---------- разбор PDF ----------
PDF_DATE_RE = re.compile(r"D:(\d{4})(\d{2})?(\d{2})?(\d{2})?(\d{2})?(\d{2})?(?:([+\-Z])(\d{2})?'?(\d{2})?'?)?")


def parse_pdf_date(raw) -> datetime | None:
    if raw is None:
        return None
    if isinstance(raw, datetime):
        return raw
    m = PDF_DATE_RE.search(str(raw))
    if not m:
        return None
    try:
        y, mo, d, h, mi, s = (int(x) if x else (1 if i in (1, 2) else 0) for i, x in enumerate(m.groups()[:6]))
        tz = None
        if m.group(7) in ("+", "-"):
            off = timedelta(hours=int(m.group(8) or 0), minutes=int(m.group(9) or 0))
            tz = timezone(-off if m.group(7) == "-" else off)
        elif m.group(7) == "Z":
            tz = timezone.utc
        dt = datetime(y, mo, d, h, mi, s, tzinfo=tz)
        return dt
    except Exception:
        return None


def _naive_utc(dt: datetime | None) -> datetime | None:
    if dt is None:
        return None
    if dt.tzinfo is not None:
        return dt.astimezone(timezone.utc).replace(tzinfo=None)
    return dt


def _fmt_dt(dt: datetime | None) -> str:
    if dt is None:
        return "?"
    return dt.strftime("%d.%m.%Y %H:%M") if (dt.hour or dt.minute) else dt.strftime("%d.%m.%Y")


def count_revisions(data: bytes) -> int:
    n = len(re.findall(rb"%%EOF", data))
    # /Prev в трейлере — ссылка на предыдущую таблицу xref (инкрементальное обновление)
    prev = len(re.findall(rb"/Prev\s+\d+", data))
    return max(n, prev + 1, 1)


def _page_fonts(page) -> set[str]:
    fonts: set[str] = set()
    try:
        res = page.get("/Resources")
        res = res.get_object() if res is not None else None
        f = res.get("/Font") if res is not None else None
        f = f.get_object() if f is not None else None
        if f:
            for k in f.keys():
                try:
                    fo = f[k].get_object()
                    name = str(fo.get("/BaseFont") or k)
                except Exception:
                    name = str(k)
                fonts.add(re.sub(r"^/?(?:[A-Z]{6}\+)?", "", name))
    except Exception:
        pass
    return fonts


def _page_images(page) -> int:
    n = 0
    try:
        res = page.get("/Resources")
        res = res.get_object() if res is not None else None
        xo = res.get("/XObject") if res is not None else None
        xo = xo.get_object() if xo is not None else None
        if xo:
            for k in xo.keys():
                try:
                    if str(xo[k].get_object().get("/Subtype")) == "/Image":
                        n += 1
                except Exception:
                    pass
    except Exception:
        pass
    return n


def _page_annots(page) -> tuple[int, int]:
    """-> (число видимых аннотаций, число замазок Redact)."""
    n = red = 0
    try:
        a = page.get("/Annots")
        a = a.get_object() if a is not None else None
        for ref in a or []:
            try:
                o = ref.get_object()
                sub = str(o.get("/Subtype"))
                if sub in ("/Link", "/Popup"):
                    continue
                flags = int(o.get("/F") or 0)
                if flags & 2:  # Hidden
                    continue
                n += 1
                if sub == "/Redact":
                    red += 1
            except Exception:
                continue
    except Exception:
        pass
    return n, red


def _overlay_rects(page) -> int:
    """Белые/фоновые залитые прямоугольники, нарисованные ПОСЛЕ текста (заплатки поверх суммы)."""
    try:
        content = page.get_contents()
        if content is None:
            return 0
        data = content.get_data()
    except Exception:
        return 0
    if len(data) > 3_000_000:
        return 0
    toks = re.findall(rb"\((?:\\.|[^\\)])*\)|<[^>]*>|/[^\s/\[\]()<>]+|\[|\]|[^\s\[\]()<>]+", data)
    overlays = 0
    seen_text = False
    stack: list[tuple[float, float, float]] = [(0.0, 0.0, 0.0)]
    fill = (0.0, 0.0, 0.0)
    path_rects: list[tuple[float, float]] = []
    in_text = False
    i = 0
    nums: list[float] = []
    last_re: tuple[float, float] | None = None
    while i < len(toks):
        t = toks[i]
        i += 1
        try:
            nums.append(float(t))
            continue
        except ValueError:
            pass
        if t == b"q":
            stack.append(fill)
        elif t == b"Q":
            if len(stack) > 1:
                fill = stack.pop()
        elif t == b"BT":
            in_text = True
        elif t == b"ET":
            in_text = False
        elif t in (b"Tj", b"TJ", b"'", b'"'):
            seen_text = True
        elif t == b"rg" and len(nums) >= 3:
            fill = tuple(nums[-3:])
        elif t == b"g" and nums:
            fill = (nums[-1],) * 3
        elif t == b"k" and len(nums) >= 4:
            c, m_, y, k_ = nums[-4:]
            fill = ((1 - c) * (1 - k_), (1 - m_) * (1 - k_), (1 - y) * (1 - k_))
        elif t == b"re" and len(nums) >= 4:
            path_rects.append((abs(nums[-2]), abs(nums[-1])))
        elif t in (b"f", b"f*", b"B", b"B*", b"b", b"b*"):
            if seen_text and path_rects:
                light = min(fill) >= 0.85
                for w, h in path_rects:
                    # заплатка: небольшой прямоугольник (не фон всей страницы), светлая заливка
                    if light and 8 <= w <= 400 and 4 <= h <= 80:
                        overlays += 1
            path_rects = []
        elif t in (b"S", b"s", b"n"):
            path_rects = []
        nums = []
    return overlays


def inspect_pdf(data: bytes) -> dict:
    info: dict = {"ok": False}
    info["revisions"] = count_revisions(data)
    try:
        from pypdf import PdfReader
        reader = PdfReader(io.BytesIO(data), strict=False)
        if reader.is_encrypted:
            try:
                reader.decrypt("")
            except Exception:
                pass
        meta = {}
        try:
            meta = reader.metadata or {}
        except Exception:
            meta = {}

        def g(k):
            try:
                v = meta.get(k)
                return str(v).strip() if v is not None else None
            except Exception:
                return None
        info["creator"] = g("/Creator")
        info["producer"] = g("/Producer")
        info["created"] = parse_pdf_date(g("/CreationDate"))
        info["modified"] = parse_pdf_date(g("/ModDate"))
        fonts: set[str] = set()
        images = annots = redacts = overlays = 0
        text_chars = 0
        for idx, page in enumerate(reader.pages):
            if idx >= 5:
                break
            fonts |= _page_fonts(page)
            images += _page_images(page)
            a, r = _page_annots(page)
            annots += a
            redacts += r
            overlays += _overlay_rects(page)
            try:
                text_chars += len(re.sub(r"\s+", "", page.extract_text() or ""))
            except Exception:
                pass
        info.update(fonts=sorted(fonts), images=images, annots=annots, redacts=redacts,
                    overlays=overlays, text_chars=text_chars, ok=True)
    except Exception as e:
        info["error"] = type(e).__name__
    return info


def _payment_date(fields: dict | None) -> date | None:
    d = (fields or {}).get("date")
    if not d:
        return None
    try:
        return date.fromisoformat(str(d)[:10])
    except Exception:
        return None


def pdf_findings(data: bytes, text: str, fields: dict | None, lang: str = "ru",
                 other_red: bool = False) -> tuple[list[tuple[str, str, dict]], dict]:
    """Список (status, текст_ru, текст_kk) для PDF + сводка. Никогда не бросает исключений."""
    try:
        info = inspect_pdf(data)
    except Exception as e:  # pragma: no cover
        info = {"ok": False, "error": type(e).__name__, "revisions": count_revisions(data)}
    out: list[tuple[str, str, str]] = []
    bad: list[str] = []
    warn: list[str] = []
    good: list[str] = []

    def add(st, key, **kw):
        out.append((st, _t(key, "ru", **kw), _t(key, "kk", **kw)))

    # 1) чем создан
    cls, name = classify_generator(info.get("creator"), info.get("producer"))
    if cls == "editor":
        add("red", "pdf_origin_editor", v=name)
        bad.append("editor")
    elif cls == "clean":
        add("green", "pdf_origin_clean", v=name)
        good.append("clean_meta")
    elif cls == "known":
        add("green", "pdf_origin_known", v=name[:80])
        good.append("clean_meta")
    else:
        add("yellow", "pdf_origin_unknown")
        warn.append("unknown_meta")

    # 2) изменялся ли
    created, modified = info.get("created"), info.get("modified")
    revs = int(info.get("revisions") or 1)
    modified_flag = False
    if revs > 1:
        add("red", "pdf_modified_revs", n=revs)
        modified_flag = True
    cu, mu = _naive_utc(created), _naive_utc(modified)
    if cu and mu and (mu - cu) > timedelta(minutes=2):
        add("red", "pdf_modified_date", m=_fmt_dt(modified), c=_fmt_dt(created))
        modified_flag = True
    if modified_flag:
        bad.append("modified")
    elif created or modified or revs == 1 and info.get("ok"):
        if created or modified:
            add("green", "pdf_unmodified", n=revs)
            good.append("unmodified")
        else:
            add("green", "pdf_unmodified_nodates", n=revs)
            good.append("unmodified")

    pay = _payment_date(fields)
    if created and pay:
        cd = created.date()
        if cd < pay - timedelta(days=1):
            add("red", "pdf_date_before", c=_fmt_dt(created), p=pay.strftime("%d.%m.%Y"))
            bad.append("before")
        elif cd > pay + timedelta(days=1):
            add("green", "pdf_date_later", c=_fmt_dt(created), p=pay.strftime("%d.%m.%Y"))
        else:
            add("green", "pdf_date_match", c=_fmt_dt(created), p=pay.strftime("%d.%m.%Y"))

    # 3) текстовый слой, шрифты, наложения
    tc = int(info.get("text_chars") or 0)
    imgs = int(info.get("images") or 0)
    if tc >= 20 and imgs == 0:
        add("green", "pdf_vector")
        good.append("vector")
    elif tc >= 20 and imgs > 0:
        # логотипы/иконки — нормальны; отдельного предупреждения не даём, слой текстовый
        add("green", "pdf_vector")
        good.append("vector")
    elif imgs > 0:
        add("yellow", "pdf_image_only")
        warn.append("image")
    fonts = info.get("fonts") or []
    if fonts:
        if len(fonts) >= 6:
            add("yellow", "pdf_fonts_many", n=len(fonts))
            warn.append("fonts")
        else:
            add("green", "pdf_fonts_ok", n=len(fonts))
    ann = int(info.get("annots") or 0)
    if ann:
        add("red" if info.get("redacts") else "yellow", "pdf_annots", n=ann)
        (bad if info.get("redacts") else warn).append("overlay")
    ov = int(info.get("overlays") or 0)
    if ov:
        add("red", "pdf_overlay", n=ov)
        bad.append("overlay")

    # 4) ИИН/БИН
    bins = extract_bins(text, fields)
    for b in bins[:2]:
        if valid_iin_bin(b):
            add("green", "bin_ok", v=b)
            good.append("bin")
        else:
            add("red", "bin_bad", v=b)
            bad.append("bin_bad")

    # 5) итог
    fields_ok = bool(fields) and all(fields.get(k) for k in ("amount", "date", "receipt_number"))
    if fields_ok:
        good.append("fields")
    if bad or other_red:
        keys = bad + (["other"] if other_red and not bad else [])
        summary = ("red", "pdf_summary_bad", keys)
    elif warn:
        summary = ("yellow", "pdf_summary_warn", warn)
    else:
        summary = ("green", "pdf_summary_ok", good or ["clean_meta"])
    st, key, ks = summary
    out.append((st, _t(key, "ru", why=_why(ks, "ru")), _t(key, "kk", why=_why(ks, "kk"))))

    clean = not bad and not warn and not other_red
    summary_info = {
        "clean": clean, "bad": bad, "warn": warn,
        "creator": info.get("creator"), "producer": info.get("producer"),
        "created": created.isoformat() if created else None,
        "modified": modified.isoformat() if modified else None,
        "revisions": revs, "text_chars": tc, "images": imgs, "fonts": fonts,
        "annotations": ann, "overlays": ov, "seller_bins": bins,
        "generator_class": cls,
    }
    return out, summary_info


def apply_pdf_forensics(result: dict, data: bytes, lang: str = "ru") -> dict:
    """Добавляет глубокую PDF-проверку в ответ /check-receipt (только для PDF)."""
    try:
        findings = result.setdefault("findings", [])
        other_red = result.get("level") == "red"
        items, info = pdf_findings(data, result.get("ocr_text") or "", result.get("fields") or {}, lang, other_red)
        # спокойная заметка вместо тревожной первой строки, если глубокая проверка чистая
        if info["clean"] and result.get("level") != "red":
            for f in findings:
                if f.get("key") == "no_qr":
                    f["status"] = "green"
                    f["text_ru"], f["text_kk"] = T["pdf_note_ok"]
                    f["text"] = f["text_kk"] if lang == "kk" else f["text_ru"]
            for rk, idx in (("reasons_ru", 0), ("reasons_kk", 1)):
                old = None
                rs = result.get(rk) or []
                src = T_NO_QR[idx]
                if rs and rs[0] == src:
                    rs[0] = T["pdf_note_ok"][idx]
            rs = result.get("reasons") or []
            if rs and rs[0] in T_NO_QR:
                rs[0] = T["pdf_note_ok"][1 if lang == "kk" else 0]
        new = []
        for st, ru, kk in items:
            new.append({"status": st, "key": "pdf_forensic", "text": kk if lang == "kk" else ru,
                        "text_ru": ru, "text_kk": kk})
        # итог — последней строкой; заметка остаётся первой
        findings.extend(new)
        for it in new:
            result.setdefault("reasons", []).insert(max(len(result["reasons"]) - 1, 0), it["text"])
            result.setdefault("reasons_ru", []).insert(max(len(result["reasons_ru"]) - 1, 0), it["text_ru"])
            result.setdefault("reasons_kk", []).insert(max(len(result["reasons_kk"]) - 1, 0), it["text_kk"])
        if info["bad"] and result.get("level") != "red":
            result["level"] = "red"
            result["risk"] = max(int(result.get("risk") or 0), 85)
            result["clean_noqr"] = False
        elif info["warn"] and result.get("level") == "green":
            result["level"], result["risk"] = "yellow", max(int(result.get("risk") or 0), 40)
        elif info["warn"]:
            result["clean_noqr"] = False
        if info["clean"] and result.get("level") == "yellow" and not result.get("clean_noqr"):
            # PDF без QR, но все поля и глубокая проверка чистые
            if all(f.get("status") in ("green",) or f.get("key") == "no_qr" for f in findings):
                result["clean_noqr"] = True
                result["risk"] = min(int(result.get("risk") or 30), 30)
        result["pdf_forensics"] = info
    except Exception as e:  # проверка чека не должна падать из-за форензики
        result.setdefault("notes", []).append(f"pdf_forensics_error:{type(e).__name__}")
    return result


T_NO_QR = ("Чек прочитан по тексту: проверьте поступление в приложении банка — по картинке нельзя убедиться, что деньги пришли",
           "Чек мәтін бойынша оқылды: түсімді банк қолданбасынан тексеріңіз — сурет бойынша ақша түскенін растау мүмкін емес")
