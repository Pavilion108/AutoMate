#!/usr/bin/env python3
"""daily_work_notes.py

Build timesheet-ready daily notes from the files you opened.

    python daily_work_notes.py                 # Windows Recent (shell:recent)
    python daily_work_notes.py --since 31      # last 31 days
    python daily_work_notes.py --trace trace.csv   # merge a trace export
    python daily_work_notes.py --scan "D:\\Work"  # optional: folders by date

Reads ONLY the Recent shortcuts (what you opened, and when) and keeps only
Excel/CSV, Word, PowerPoint, PDF, HTML and .py files. File names and folder
locations build the notes; .py comment lines add extra context. Nothing else
is opened or read.

Outputs (in the current folder):
    notes.json          {"dd/mm/YYYY": "short line"}  - no client name, no tech words
    work_log.xlsx       Date | Day | Client | Timesheet note | Hours | Evidence
                        (work_log.csv if openpyxl is not installed)
    trace_enriched.csv  timestamp, full path, context_notes - upload this to
                        the pipeline; context_notes carries .py comments only.

Runs on plain Python 3.8+.
"""

import argparse
import csv
import json
import os
import re
import sys
from collections import Counter, defaultdict
from datetime import datetime, date, timedelta
from urllib.parse import unquote, urlparse

CLIENT_ALIASES = {
    "aurion": "AurionPro",
    "aurionpro": "AurionPro",
    "aurion pro": "AurionPro",
    "bharatgen": "BharatGen",
    "bharat gen": "BharatGen",
    "estquire": "ESTQUIRE",
    "estquire project": "ESTQUIRE",
    "lila": "Lila",
    "lila pvt ltd": "Lila",
    "sp shah": "SP Shah",
    "spshah": "SP Shah",
}

NOISE_SEGMENTS = {
    "users", "desktop", "documents", "downloads", "pictures", "videos", "music",
    "onedrive", "dropbox", "google drive", "appdata", "programdata", "program files",
    "work", "working", "workings", "files", "file", "data", "docs", "docx", "misc",
    "new folder", "temp", "tmp", "output", "outputs", "final", "backup", "backups",
    "old", "archive", "copy", "draft", "test", "testing", "excel", "sheets",
    "audit", "gst", "gstr", "tds", "tax", "income tax", "reports", "report",
    "mis", "bank", "invoice", "invoices", "payroll", "masters", "compliance",
    "tally", "qb", "quickbooks", "q1", "q2", "q3", "q4",
    "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
}

TECH_WORDS = {
    "python", "py", "script", "scripts", "automation", "automate", "automated",
    "macro", "vba", "excel", "xlsx", "xls", "xlsm", "csv", "output", "outputs",
    "tmp", "temp", "pyc", "ipynb",
}

NOISE_EXTS = {
    ".tmp", ".log", ".lnk", ".ini", ".dll", ".exe", ".sys", ".bak", ".old",
    ".pyc", ".db", ".dat", ".cache",
}

OWN_OUTPUTS = {"notes.json", "work_log.xlsx", "work_log.csv", "trace_enriched.csv"}

EXCEL_EXTS = {".xlsx", ".xls", ".xlsm", ".xlsb", ".csv"}
WORD_EXTS = {".doc", ".docx"}
SLIDES_EXTS = {".ppt", ".pptx"}
PDF_EXTS = {".pdf"}
HTML_EXTS = {".html", ".htm"}
CODE_EXTS = {".py"}
FOCUS_EXTS = EXCEL_EXTS | WORD_EXTS | SLIDES_EXTS | PDF_EXTS | HTML_EXTS | CODE_EXTS


def is_focus(path):
    return os.path.splitext(path)[1].lower() in FOCUS_EXTS

