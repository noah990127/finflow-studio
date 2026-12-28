"""Passive office documents on the employee's device. No macros, external data or document launch."""
import csv
import hashlib
import io
import os
from pathlib import Path
import posixpath
import re
import stat
import struct
import unicodedata
from xml.parsers import expat
import zipfile

from .crew_read import _SECRET

MAX_BYTES = 64 * 1024 * 1024
CHUNK = 256 * 1024
MAX_EXPANDED = 192 * 1024 * 1024
MAX_EXCERPT = 2700  # UTF-16 code units, separately bounded from the local file.
TYPES = {"xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
         "docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
         "pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
         "csv": "text/csv", "pdf": "application/pdf"}
_PRIVATE = re.compile(r"(?i)绝密|禁止外传|仅限本人|私钥|身份证号|银行卡号|账号密码|机密文件|个人隐私|"
                      r"(?:gh[pousr]_|github_pat_|sk-)[\w-]{10,}|\b(?:\d[ -]?){16,19}\b|"
                      r"-----BEGIN\s|(?:api|access|private)[-_ ]?key|passwd|confidential|credential|"
                      r"工资表|薪资|护照号|私密文件|涉密|内部绝密|(?:^|\D)1[3-9][0-9]{9}(?![0-9])")
_UNSAFE_PART = re.compile(r"(?i)vba|macro|activeX|external|oleobject|customui|javascript|embeddings|attachedtemplate|"
                          r"hyperlink|webextension|controlproperties|/package$|linkeddata|/externalLink")
_UNSAFE_TAGS = frozenset("f formula formula1 formula2 hyperlink hlinkclick hlinkhover externalreference oleobject "
                         "connection control datavalidation legacydrawing ddelink ddeitem altchunk object fldsimple "
                         "fldchar instrtext attachedtemplate movie audiofile videofile oleobjects script webextension "
                         "scriptlink action".split())
_CELL = re.compile(r"[A-Z]{1,3}[1-9]\d{0,6}")
_FILTER = re.compile(r"(?:'[^!\[\]\r\n]{1,65}'|[\w.]{1,31})!\$[A-Z]{1,3}\$\d{1,7}:\$[A-Z]{1,3}\$\d{1,7}")
_UNSAFE_PDF = {"AA", "A", "AcroForm", "XFA", "OpenAction", "EmbeddedFiles", "EmbeddedFile", "JavaScript",
               "JS", "Launch", "RichMedia", "URI", "Filespec", "SubmitForm", "Annot", "Annots", "Action", "Sound",
               "Movie", "GoToR", "GoToE", "Named", "ImportData", "Collection", "3D", "ObjStm"}
_PART = re.compile(r"\[Content_Types\]\.xml|_rels/\.rels|docProps/(?:app|core|custom)\.xml|docProps/thumbnail\.jpe?g|"
                   r"(?:word|ppt|xl)/(?:(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-]+\.xml(?:\.rels)?|media/[A-Za-z0-9_-]+\.(?:png|jpe?g))|"
                   r"customXml/(?:_rels/)?item(?:Props)?[0-9]+\.xml(?:\.rels)?|ppt/printerSettings/printerSettings1\.bin")
_MAIN = {"docx":"word/document.xml", "xlsx":"xl/workbook.xml", "pptx":"ppt/presentation.xml"}
_CONTROL = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f\u200b-\u200f\u202a-\u202e\u2060-\u206f\ud800-\udfff\ufeff]")


def check_text(value):
    normalized = unicodedata.normalize("NFKC", value)
    if (_SECRET.search(normalized) or _PRIVATE.search(normalized) or _CONTROL.search(normalized)
            or not normalized.isascii() and any(unicodedata.category(c)=="Cf" for c in normalized)):
        raise ValueError("文件含有敏感信息或不可见控制符")


class _Excerpt:
    """Scan all remaining rows and parts for safety even when the preview is already full."""
    def __init__(self):
        self.content = bytearray()
        self.truncated = False

    def add(self, value):
        check_text(value)
        if not value.strip():
            return
        left = MAX_EXCERPT * 2 - len(self.content)
        if left > 0:
            piece = (value.strip()+"\n").encode("utf-16-le")
            self.content.extend(piece[:left])
            self.truncated |= len(piece) > left
        else:
            self.truncated = True

    def text(self):
        result = self.content.decode("utf-16-le", errors="ignore").replace("\r","").strip()
        if not result:
            raise ValueError("没有可安全读取的文字")
        return result + ("\n（仅为部分摘录，不可推断全量数据）" if self.truncated else "")


