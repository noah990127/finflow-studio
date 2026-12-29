import csv
import hashlib
import json
import os
import re
from dataclasses import dataclass
from itertools import islice
from pathlib import Path
from typing import Dict, Iterable, List, Tuple

import duckdb
from docx import Document
from docx.text.paragraph import Paragraph
from openpyxl import load_workbook
from pypdf import PdfReader
from pptx import Presentation
from pptx.enum.shapes import MSO_SHAPE_TYPE
from pptx.oxml.ns import qn
from PIL import Image, ImageOps

from .config import settings
from .models import ParsedChunk, ParsedDocument

MEDIA_SUFFIXES = frozenset({".mp4", ".mov", ".mkv", ".mp3", ".wav", ".m4a"})


@dataclass
class LocatedText:
    text: str
    location: Dict[str, object]


def parse_document(path: Path, file_name: str, media_type: str) -> ParsedDocument:
    suffix = Path(file_name).suffix.lower()
    warnings: List[str] = []
    if suffix in {".png", ".jpg", ".jpeg", ".webp"}:
        with Image.open(path) as image:
            image.verify()
        located, warnings = _screenshot(path)
    elif suffix == ".pdf" or media_type == "application/pdf":
        located, warnings = _parse_pdf(path)
    elif suffix == ".docx":
        located, warnings = _parse_docx(path)
    elif suffix == ".pptx":
        located, warnings = _parse_pptx(path)
    elif suffix in {".xlsx", ".xlsm"}:
        located, warnings = _parse_xlsx(path)
    elif suffix in {".csv", ".tsv"}:
        located, warnings = _parse_delimited(path, suffix == ".tsv")
    elif suffix == ".parquet" or media_type == "application/vnd.apache.parquet":
        located, warnings = _parse_parquet(path)
    elif suffix in {".txt", ".md", ".mermaid", ".mmd", ".excalidraw", ".srt", ".vtt", ".json"} or media_type.startswith("text/"):
        located = [LocatedText(_read_text(path), {"type": "text", "start": 0})]
    elif suffix in MEDIA_SUFFIXES:
        located = _transcribe_media(path)
    else:
        raise ValueError("暂不支持该文件格式")

    if suffix in {".docx", ".pptx", ".pdf"} or media_type == "application/pdf":
        # Persist alongside each old-style Ref so the server can distinguish
        # historical parses that silently skipped scanned pages.
        for item in located:
            item.location["text_extraction_version"] = 2
    chunks = _chunk_located_text(located)
    return ParsedDocument(
        file_name=file_name,
        media_type=media_type or "application/octet-stream",
        title=Path(file_name).stem,
        text_length=sum(len(item.text) for item in located),
        chunks=chunks,
        warnings=warnings,
    )


def _page_warning(pages: list[int], unit: str, reason: str) -> str:
    sample = "、".join(map(str, pages[:12]))
    listed = f"第{sample}{unit}" if len(pages) <= 12 else f"第{sample}{unit}等 {len(pages)} {unit}"
    return f"{listed}{reason}，请核对原件并补充可引用文本"


def _parse_pdf(path: Path) -> Tuple[List[LocatedText], List[str]]:
    reader = PdfReader(str(path), strict=False)
    if reader.is_encrypted:
        try:
            reader.decrypt("")
        except Exception as exception:
            raise ValueError("PDF 已加密，无法解析") from exception
    result: List[LocatedText] = []
    blank, mixed = [], []
    for index, page in enumerate(reader.pages, start=1):
        text = page.extract_text() or ""
        if text.strip():
            result.append(LocatedText(text, {"type": "pdf", "page": index}))
            if len(page.images):
                mixed.append(index)
        else:
            blank.append(index)
    warnings = []
    if blank:
        warnings.append(_page_warning(blank, "页", "未提取到文字，可能是扫描页或空白页"))
    if mixed:
        warnings.append(_page_warning(mixed, "页", "仅提取文字层，页内图片未经文字识别"))
    return result, warnings