SKIP_DIRS = {
    ".git", ".svn", "node_modules", "__pycache__", ".venv", "venv", "env",
    "site-packages", "AppData", "Windows", "Program Files", "Program Files (x86)",
    "$Recycle.Bin", "System Volume Information", ".cache", ".idea", ".vscode",
    "dist", "build", ".tmp", "temp", "Temp",
}

THEMES = [
    ("GST workings", ["gst", "gstr", "gstr1", "gstr2", "gstr3b", "gstin"]),
    ("TDS workings", ["tds", "26q", "24q", "form16", "form16a"]),
    ("Bank reconciliation", ["bank", "bankstmt", "bankstatement"]),
    ("Payroll processing", ["payroll", "salary", "salaries", "attendance", "wages"]),
    ("Invoice processing", ["invoice", "invoices", "billing", "bill", "bills", "purchase", "sales"]),
    ("Compliance support", ["compliance", "notice", "returns", "return", "filing", "roc", "mca"]),
    ("Reconciliation", ["recon", "reconcile", "reconciliation", "matching"]),
    ("Audit support", ["audit", "sample", "sampling", "testing"]),
    ("Vouching and ledger review", ["ledger", "voucher", "vouching"]),
    ("Bookkeeping", ["bookkeeping", "books", "entry", "entries", "posting", "journal"]),
    ("Report preparation", ["mis", "report", "reports", "summary", "dashboard"]),
    ("Data preparation", ["data", "import", "upload", "master", "masters", "mapping"]),
]

DEFAULT_CLIENT = ""
MAX_NOTE_WORDS = 12
HOURS_POLICY = {0: 8.5, 1: 8.5, 2: 8.5, 3: 8.5, 4: 8.5, 5: 7.0, 6: None}

DATE_FORMATS = [
    "%d/%m/%Y %H:%M:%S", "%d/%m/%Y %H:%M", "%d/%m/%Y",
    "%d-%m-%Y %H:%M:%S", "%d-%m-%Y %H:%M", "%d-%m-%Y",
    "%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d",
    "%Y/%m/%d %H:%M:%S", "%Y/%m/%d %H:%M", "%Y/%m/%d",
    "%Y-%m-%dT%H:%M:%S.%f", "%Y-%m-%dT%H:%M:%S", "%Y-%m-%dT%H:%M",
    "%d/%m/%y", "%d-%m-%y",
    "%d %b %Y", "%d-%b-%Y", "%d/%b/%Y", "%d %B %Y",
    "%d %b %y", "%d-%b-%y",
    "%b %d, %Y", "%B %d, %Y",
]

ALIAS_NORM = {}
for _key, _value in CLIENT_ALIASES.items():
    ALIAS_NORM[re.sub(r"[^a-z0-9]", "", _key.lower())] = _value


def normalize(value):
    return re.sub(r"\s+", " ", str(value)).strip()


def parse_date(value):
    if isinstance(value, datetime):
        return value.date()
    if isinstance(value, date):
        return value
    if isinstance(value, (int, float)):
        if 20000 <= value <= 80000:
            return (datetime(1899, 12, 30) + timedelta(days=float(value))).date()
        return None
    text = normalize(value)
    if not text:
        return None
    iso = text.replace("Z", "+00:00")
    if "T" in iso or re.match(r"^\d{4}-\d{2}-\d{2}", iso):
        try:
            return datetime.fromisoformat(iso).date()
        except ValueError:
            pass
    for fmt in DATE_FORMATS:
        try:
            return datetime.strptime(text, fmt).date()
        except ValueError:
            continue
    if re.fullmatch(r"\d{5}(\.\d+)?", text):
        serial = float(text)
        if 20000 <= serial <= 80000:
            return (datetime(1899, 12, 30) + timedelta(days=serial)).date()
    return None


def looks_like_path(text):
    return ("\\" in text or "/" in text or
            re.search(r"\.[A-Za-z0-9]{1,5}$", text or "") is not None)


def basename(text):
    parts = [part for part in re.split(r"[\\/]+", text) if part]
    return parts[-1] if parts else text


