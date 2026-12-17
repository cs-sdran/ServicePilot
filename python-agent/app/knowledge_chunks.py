import re
from collections.abc import Iterable, Iterator
from dataclasses import dataclass
from uuid import NAMESPACE_URL, uuid5

from app.knowledge_corpus import DocumentSource, KnowledgeDocument

MAX_CHUNK_CHARS = 360
HEADING = re.compile(r"^ {0,3}(#{1,6})[ \t]+(.+?)\s*$")
FENCE = re.compile(r"^ {0,3}(`{3,}|~{3,})")
METADATA_HEADINGS = {"文档元数据", "案例元数据"}


@dataclass(frozen=True)
class KnowledgeChunk:
    id: str
    source: DocumentSource
    section: str
    line_start: int
    line_end: int
    text: str

    @property
    def search_text(self) -> str:
        return f"{self.source.title}\n{self.section}\n{self.text}"

    def citation(self) -> dict:
        return {
            "sourceRef": self.source.source_ref,
            "version": self.source.version,
            "title": self.source.title,
            "kind": self.source.kind,
            "path": self.source.path,
            "section": self.section,
            "lineStart": self.line_start,
            "lineEnd": self.line_end,
        }


def _sections(markdown: str) -> Iterator[tuple[str, int, list[tuple[int, str]]]]:
    heading = ""
    heading_line = 0
    body: list[tuple[int, str]] = []
    fence = ""
    for line_number, line in enumerate(markdown.splitlines(), start=1):
        marker = FENCE.match(line)
        if marker:
            if not fence:
                fence = marker[1]
            elif marker[1][0] == fence[0] and len(marker[1]) >= len(fence) and not line[marker.end():].strip():
                fence = ""
            body.append((line_number, line))
            continue

        parsed = HEADING.match(line) if not fence else None
        if parsed:
            if heading and heading not in METADATA_HEADINGS:
                yield heading, heading_line, body
            heading = parsed[2] if len(parsed[1]) > 1 else ""
            heading_line = line_number
            body = []
        else:
            body.append((line_number, line))
    if heading and heading not in METADATA_HEADINGS:
        yield heading, heading_line, body


def _bounded_passages(lines: list[tuple[int, str]], max_chars: int) -> Iterator[tuple[int, int, str]]:
    passage: list[tuple[int, str]] = []
    size = 0
    for line_number, line in lines:
        pieces = [line[offset:offset + max_chars] for offset in range(0, len(line), max_chars)] or [""]
        for piece in pieces:
            if passage and size + 1 + len(piece) > max_chars:
                last = next(number for number, text in reversed(passage) if text.strip())
                yield passage[0][0], last, "\n".join(text for _, text in passage).strip()
                passage, size = [], 0
            if passage or piece.strip():
                size += len(piece) + bool(passage)
                passage.append((line_number, piece))
    if passage:
        last = next(number for number, text in reversed(passage) if text.strip())
        yield passage[0][0], last, "\n".join(text for _, text in passage).strip()


def chunk_documents(documents: Iterable[KnowledgeDocument], max_chars: int = MAX_CHUNK_CHARS) -> tuple[KnowledgeChunk, ...]:
    if not 1 <= max_chars <= MAX_CHUNK_CHARS:
        raise ValueError(f"Passage size must be between 1 and {MAX_CHUNK_CHARS} characters.")
    chunks = []
    for document in documents:
        source = document.source
        for section, heading_line, body in _sections(document.markdown):
            for part, (start, end, text) in enumerate(_bounded_passages(body, max_chars), start=1):
                identity = f"servicepilot:{source.source_ref}@{source.version}:{heading_line}:{part}"
                chunks.append(KnowledgeChunk(str(uuid5(NAMESPACE_URL, identity)), source, section, start, end, text))
    return tuple(chunks)