def _parse_docx(path: Path) -> Tuple[List[LocatedText], List[str]]:
    document = Document(str(path))
    result: List[LocatedText] = []
    paragraph = table = 0
    merged = False
    for block in document.iter_inner_content():
        if isinstance(block, Paragraph):
            paragraph += 1
            if block.text.strip():
                result.append(LocatedText(block.text, {"type": "word", "paragraph": paragraph}))
            continue
        table += 1
        rows = []
        seen = set()
        for row in block.rows:
            values = [""] * row.grid_cols_before
            # python-docx repeats a merged cell once for every grid position it spans.
            for cell in row.cells:
                if cell._tc in seen:
                    values.append("")
                    merged = True
                else:
                    seen.add(cell._tc)
                    values.append(cell.text)
            rows.append(values + [""] * row.grid_cols_after)
        result.extend(_table_text(rows, {"type": "word_table", "table": table}))
    warnings = []
    if merged:
        warnings.append("Word 合并单元格仅在左上角保留内容，其他位置留空，请核对原表")
    if document.element.body.xpath(".//w:tbl//w:tbl"):
        warnings.append("Word 表格内嵌的子表未解析，请补充子表内容")
    if document.element.body.xpath(".//w:drawing | .//w:pict | .//w:object | .//w:txbxContent"):
        warnings.append("Word 仅提取正文段落及表格，嵌入图形或文本框未经核对，请补充可引用文本")
    if not any(row.text.strip() for row in result):
        warnings.append("Word 未提取到可引用的正文文字，请核对原件")
    return result, warnings


def _slide_text(shapes, parts: list[str], tables: list[list[list[str]]]) -> bool:
    incomplete = False
    for shape in shapes:
        if shape.element.xpath(".//a:blip"):
            # Includes photographs placed into PowerPoint picture placeholders.
            incomplete = True
        if shape.shape_type == MSO_SHAPE_TYPE.GROUP:
            if _slide_text(shape.shapes, parts, tables):
                incomplete = True
        elif shape.has_table:
            # Merged cells in OOXML keep their text in the first position.
            # Retain every grid column, including empty and spanned cells.
            tables.append([["" if cell.is_spanned else cell.text for cell in row.cells]
                           for row in shape.table.rows])
        elif shape.has_text_frame and shape.text.strip():
            parts.append(shape.text)
        elif shape.element.tag in (qn("p:pic"), qn("p:graphicFrame")):
            # Can also be SmartArt, an image, or linked media.
            incomplete = True
    return incomplete


def _parse_pptx(path: Path) -> Tuple[List[LocatedText], List[str]]:
    presentation = Presentation(str(path))
    result: List[LocatedText] = []
    blank, mixed, merged = [], [], []
    for slide_index, slide in enumerate(presentation.slides, start=1):
        text_parts: List[str] = []
        tables: list[list[list[str]]] = []
        has_visual = _slide_text(slide.shapes, text_parts, tables)
        text = "\n".join(text_parts)
        before = len(result)
        if text.strip():
            result.append(LocatedText(text, {"type": "powerpoint", "slide": slide_index}))
        for table, rows in enumerate(tables, 1):
            location = {"type": "powerpoint_table", "slide": slide_index, "table": table}
            if len(rows) == 1 and len(rows[0]) == 1 and rows[0][0].strip():
                result.append(LocatedText(rows[0][0], {**location, "rows": "1:1"}))
            else:
                result.extend(_table_text(rows, location))
        if tables and slide.element.xpath(".//a:tc[@hMerge='1' or @vMerge='1' or @hMerge='true' or @vMerge='true']"):
            merged.append(slide_index)
        if before == len(result):
            blank.append(slide_index)
        elif has_visual:
            mixed.append(slide_index)
    warnings = []
    if blank:
        warnings.append(_page_warning(blank, "张幻灯片", "未提取到文字"))
    if mixed:
        warnings.append(_page_warning(mixed, "张幻灯片", "仅提取文字和表格，图像、图表或嵌入对象未经核对"))
    if merged:
        warnings.append(_page_warning(merged, "张幻灯片", "合并单元格仅保留左上角内容，其他位置留空"))
    return result, warnings


def _wide_row(label: str, cells: List[str], limit: int) -> Iterable[str]:
    """Pack complete cells where possible. For an oversized cell, record the
    starting character of each piece before JSON escaping, without overlap."""
    parts = []
    size = len(label)
    for col, cell in enumerate(cells, 1):
        if not cell:
            continue  # Explicit column numbers retain sparse positions.
        field = f" 第{col}列 " + json.dumps(cell, ensure_ascii=False)
        if parts and size + len(field) > limit:
            yield label + "".join(parts)
            parts, size = [], len(label)
        if size + len(field) <= limit:
            parts.append(field)
            size += len(field)
            continue
        start = 0
        while start < len(cell):
            prefix = f"{label} 第{col}列 第{start+1}字起 "
            length = min(len(cell) - start, limit - len(prefix) - 2)
            while length > 0:
                part = prefix + json.dumps(cell[start:start+length], ensure_ascii=False)
                if len(part) <= limit:
                    break
                length //= 2
            else:
                raise ValueError("资料分段长度不足，请调大 knowledge_chunk_chars")
            yield part
            start += length
    if parts:
        yield label + "".join(parts)