def _csv(stream, excerpt, encoding):
    text = io.TextIOWrapper(stream, encoding=encoding, newline="")
    try:
        def lines():
            while line := text.readline(131073):
                if len(line)>131072:
                    raise ValueError()
                yield line
        count = 0
        for index,row in enumerate(csv.reader(lines(), strict=True)):
            if index>=1_048_576:
                _reject()
            if not row:
                continue
            if not count:
                count = len(row)
                if row[0].strip().lower().startswith(("<","sep=","%pdf-","pk\x03")):
                    raise ValueError()
            if not 1 <= count <= 100 or len(row)!=count:
                raise ValueError()
            for cell in row:
                # Also reject formula triggers after a separator used by other spreadsheet locales.
                for value in re.split("[;\t]", unicodedata.normalize("NFKC",cell)):
                    s = value.strip()
                    if s.startswith(("=", "+", "-", "@")) and not re.fullmatch(r"[+-]\d{1,16}(?:\.\d+)?%?", s):
                        raise ValueError()
            excerpt.add("\t".join(row))
    finally:
        text.detach()


def _reject(*args):
    raise ValueError("文件含有不支持的活动内容")


def _office_xml(part, name, names, excerpt, strings, extension):
    parser = expat.ParserCreate("UTF-8", "}")
    parser.StartDoctypeDeclHandler = parser.EntityDeclHandler = parser.ExternalEntityRefHandler = _reject
    parser.ProcessingInstructionHandler = _reject
    parser.buffer_text = True
    sheet = name.startswith("xl/worksheets/")
    visible = name == "word/document.xml" or bool(re.fullmatch(r"ppt/slides/slide\d+\.xml",name))
    shared = name == "xl/sharedStrings.xml"
    depth = 0
    content, text_size, ref, kind = [], 0, "", ""
    filter_range = False
    matched_type = False
    matched_root = False
    main = _MAIN[extension]
    roots = {"pptx":"presentation","docx":"document","xlsx":"workbook"}
    namespaces = {"pptx":"presentationml","docx":"wordprocessingml","xlsx":"spreadsheetml"}

    def start(raw, attrs):
        nonlocal depth, ref, kind, filter_range, matched_type, matched_root
        depth += 1
        tag = raw.rsplit("}",1)[-1].lower()
        if depth>80 or len(attrs)>128 or tag in _UNSAFE_TAGS:
            _reject()
        if depth==1 and name==main and raw!=(
                "http://schemas.openxmlformats.org/"+namespaces[extension]+"/2006/main}"+roots[extension]):
            _reject()
        if name=="[Content_Types].xml" and tag=="override" and attrs.get("PartName")=="/"+main:
            if matched_type or attrs.get("ContentType")!=TYPES[extension]+".main+xml":
                _reject()
            matched_type=True
        if tag=="definedname":
            if filter_range or attrs.get("name")!="_xlnm._FilterDatabase":
                _reject()
            filter_range = True
        for k,v in attrs.items():
            key = k.rsplit("}",1)[-1].lower()
            if (key in {"targetmode","state"} and v.lower()!=("internal" if key=="targetmode" else "visible")
                    or key=="hidden" and tag!="definedname" and v.lower() not in {"false","0"}
                    or key in {"contenttype","type","action"} and _UNSAFE_PART.search(v)
                    or key=="action" and v):
                _reject()
            if len(v)>32768:
                _reject()
            check_text(v)
        if tag=="relationship":
            target=attrs.get("Target","")
            if name=="_rels/.rels" and attrs.get("Type","").endswith("/officeDocument"):
                if matched_root or target.lstrip("/")!=main:
                    _reject()
                matched_root=True
            if (not re.fullmatch(r"/?[A-Za-z0-9_./-]+",target) or "//" in target
                    or posixpath.normpath(posixpath.join(posixpath.dirname(posixpath.dirname(name)),target)).lstrip("/") not in names):
                _reject()
        if sheet and tag=="c":
            ref, kind=attrs.get("r",""),attrs.get("t","")
            if not _CELL.fullmatch(ref):
                _reject()

    def data(value):
        nonlocal text_size
        if text_size+len(value)>131072:
            _reject()
        if value.strip():
            check_text(value)
            content.append(value)
            text_size+=len(value)

    def end(raw):
        nonlocal depth, text_size, filter_range
        depth -= 1
        tag=raw.rsplit("}",1)[-1].lower()
        if filter_range and tag=="definedname":
            if not _FILTER.fullmatch("".join(content).strip()):
                _reject()
            filter_range=False
        group = "si" if shared else "c" if sheet else "p" if visible else None
        if group and tag!=group and tag!="definedname":
            return
        if content:
            value="".join(content)
            check_text(value)
            if shared:
                # Shared strings are processed first, with bounded storage for the preview only.
                if len(strings)<4096:
                    strings.append(value[:512])
            elif sheet:
                if kind=="s":
                    if not value.isdecimal() or len(value)>9:
                        _reject()
                    value=strings[int(value)] if int(value)<len(strings) else ""
                if value:
                    excerpt.add(ref+" "+value)
            elif visible:
                excerpt.add(value)
        elif shared and len(strings)<4096:
            strings.append("")
        content.clear()
        text_size=0
    parser.StartElementHandler=start
    parser.EndElementHandler=end
    parser.CharacterDataHandler=data
    while payload := part.read(CHUNK):
        parser.Parse(payload,False)
    parser.Parse(b"",True)
    if (name=="[Content_Types].xml" and not matched_type) or (name=="_rels/.rels" and not matched_root):
        _reject()


