"""Restricted employee-side report downloads. Never use a filename provided by the site."""
import csv
import hashlib
import io
import os
from pathlib import Path
import re
import unicodedata
from xml.etree import ElementTree
import zipfile

from .crew_read import _SECRET

MAX_BYTES = 2 * 1024 * 1024
TYPES = {"xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
         "csv": "text/csv", "pdf": "application/pdf"}
_UNSAFE_PART = re.compile(r"(?i)vba|macro|activeX|external|oleobject|customui|javascript|activex|embeddings")
_CELL = re.compile(r"[A-Z]{1,3}[1-9]\d{0,6}")
_UNSAFE_PDF = {"AA", "A", "AcroForm", "XFA", "OpenAction", "EmbeddedFiles", "EmbeddedFile", "JavaScript",
               "JS", "Launch", "RichMedia", "URI", "Filespec", "SubmitForm", "Annot", "Annots", "Action", "Sound",
               "Movie", "GoToR", "GoToE", "Named", "ImportData", "Collection", "3D", "ObjStm"}


def _csv(data):
    try:
        text = data.decode("utf-8-sig")
    except UnicodeError:
        text = data.decode("gb18030")
    if not text or "\0" in text or text.lstrip().startswith("<"):
        raise ValueError()
    lines = []
    saved = io.StringIO(newline="")
    writer = csv.writer(saved, quoting=csv.QUOTE_ALL)
    count = None
    for row in csv.reader(io.StringIO(text, newline=""), strict=True):
        if not row:
            continue
        if count is None:
            count = len(row)
        if len(row) != count or not 1 <= count <= 100 or len(lines) >= 20000:
            raise ValueError()
        for cell in row:
            s = unicodedata.normalize("NFKC", cell).strip()
            if s.startswith(("=", "+", "-", "@")) and not re.fullmatch(r"[+-]\d{1,16}(?:\.\d+)?%?", s):
                raise ValueError()
        lines.append("\t".join(row))
        writer.writerow(row)
    return saved.getvalue().encode("utf-8-sig"), "\n".join(lines)


def _xml(raw):
    # Force UTF-8 before inspecting declarations, including when the input used an XML encoding alias.
    text = raw.decode("utf-8-sig")
    if "\0" in text or "<!" in text.upper() or _UNSAFE_PART.search(text[:500]):
        raise ValueError()
    return ElementTree.fromstring(text)


def _xlsx(data):
    strings, sheets, lines = [], {}, []
    with zipfile.ZipFile(io.BytesIO(data)) as book:
        members = book.infolist()
        if (len(members) > 128 or len({m.filename.lower() for m in members}) != len(members)
                or sum(m.file_size for m in members) > 12_000_000 or not data.startswith(b"PK\x03\x04")):
            raise ValueError()
        for part in members:
            name = part.filename
            if not re.fullmatch(r"\[Content_Types\]\.xml|_rels/\.rels|docProps/(?:app|core)\.xml|"
                                r"xl/(?:worksheets/sheet\d+\.xml|_rels/workbook\.xml\.rels|"
                                r"theme/theme\d+\.xml|(?:styles|workbook|sharedStrings)\.xml)", name):
                raise ValueError()
            root = _xml(book.read(part))
            for elem in root.iter():
                tag = elem.tag.split("}")[-1]
                if tag in {"f","formula","definedName","hyperlink","externalReference","oleObject","connection",
                           "control","dataValidation","legacyDrawing","ddeLink"}:
                    raise ValueError()
                if tag=="Relationship" and (elem.get("TargetMode","Internal")!="Internal" or
                        not re.fullmatch(r"/?[a-zA-Z0-9_/.-]+\.xml",elem.get("Target","")) or
                        ".." in elem.get("Target","") or "//" in elem.get("Target","") or
                        _UNSAFE_PART.search(elem.get("Type",""))):
                    raise ValueError()
                if (elem.get("hidden") in ("1","true") or elem.get("state","visible") != "visible"
                        or _UNSAFE_PART.search(elem.get("ContentType",""))):
                    raise ValueError()
            if name == "xl/sharedStrings.xml":
                strings = ["".join(s.itertext()) for s in root.findall("{*}si")]
            if name.startswith("xl/worksheets/"):
                sheets[name] = root
        if not {"[Content_Types].xml","xl/workbook.xml","_rels/.rels","xl/_rels/workbook.xml.rels"}.issubset(book.namelist()):
            raise ValueError()
    for name, sheet in sorted(sheets.items()):
        for row in sheet.iterfind(".//{*}row"):
            cells = []
            for cell in row.findall("{*}c"):
                ref = cell.get("r","")
                if not _CELL.fullmatch(ref):
                    raise ValueError()
                value = cell.findtext("{*}v", "")
                if cell.get("t")=="s":
                    if not value.isdecimal():
                        raise ValueError()
                    value = strings[int(value)]
                elif cell.get("t")=="inlineStr":
                    value = "".join(t.text or "" for t in cell.iterfind(".//{*}t"))
                if value:
                    cells.append(ref+" "+value)
            if cells:
                lines.append("\t".join(cells))
    return data, "\n".join(lines)