def _table_text(rows: Iterable[Iterable[object]], location: Dict[str, object]) -> List[LocatedText]:
    """Keep logical rows intact. A second chunk must not double-count an overlap
    or lose the positions of empty cells, embedded tabs and line breaks."""
    limit = settings.knowledge_chunk_chars
    result: List[LocatedText] = []
    lines: List[str] = []
    first = last = size = 0
    context = ""

    def flush() -> None:
        if lines:
            result.append(LocatedText("\n".join(lines), {**location, "rows": f"{first}:{last}"}))
            lines.clear()

    for number, row in enumerate(rows, 1):
        cells = ["" if value is None else str(value) for value in row]
        if not any(value.strip() for value in cells):
            continue
        label = f"第{number}行"
        line = label + " " + json.dumps(cells, ensure_ascii=False, separators=(",", ":"))
        if not context:
            # A title or a note can precede the actual header. Do not guess its meaning.
            context = "表头候选（仅供定位） " + line
            if len(context) > limit // 3:
                context = "首个非空行见" + label
        if lines and size + 1 + len(line) > limit:
            flush()
        if len(line) > limit:
            for part in _wide_row(label, cells, limit):
                result.append(LocatedText(part, {**location, "rows": f"{number}:{number}"}))
            continue
        if not lines:
            first, size = number, 0
            if result and len(context) + 1 + len(line) <= limit:
                lines.append(context)
                size = len(context)
        size += len(line) + (1 if lines else 0)
        lines.append(line)
        last = number
    flush()
    return result


def _parse_xlsx(path: Path) -> Tuple[List[LocatedText], List[str]]:
    workbook = load_workbook(str(path), read_only=True, data_only=False, keep_links=False)
    result: List[LocatedText] = []
    warnings: List[str] = []
    max_rows = 10_000
    try:
        for sheet in workbook.worksheets:
            rows = sheet.iter_rows(values_only=True)
            result.extend(_table_text(islice(rows, max_rows), {"type": "excel", "sheet": sheet.title}))
            if next(rows, None) is not None:
                warnings.append("工作表 %s 超过 %d 行，作为知识资料仅解析前 %d 行" % (sheet.title, max_rows, max_rows))
    finally:
        workbook.close()
    return result, warnings


def _parse_parquet(path: Path) -> Tuple[List[LocatedText], List[str]]:
    max_rows = 200
    max_columns = 50
    warnings: List[str] = []
    with duckdb.connect() as connection:
        cursor = connection.execute("SELECT * FROM read_parquet(?) LIMIT ?", [str(path), max_rows + 1])
        columns = [item[0] for item in cursor.description]
        rows = cursor.fetchall()
    visible_columns = columns[:max_columns]
    visible_rows = rows[:max_rows]
    lines = ["\t".join(visible_columns)]
    lines.extend("\t".join("" if value is None else str(value) for value in row[:max_columns]) for row in visible_rows)
    if len(columns) > max_columns:
        warnings.append(f"Parquet 共 {len(columns)} 列，作为资料仅解析前 {max_columns} 列；完整字段可在数据预览中查看")
    if len(rows) > max_rows:
        warnings.append(f"Parquet 超过 {max_rows} 行，作为资料仅解析前 {max_rows} 行；完整数据可分页预览")
    return [LocatedText("\n".join(lines), {
        "type": "parquet", "rows": f"1:{len(visible_rows)}", "columns": len(columns),
    })], warnings


def _parse_delimited(path: Path, tsv: bool) -> Tuple[List[LocatedText], List[str]]:
    delimiter = "\t" if tsv else ","
    warnings: List[str] = []
    with path.open("r", encoding="utf-8-sig", newline="") as stream:
        reader = csv.reader(stream, delimiter=delimiter, strict=True)
        try:
            result = _table_text(islice(reader, 10_000), {"type": "table"})
            if next(reader, None) is not None:
                warnings.append("表格超过 10000 行，作为知识资料仅解析前 10000 行")
        except (UnicodeDecodeError, csv.Error) as exc:
            raise ValueError("无法读取表格，请核对 UTF-8 编码、引号和分隔符") from exc
    return result, warnings