def word_tokens(text):
    return [word for word in re.split(r"[^a-z0-9]+", text.lower()) if word]


LOCATION_NOISE = {"users", "desktop", "documents", "downloads", "onedrive",
                  "google drive", "appdata", "program files", "programdata",
                  "my drive"}


def short_location(text, depth=2):
    parts = [part for part in re.split(r"[\\/]+", text) if part]
    if parts and re.fullmatch(r"[A-Za-z]:", parts[0]):
        parts = parts[1:]
    if not parts:
        return text
    tail = parts[:-1][-depth:]
    while tail and tail[0].lower() in LOCATION_NOISE:
        tail.pop(0)
    return "/".join(tail + [parts[-1]])


def evidence_name(text):
    name = basename(text)
    if os.path.splitext(name)[1].lower() in NOISE_EXTS:
        return ""
    stem = os.path.splitext(name)[0]
    kept = []
    for word in re.split(r"[^A-Za-z0-9]+", stem):
        if not word:
            continue
        low = word.lower()
        if low in TECH_WORDS:
            continue
        if low.isdigit() and len(low) > 2 and low not in ("26q", "24q"):
            continue
        kept.append(word)
    display = normalize(" ".join(kept))
    if not display or re.fullmatch(r"[\d\s]+", display):
        return ""
    words = display.split()
    if len(words) > 8:
        display = " ".join(words[:8])
    return display


def clean_segment(segment):
    seg = normalize(segment)
    low = seg.lower()
    if len(seg) < 3:
        return ""
    if low in NOISE_SEGMENTS:
        return ""
    first = low.split()[0] if low.split() else ""
    if first in NOISE_SEGMENTS or first in TECH_WORDS:
        return ""
    if low.startswith(("onedrive", "dropbox", "google drive", "appdata")):
        return ""
    if re.fullmatch(r"[\d\s\-_.]+", seg):
        return ""
    return seg.title() if seg.islower() else seg


def path_candidates(path):
    parts = [part for part in re.split(r"[\\/]+", path) if part]
    if parts and re.fullmatch(r"[A-Za-z]:", parts[0]):
        parts = parts[1:]
    segments = parts[:-1]
    candidates = []
    skip_next = False
    for seg in segments:
        if skip_next:
            skip_next = False
            continue
        if seg.lower() == "users":
            skip_next = True
            continue
        cleaned = clean_segment(seg)
        if cleaned:
            candidates.append(cleaned)
    return candidates


def theme_hits(tokens):
    hits = Counter()
    for label, keywords in THEMES:
        for token in tokens:
            matched = False
            for keyword in keywords:
                if token == keyword or (len(keyword) >= 4 and token.startswith(keyword)):
                    matched = True
                    break
            if matched:
                hits[label] += 1
                break
    return hits


def read_json_rows(data):
    rows = []
    if isinstance(data, list):
        for item in data:
            if isinstance(item, dict):
                rows.append(list(item.values()))
            elif isinstance(item, (list, tuple)):
                rows.append(list(item))
            else:
                rows.append([item])
    elif isinstance(data, dict):
        for key, value in data.items():
            if isinstance(value, (list, tuple)):
                rows.append([key] + list(value))
            else:
                rows.append([key, value])
    return rows


def read_trace(path):
    ext = os.path.splitext(path)[1].lower()
    if ext in (".xlsx", ".xlsm"):
        try:
            from openpyxl import load_workbook
        except ImportError:
            sys.exit("openpyxl is required for .xlsx traces: pip install openpyxl")
        workbook = load_workbook(path, read_only=True, data_only=True)
        rows = []
        for sheet in workbook.worksheets:
            for row in sheet.iter_rows(values_only=True):
                rows.append(list(row))
        return rows
    if ext == ".json":
        with open(path, encoding="utf-8-sig") as handle:
            return read_json_rows(json.load(handle))
    with open(path, encoding="utf-8-sig", errors="ignore") as handle:
        text = handle.read()
    lines = [line for line in text.splitlines() if line.strip()]
    if not lines:
        return []
    delimiter = ","
    try:
        delimiter = csv.Sniffer().sniff("\n".join(lines[:20]), delimiters=",\t;|").delimiter
    except Exception:
        pass
    return list(csv.reader(lines, delimiter=delimiter))