def _office(stream, extension, excerpt):
    # Bound the central directory before ZipFile can allocate entries from untrusted metadata.
    if stream.read(4)!=b"PK\x03\x04":
        _reject()
    stream.seek(-22,os.SEEK_END)
    tail=stream.read(22)
    if (tail[:4]!=b"PK\x05\x06" or tail[-2:]!=b"\x00\x00"
            or struct.unpack_from("<H",tail,10)[0]>1024 or struct.unpack_from("<I",tail,12)[0]>512*1024):
        _reject()
    with zipfile.ZipFile(stream) as book:
        parts = book.infolist()
        names = set(book.namelist())
        main = _MAIN[extension]
        if (not {"[Content_Types].xml","_rels/.rels",main}.issubset(names)
                or len(parts)>1024 or len({n.casefold() for n in names})!=len(parts)
                or sum(m.file_size for m in parts)>MAX_EXPANDED):
            _reject()
        strings=[]
        for member in sorted(parts,key=lambda m:m.filename!="xl/sharedStrings.xml"):
            name=member.filename
            if (not _PART.fullmatch(name) or member.orig_filename!=name or _UNSAFE_PART.search(name)
                    or member.flag_bits & 1 or stat.S_ISLNK(member.external_attr>>16)
                    or member.compress_type not in (zipfile.ZIP_STORED,zipfile.ZIP_DEFLATED)
                    or name.split("/",1)[0] in {"word","ppt","xl"} and not name.startswith(main.split("/")[0]+"/")):
                _reject()
            with book.open(member) as part:
                if name.endswith(".bin"):
                    # The python-pptx blank template includes one fixed, inert printer settings part.
                    # Never interpret the plist or accept arbitrary binary templates.
                    if (member.file_size!=9395 or hashlib.sha256(part.read()).hexdigest()!=
                            "d7768f87e07d29634782e448ece1cddd05a52b9499254222b1190bc8f6dc579e"):
                        _reject()
                elif name.endswith((".jpg",".jpeg",".png")):
                    if not part.read(8).startswith((b"\x89PNG\r\n\x1a\n",b"\xff\xd8\xff")):
                        _reject()
                    while part.read(CHUNK):
                        pass
                else:
                    _office_xml(part,name,names,excerpt,strings,extension)