def _screenshot(path: Path) -> Tuple[List[LocatedText], List[str]]:
    """OCR on the worker only. Strip metadata and never hand a file path to the parser."""
    try:
        from tesserocr import PyTessBaseAPI, PSM
    except (ImportError, OSError):
        return [], ["图片已保存，未安装本地 OCR。请管理员安装 tesserocr 与中英文语言包后重新解析。"]
    data = Path(os.getenv("TESSDATA_PREFIX", "/usr/share/tesseract-ocr/5/tessdata"))
    languages = [lang for lang in ("chi_sim", "eng") if (data / (lang + ".traineddata")).is_file()]
    if not languages:
        return [], ["图片已保存，未找到本地 OCR 语言包，请检查 TESSDATA_PREFIX 后重新解析。"]
    with Image.open(path) as original:
        if original.width * original.height > 20_000_000:
            return [], ["图片已保存，超过 2000 万像素。请裁剪后重新识别。"]
        image = ImageOps.exif_transpose(original).convert("RGBA")
        white = Image.new("RGB", image.size, "white")
        white.paste(image, mask=image.getchannel("A"))
    try:
        with PyTessBaseAPI(path=str(data), lang="+".join(languages), psm=PSM.SINGLE_BLOCK) as engine:
            engine.SetImage(white)
            if not engine.Recognize(timeout=45000):
                return [], ["图片已保存，本地 OCR 未识别到文字或超时。请裁剪后重试。"]
            text = engine.GetUTF8Text().strip()
    except (RuntimeError, OSError):
        return [], ["图片已保存，无法完成 OCR。请检查本地语言包，或裁剪后重试。"]
    if not text:
        return [], ["未识别到可用文字，请上传清晰截图或补充文字。"]
    warnings = ["文字来自截图 OCR，请以原图核对姓名、编号和数字。"]
    if len(languages) != 2:
        warnings.append("部分 OCR 语言包缺失，识别结果可能不完整。")
    return [LocatedText(text, {"type": "image", "page": 1, "ocr": True})], warnings


def _read_text(path: Path) -> str:
    return path.read_text(encoding="utf-8-sig", errors="replace")


def _transcribe_media(path: Path) -> List[LocatedText]:
    try:
        from faster_whisper import WhisperModel
    except ImportError as exception:
        raise ValueError("当前部署未安装音视频转写组件 faster-whisper") from exception
    try:
        model = WhisperModel(settings.whisper_model, device=settings.whisper_device,
                             compute_type=settings.whisper_compute_type)
        segments, _ = model.transcribe(str(path), vad_filter=True, beam_size=5)
        result = []
        for segment in segments:
            text = segment.text.strip()
            if text:
                result.append(LocatedText(text, {
                    "type": "media",
                    "start_seconds": round(segment.start, 3),
                    "end_seconds": round(segment.end, 3),
                }))
        if not result:
            raise ValueError("音视频中没有识别到可转写内容")
        return result
    except ValueError:
        raise
    except Exception as exception:
        raise ValueError("音视频转写失败，请检查模型文件和媒体编码") from exception


def _chunk_located_text(items: Iterable[LocatedText]) -> List[ParsedChunk]:
    result: List[ParsedChunk] = []
    for item in items:
        if item.location["type"] in {"word_table", "powerpoint_table", "table", "excel"}:
            normalized = item.text
        else:
            normalized = re.sub(r"[ \t]+", " ", item.text).strip()
        if not normalized:
            continue
        start = 0
        while start < len(normalized):
            end = min(len(normalized), start + settings.knowledge_chunk_chars)
            if end < len(normalized):
                boundary = max(normalized.rfind("\n", start, end), normalized.rfind("。", start, end))
                if boundary > start + settings.knowledge_chunk_chars // 2:
                    end = boundary + 1
            text = normalized[start:end].strip()
            if text:
                location = dict(item.location)
                location["char_start"] = start
                location["char_end"] = end
                result.append(
                    ParsedChunk(
                        index=len(result),
                        text=text,
                        location=location,
                        content_hash="sha256:" + hashlib.sha256(text.encode("utf-8")).hexdigest(),
                    )
                )
            if end >= len(normalized):
                break
            start = max(start + 1, end - settings.knowledge_chunk_overlap)
    return result