def scan_rows(roots, since_days, max_files=200000):
    cutoff = (datetime.now() - timedelta(days=since_days)).timestamp()
    rows = []
    for root in roots:
        for dirpath, dirnames, filenames in os.walk(root):
            dirnames[:] = [name for name in dirnames
                           if name not in SKIP_DIRS and not name.startswith(".")]
            for name in filenames:
                if name.lower() in OWN_OUTPUTS:
                    continue
                if os.path.splitext(name)[1].lower() in NOISE_EXTS:
                    continue
                if not is_focus(name):
                    continue
                path = os.path.join(dirpath, name)
                if len(rows) % 250 == 0 and len(rows):
                    print(f"  scanned {len(rows)} files...")
                try:
                    stamp = os.path.getmtime(path)
                except OSError:
                    continue
                if stamp < cutoff:
                    continue
                rows.append([datetime.fromtimestamp(stamp)
                             .strftime("%d/%m/%Y %H:%M:%S"), path])
                if len(rows) >= max_files:
                    return rows
    return rows


def lnk_target(data):
    best = ""
    for text in (data.decode("latin-1", "ignore"), data.decode("utf-16-le", "ignore")):
        for match in re.findall(r"[A-Za-z]:\\[^\"<>|\x00-\x1f]{3,260}\.[A-Za-z0-9]{1,6}", text):
            if len(match) > len(best):
                best = match
    return best


def recent_rows(since_days):
    cutoff = datetime.now() - timedelta(days=since_days)
    rows = []
    candidates = []
    appdata = os.environ.get("APPDATA")
    if appdata:
        candidates.append(os.path.join(appdata, "Microsoft", "Windows", "Recent"))
    candidates.append(os.path.join(os.path.expanduser("~"), ".local", "share",
                                   "recently-used.xbel"))
    for path in candidates:
        if os.path.isdir(path):
            try:
                names = os.listdir(path)
            except OSError:
                continue
            for name in names:
                if not name.lower().endswith(".lnk"):
                    continue
                full = os.path.join(path, name)
                try:
                    when = datetime.fromtimestamp(os.path.getmtime(full))
                except OSError:
                    continue
                if when < cutoff:
                    continue
                try:
                    with open(full, "rb") as handle:
                        data = handle.read()
                except OSError:
                    data = b""
                target = lnk_target(data) or os.path.splitext(name)[0]
                if not is_focus(target):
                    continue
                rows.append([when.strftime("%d/%m/%Y %H:%M:%S"), target])
        elif path.endswith(".xbel"):
            try:
                import xml.etree.ElementTree as ET
                tree = ET.parse(path)
            except Exception:
                continue
            for bookmark in tree.iter("bookmark"):
                href = bookmark.get("href") or ""
                modified = bookmark.get("modified") or bookmark.get("visited") or ""
                if not href.startswith("file://"):
                    continue
                try:
                    when = datetime.strptime(modified[:19], "%Y-%m-%dT%H:%M:%S")
                except ValueError:
                    continue
                if when < cutoff:
                    continue
                target = unquote(urlparse(href).path)
                if not is_focus(target):
                    continue
                rows.append([when.strftime("%d/%m/%Y %H:%M:%S"), target])
    unique = {}
    for row in rows:
        unique.setdefault((row[0][:10], row[1].lower()), row)
    return list(unique.values())


