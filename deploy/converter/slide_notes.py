"""Read speaker notes and review comments in presentation order, before rasterization."""
import posixpath
import zipfile
import xml.etree.ElementTree as ET


class SafeTree(ET.TreeBuilder):
    def doctype(self, name, public_id, system_id):
        raise ValueError("DTD in presentation metadata")


class MetadataReader:
    def __init__(self, archive):
        self.archive = archive
        self.remaining = 64 * 1024 * 1024

    def read(self, name):
        size = self.archive.getinfo(name).file_size
        if size > min(self.remaining, 16 * 1024 * 1024):
            raise ValueError("Presentation metadata exceeds size limit")
        self.remaining -= size
        return ET.fromstring(self.archive.read(name), parser=ET.XMLParser(target=SafeTree()))


def relationships(archive, part):
    folder, file = posixpath.split(part)
    rels = posixpath.join(folder, "_rels", file + ".rels")
    try:
        root = archive.read(rels)
    except KeyError:
        return {}
    return {rel.attrib["Id"]: (rel.attrib["Type"].rsplit("/", 1)[-1],
            posixpath.normpath(posixpath.join(folder, rel.attrib["Target"])).lstrip("/"))
            for rel in root if rel.get("TargetMode", "Internal") == "Internal"}


def bounded_join(parts, separator):
    chunks = []
    remaining = 20001
    for part in parts:
        if chunks:
            chunks.append(separator)
            remaining -= len(separator)
        chunks.append(part[:max(0, remaining)])
        remaining -= len(part)
        if remaining <= 0:
            break
    return "".join(chunks)


def paragraphs(root):
    return "\n".join("".join(el.text or "" if el.tag.endswith("}t") else "\n"
                             for el in p.iter() if el.tag.endswith(("}t", "}br")))
                     for p in root.findall(".//{*}p"))


def pptx_notes(archive, count, limit):
    part = "ppt/presentation.xml"
    rels = relationships(archive, part)
    ordered = []
    for slide in archive.read(part).findall("./{*}sldIdLst/{*}sldId"):
        rid = next(value for key, value in slide.attrib.items() if key.endswith("}id"))
        kind, path = rels[rid]
        if kind != "slide":
            raise ValueError("Invalid slide relationship")
        ordered.append(path)
    # Impress normally omits hidden slides. Never guess offsets when the counts disagree.
    if len(ordered) != count:
        ordered = [path for path in ordered if archive.read(path).get("show") not in ("0", "false")]
    if len(ordered) != count:
        raise ValueError("Unexpected rendered slide count")
    values = []
    for path in ordered[:limit]:
        parts = []
        for kind, target in relationships(archive, path).values():
            if kind == "notesSlide":
                for shape in archive.read(target).findall(".//{*}sp"):
                    ph = shape.find("./{*}nvSpPr/{*}nvPr/{*}ph")
                    if ph is None or ph.get("type") == "body":
                        parts.append(paragraphs(shape))
            elif kind == "comments":
                for comment in archive.read(target).findall("./{*}cm"):
                    parts.append(comment.findtext("./{*}text", default=""))
                    for item in [comment, *comment.findall("./{*}replyLst/*")]:
                        body = item.find("./{*}txBody")
                        if body is not None:
                            parts.append(paragraphs(body))
        values.append(bounded_join((v for v in parts if v.strip()), "\n\n"))
    return values


def odp_paragraph(p):
    # A text:s element can encode an arbitrary number of spaces. Stop expanding
    # once this paragraph alone would exceed the slide note limit.
    remaining = 20001
    chunks = []

    def append(text):
        nonlocal remaining
        if text and remaining:
            part = text[:remaining]
            chunks.append(part)
            remaining -= len(part)

    def content(el):
        append(el.text)
        for child in el:
            if not remaining:
                break
            tag = child.tag.rsplit("}", 1)[-1]
            if tag == "line-break":
                append("\n")
            elif tag == "tab":
                append("\t")
            elif tag == "s":
                n = next((v for k, v in child.attrib.items() if k.endswith("}c")), "1")
                append(" " * min(remaining, max(1, int(n))))
            else:
                content(child)
            append(child.tail)
    content(p)
    return "".join(chunks)


def imported_notes(source, count, limit):
    suffix = source.suffix.lower()
    if suffix not in (".pptx", ".odp"):
        return [], None
    try:
        with zipfile.ZipFile(source) as source_zip:
            archive = MetadataReader(source_zip)
            if suffix == ".pptx":
                notes = pptx_notes(archive, count, limit)
            else:
                pages = archive.read("content.xml").findall(".//{*}presentation/{*}page")
                if len(pages) != count:
                    pages = [p for p in pages if all(v != "hidden" for k, v in p.attrib.items() if k.endswith("}visibility"))]
                if len(pages) != count:
                    raise ValueError("Unexpected rendered page count")
                notes = [bounded_join((odp_paragraph(p) for p in page.findall(
                    "./{*}notes/{*}frame/{*}text-box/{*}p")), "\n") for page in pages[:limit]]
        # The API counts Java UTF-16 units, including supplementary characters.
        data = [s.encode("utf-16-le") for s in notes]
        truncated = any(len(s) > 40000 for s in data)
        return [s[:40000].decode("utf-16-le", errors="ignore") for s in data], (
            "Заметки длиннее 20 000 знаков сокращены." if truncated else None)
    except (ET.ParseError, KeyError, StopIteration, ValueError, RecursionError, zipfile.BadZipFile):
        return [], "Не удалось сопоставить заметки со слайдами."