def _pdf(data):
    from pypdf import PdfReader
    from pypdf.generic import DictionaryObject, ArrayObject, NameObject, IndirectObject, StreamObject
    if not data.startswith(b"%PDF-") or not data.rstrip().endswith(b"%%EOF") or data.count(b"startxref") != 1:
        raise ValueError()
    doc = PdfReader(io.BytesIO(data), strict=True)
    if doc.is_encrypted or doc.xref_objStm or sum(map(len, doc.xref.values()))>2000:
        raise ValueError()
    def check(value, depth=0):
        if depth>32:
            raise ValueError()
        if isinstance(value, NameObject) and str(value)[1:] in _UNSAFE_PDF:
            raise ValueError()
        if isinstance(value, DictionaryObject):
            for k,v in value.items():
                check(k, depth+1)
                check(v, depth+1)
        elif isinstance(value, ArrayObject):
            for child in value:
                check(child, depth+1)
    # Inspect indirect dictionaries (including escaped PDF names) before extracting text.
    total = 0
    for generation, objects in doc.xref.items():
        for number in objects:
            if not number or doc.xref_free_entry.get(generation,{}).get(number):
                continue
            obj = doc.get_object(IndirectObject(number,generation,doc))
            check(obj)
            if isinstance(obj, StreamObject):
                filters = obj.get("/Filter", [])
                if not isinstance(filters, list):
                    filters = [filters]
                if (any(str(f) not in {"/FlateDecode","/ASCII85Decode"} for f in filters)
                        or len(filters)>2 or "/DecodeParms" in obj or "/F" in obj):
                    raise ValueError()
                total += len(obj.get_data())
                if total>8_000_000:
                    raise ValueError()
    if not 1 <= len(doc.pages) <= 80:
        raise ValueError()
    return data, "\n".join(page.extract_text() for page in doc.pages)


def validate_report(extension, data):
    if not isinstance(data,bytes) or not 0 < len(data) <= MAX_BYTES:
        raise ValueError()
    saved, text = {"csv":_csv, "xlsx":_xlsx, "pdf":_pdf}[extension](data)
    if not text.strip() or _SECRET.search(text) or re.search(r"(?i)绝密|禁止外传|仅限本人|(?:gh[pousr]_|github_pat_|sk-)[\w-]{10,}",text) or any(unicodedata.category(c) in {"Cf","Cs","Cc"}
                                                       and c not in "\n\t\r" for c in text):
        raise ValueError()
    return saved, text.replace("\r","").strip()


def save_report(extension, data, text):
    directory = Path.home()/"Downloads"/"Databuddy"
    if directory.is_symlink() or directory.parent.is_symlink() or extension not in TYPES:
        raise ValueError()
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    name = "report-"+hashlib.sha256(data).hexdigest()[:20]+"."+extension
    target = directory/name
    try:
        fd = os.open(target, os.O_CREAT | os.O_WRONLY | os.O_EXCL | getattr(os,"O_BINARY",0), 0o600)
    except FileExistsError:
        if target.is_symlink() or target.stat().st_size != len(data) or target.read_bytes()!=data:
            raise ValueError()
    else:
        try:
            with os.fdopen(fd,"wb") as out:
                out.write(data)
                out.flush()
                os.fsync(out.fileno())
        except BaseException:
            target.unlink(missing_ok=True)
            raise
    excerpt = text.encode("utf-16-le")[:5500].decode("utf-16-le",errors="ignore")
    suffix = "\n（仅为部分摘录，不可推断全量数据）" if text!=excerpt else ""
    return "已保存至本机 Downloads/Databuddy/"+name+"\n"+excerpt+suffix