def extract_code_notes(path, limit=500):
    try:
        if os.path.getsize(path) > 2_000_000:
            return ""
        with open(path, encoding="utf-8", errors="ignore") as handle:
            text = handle.read()
    except OSError:
        return ""
    collected = []
    in_doc = False
    for raw in text.splitlines()[:150]:
        line = raw.strip()
        if not line or line.startswith("#!"):
            continue
        quote = None
        for candidate in ('"""', "'''"):
            if candidate in line:
                quote = candidate
                break
        if quote:
            content = line.replace(quote, "").strip()
            if line.count(quote) >= 2:
                if content:
                    collected.append(content)
            else:
                in_doc = not in_doc
                if content:
                    collected.append(content)
        elif in_doc:
            collected.append(line)
        elif line.startswith("#"):
            snippet = line.lstrip("#").strip()
            if snippet:
                collected.append(snippet)
        if len(" ".join(collected)) >= limit:
            break
    return normalize(" ".join(collected))[:limit]


def content_notes(path, limit=500):
    if os.path.splitext(path)[1].lower() != ".py":
        return ""
    return extract_code_notes(path, limit)


def write_enriched(rows, out_path, cache=None, enabled=True):
    cache = cache if cache is not None else {}
    out = [["timestamp", "path", "context_notes"]]
    done = 0
    for row in rows:
        stamp = normalize(row[0]) if row else ""
        path = normalize(row[1]) if len(row) > 1 else ""
        key = path.lower()
        if key in cache:
            snippet = cache[key]
        elif enabled and is_focus(path) and os.path.isfile(path):
            snippet = content_notes(path)
            cache[key] = snippet
        else:
            snippet = ""
        out.append([stamp, path, snippet])
        if snippet:
            done += 1
            if done % 25 == 0:
                print(f"  context {done} files...")
    print(f"Context notes: {done} files")
    with open(out_path, "w", newline="", encoding="utf-8-sig") as handle:
        csv.writer(handle).writerows(out)
    return out_path


def build_days(rows):
    days = defaultdict(lambda: {"items": {}, "texts": [], "tokens": []})
    last_day = None
    for row in rows:
        if not row:
            continue
        day = None
        for cell in row:
            day = parse_date(cell)
            if day:
                break
        texts = []
        for cell in row:
            text = normalize(cell)
            if len(text) < 3 or parse_date(text):
                continue
            if text.replace(".", "", 1).isdigit():
                continue
            texts.append(text)
        if not texts:
            continue
        if day is None:
            day = last_day
        else:
            last_day = day
        if day is None:
            continue
        days[day]["texts"].extend(texts)
        for text in texts:
            if not looks_like_path(text):
                continue
            display = evidence_name(text)
            if not display:
                continue
            days[day]["items"].setdefault(text.lower(),
                                          {"display": display, "path": text,
                                           "location": short_location(text)})
        for text in texts:
            if looks_like_path(text):
                continue
            days[day]["tokens"].extend(
                token for token in word_tokens(text) if token not in TECH_WORDS)
    return days


def day_client(record, presence):
    alias_best = None
    alias_len = 0
    for text in record["texts"]:
        normalized = re.sub(r"[^a-z0-9]", "", text.lower())
        for alias, display in ALIAS_NORM.items():
            if alias in normalized and len(alias) > alias_len:
                alias_best = display
                alias_len = len(alias)
    if alias_best:
        return alias_best

    scores = {}
    for item in record["items"].values():
        counts = Counter()
        for depth, candidate in enumerate(path_candidates(item["path"])):
            counts[(candidate, depth)] += 1
        for (candidate, depth), count in counts.items():
            key = re.sub(r"[^a-z0-9]", "", candidate.lower())
            display = ALIAS_NORM.get(key, candidate)
            entry = scores.setdefault(key, {"display": display, "count": 0, "depth": 0})
            entry["count"] = max(entry["count"], count)
            entry["depth"] = max(entry["depth"], depth)
            entry["presence"] = presence.get(key, 0)
    if not scores:
        return DEFAULT_CLIENT
    best = max(scores.values(),
               key=lambda entry: (entry["depth"], entry["count"],
                                  entry.get("presence", 0), len(entry["display"])))
    return best["display"]