def _pdf(stream, excerpt):
    from pypdf import PdfReader
    from pypdf.generic import DictionaryObject, ArrayObject, NameObject, IndirectObject, StreamObject
    if stream.read(5)!=b"%PDF-":
        _reject()
    tail = b""
    xrefs = 0
    while block := stream.read(CHUNK):
        xrefs += (tail+block).count(b"startxref")
        tail = block[-8:]
    stream.seek(max(0,stream.tell()-256))
    if xrefs!=1 or not stream.read().rstrip().endswith(b"%%EOF"):
        _reject()
    stream.seek(0)
    doc=PdfReader(stream, strict=True)
    if doc.is_encrypted or doc.xref_objStm or sum(map(len, doc.xref.values()))>2000:
        raise ValueError()
    def check(value, depth=0):
        if depth>32:
            raise ValueError()
        if isinstance(value, NameObject) and str(value)[1:] in _UNSAFE_PDF:
            raise ValueError()
        if isinstance(value,str) and not isinstance(value,NameObject):
            check_text(value)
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
                if total>MAX_BYTES:
                    raise ValueError()
    if not 1 <= len(doc.pages) <= 80:
        raise ValueError()
    for page in doc.pages:
        excerpt.add(page.extract_text())


def inspect_report(extension, stream):
    """Read and inspect the complete seekable file. Never launch the office application."""
    stream.seek(0,os.SEEK_END)
    if extension not in TYPES or not 0<stream.tell()<=MAX_BYTES:
        raise ValueError("请选择 64 MiB 以内的办公文件")
    excerpt = _Excerpt()
    try:
        stream.seek(0)
        if extension=="csv":
            try:
                _csv(stream,excerpt,"utf-8-sig")
            except UnicodeError:
                excerpt = _Excerpt()
                stream.seek(0)
                _csv(stream,excerpt,"gb18030")
        elif extension=="pdf":
            _pdf(stream,excerpt)
        else:
            _office(stream,extension,excerpt)
        return excerpt.text()
    except Exception:
        raise ValueError("文件含敏感或活动内容，或无法完整核验") from None
    finally:
        stream.seek(0)


def validate_report(extension, data):
    if not isinstance(data,bytes) or not 0<len(data)<=MAX_BYTES:
        raise ValueError()
    return data, inspect_report(extension,io.BytesIO(data))


def file_hash(stream):
    stream.seek(0)
    digest = hashlib.sha256()
    size = 0
    while block := stream.read(CHUNK):
        size += len(block)
        if size > MAX_BYTES:
            raise ValueError()
        digest.update(block)
    stream.seek(0)
    return digest.hexdigest()


def _checked_folder():
    directory=Path.home()/"Downloads"/"Databuddy"
    for folder in (directory.parent,directory):
        if folder.is_symlink() or getattr(folder,"is_junction",lambda: False)():
            raise ValueError()
        folder.mkdir(mode=0o700,exist_ok=True)
        if not stat.S_ISDIR(folder.lstat().st_mode):
            raise ValueError()
    return directory


def save_stream(extension, stream, text):
    """Publish a verified desktop file without following or replacing an existing entry."""
    if extension not in TYPES or not 0<stream.seek(0,os.SEEK_END)<=MAX_BYTES:
        raise ValueError()
    if not isinstance(text,str) or not text.strip() or len(text.encode("utf-16-le"))>5500:
        raise ValueError()
    directory = _checked_folder()
    digest = file_hash(stream)
    name = "report-"+digest[:20]+"."+extension
    target = directory/name
    try:
        fd = os.open(target,os.O_CREAT|os.O_WRONLY|os.O_EXCL|getattr(os,"O_BINARY",0),0o600)
    except FileExistsError:
        old=target.lstat()
        if (not stat.S_ISREG(old.st_mode) or old.st_nlink!=1 or old.st_size>MAX_BYTES
                or getattr(old,"st_file_attributes",0)&stat.FILE_ATTRIBUTE_REPARSE_POINT):
            raise ValueError()
        with target.open("rb") as existing:
            if file_hash(existing)!=digest:
                raise ValueError()
    else:
        try:
            with os.fdopen(fd,"wb") as out:
                while block := stream.read(CHUNK):
                    out.write(block)
                out.flush()
                os.fsync(out.fileno())
        except BaseException:
            target.unlink(missing_ok=True)
            raise
    return "已保存至本机 Downloads/Databuddy/"+name+"\n"+text


def save_report(extension, data, text):
    return save_stream(extension,io.BytesIO(data),text)