def day_theme(record):
    hits = Counter()
    for item in record["items"].values():
        tokens = [token for token in word_tokens(item["path"]) if token not in TECH_WORDS]
        for label, count in theme_hits(tokens).items():
            hits[label] += min(count, 1)
    extra = record.get("tokens", [])
    if extra:
        for label, count in theme_hits(extra).items():
            hits[label] += min(count, 1)
    if not hits:
        return None, None
    order = {label: index for index, (label, _) in enumerate(THEMES)}
    ranked = sorted(hits.items(), key=lambda pair: (-pair[1], order.get(pair[0], 99)))
    first_label, first_hits = ranked[0]
    second_label = None
    if len(ranked) > 1:
        second_label, second_hits = ranked[1]
        if second_hits < 2 or second_hits * 2 < first_hits:
            second_label = None
    return first_label, second_label


def build_note(first, second):
    if not first:
        return ""
    note = first
    if second:
        existing = {word for word in re.findall(r"[a-z0-9]+", first.lower())}
        extra = {word for word in re.findall(r"[a-z0-9]+", second.lower())}
        if not extra.issubset(existing):
            note = f"{first}, {second[0].lower() + second[1:]}"
    words = note.split()
    if len(words) > MAX_NOTE_WORDS:
        note = " ".join(words[:MAX_NOTE_WORDS])
    return note


def write_excel(path, rows):
    try:
        from openpyxl import Workbook
        from openpyxl.styles import Font
        from openpyxl.utils import get_column_letter
    except ImportError:
        csv_path = os.path.splitext(path)[0] + ".csv"
        with open(csv_path, "w", newline="", encoding="utf-8-sig") as handle:
            writer = csv.writer(handle)
            writer.writerow(["Date", "Day", "Client", "Timesheet note", "Hours", "Evidence"])
            writer.writerows(rows)
        return csv_path
    workbook = Workbook()
    sheet = workbook.active
    sheet.title = "Daily Log"
    sheet.append(["Date", "Day", "Client", "Timesheet note", "Hours", "Evidence"])
    for cell in sheet[1]:
        cell.font = Font(bold=True)
    for row in rows:
        sheet.append(row)
    for index, width in enumerate([12, 10, 20, 55, 7, 60], start=1):
        sheet.column_dimensions[get_column_letter(index)].width = width
    for row in sheet.iter_rows(min_row=2, min_col=5, max_col=5):
        for cell in row:
            if isinstance(cell.value, (int, float)):
                cell.number_format = "0.0"
    sheet.freeze_panes = "A2"
    workbook.save(path)
    return path


def main():
    parser = argparse.ArgumentParser(description="Daily work notes from history or a trace file")
    parser.add_argument("--trace", help="trace file (csv, txt, json, xlsx)")
    parser.add_argument("--scan", nargs="*", help="folders to scan by file modification date")
    parser.add_argument("--since", type=int, default=45, help="history window in days (default 45)")
    parser.add_argument("--out-dir", help="output folder (default: trace folder or current dir)")
    parser.add_argument("--month", help="only this month, e.g. 10/2026")
    parser.add_argument("--no-recent", action="store_true",
                        help="skip recently opened files (shell:recent)")
    parser.add_argument("--enrich", action="store_true",
                        help="also write trace_enriched.csv when using --trace")
    parser.add_argument("--enrich-out", help="path for the enriched trace")
    parser.add_argument("--no-content", action="store_true",
                        help="skip reading file contents (fast, path-only notes)")
    args = parser.parse_args()

    scan_mode = False
    recent_mode = False
    trace_path = None
    rows = []
    if args.trace:
        if not os.path.isfile(args.trace):
            sys.exit(f"Trace not found: {args.trace}")
        trace_path = args.trace
        print(f"Trace  : {trace_path}")
        rows = read_trace(trace_path)
    elif args.scan:
        roots = args.scan
        print(f"Scanning: {', '.join(roots)} (last {args.since} days)")
        rows = scan_rows(roots, args.since)
        scan_mode = True
    else:
        print(f"Source : Windows Recent / shell:recent (last {args.since} days)")
        recent_mode = True

    if not args.no_recent:
        extra = recent_rows(args.since)
        print(f"Recent : {len(extra)} opened files")
        rows.extend(extra)

    out_dir = args.out_dir or (os.path.dirname(os.path.abspath(trace_path))
                               if trace_path else os.getcwd())
    os.makedirs(out_dir, exist_ok=True)

    month_filter = None
    if args.month:
        try:
            month_filter = datetime.strptime(args.month, "%m/%Y").date()
        except ValueError:
            sys.exit("--month must look like 10/2026")

    days = build_days(rows)
    if month_filter:
        days = {day: record for day, record in days.items()
                if day.month == month_filter.month and day.year == month_filter.year}
    if not days:
        print(f"Rows read: {len(rows)}")
        for row in rows[:5]:
            print("  sample:", row)
        sys.exit("No opened files found. Try --since 90, or pass --scan FOLDER "
                 "if Recent history was cleared.")

    content_cache = {}
    budget = 0 if args.no_content else 400
    read_count = 0
    for record in days.values():
        for item in list(record["items"].values()):
            item_path = item["path"]
            key = item_path.lower()
            if key not in content_cache:
                if budget > 0 and os.path.isfile(item_path):
                    content_cache[key] = content_notes(item_path, 400)
                    budget -= 1
                    read_count += 1
                    if read_count % 25 == 0:
                        print(f"Reading: {read_count} files...")
                else:
                    content_cache[key] = ""
            snippet = content_cache[key]
            if snippet:
                record["tokens"].extend(
                    token for token in word_tokens(snippet) if token not in TECH_WORDS)

    presence = Counter()
    for record in days.values():
        seen = set()
        for item in record["items"].values():
            for candidate in path_candidates(item["path"]):
                seen.add(re.sub(r"[^a-z0-9]", "", candidate.lower()))
        for key in seen:
            presence[key] += 1

    notes = {}
    table = []
    for day in sorted(days):
        record = days[day]
        client = day_client(record, presence)
        first, second = day_theme(record)
        note = build_note(first, second)
        if note:
            notes[day.strftime("%d/%m/%Y")] = note
        evidence = [item.get("location") or item["display"]
                    for item in record["items"].values()][:4]
        hours = HOURS_POLICY.get(day.weekday())
        table.append([
            day.strftime("%d/%m/%Y"),
            day.strftime("%a"),
            client,
            note or "(no clear evidence)",
            hours if hours is not None else "",
            "; ".join(evidence),
        ])

    notes_path = os.path.join(out_dir, "notes.json")
    with open(notes_path, "w", encoding="utf-8") as handle:
        json.dump(notes, handle, indent=1, ensure_ascii=False)
    log_path = write_excel(os.path.join(out_dir, "work_log.xlsx"), table)

    print(f"Days  : {len(days)} | Notes: {len(notes)} | Rows: {len(rows)}")
    for row in table:
        print(f"{row[0]} {row[1]} | {row[2] or '-'} | {row[3]} | {row[4]}h")
    if scan_mode or recent_mode or args.enrich:
        enriched_path = args.enrich_out or os.path.join(out_dir, "trace_enriched.csv")
        write_enriched(rows, enriched_path, content_cache, enabled=not args.no_content)
        print(f"enriched   -> {enriched_path}")
    print(f"notes.json -> {notes_path}")
    print(f"log        -> {log_path}")


if __name__ == "__main__":
    main()
