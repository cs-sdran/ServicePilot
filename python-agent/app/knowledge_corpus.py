import json
import re
import sys
from collections import Counter
from dataclasses import dataclass
from datetime import date
from pathlib import Path
from typing import Literal, Self

from pydantic import BaseModel, ConfigDict, Field, TypeAdapter, ValidationError, model_validator

CORPUS_DIR = Path(__file__).resolve().parents[1] / "knowledge"
TOP_LEVEL_HEADING = re.compile(r"^#[ \t]+(.+)$", re.MULTILINE)


class CorpusError(ValueError):
    pass


class DocumentSource(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, str_strip_whitespace=True)

    path: str = Field(min_length=1)
    title: str = Field(min_length=1)
    kind: Literal["policy", "manual", "case"]
    source_ref: str = Field(alias="sourceRef", min_length=1)
    version: int = Field(ge=1)
    models: tuple[str, ...]
    effective_from: date | None = Field(default=None, alias="effectiveFrom")
    effective_to_exclusive: date | None = Field(default=None, alias="effectiveToExclusive")

    @model_validator(mode="after")
    def validate_source(self) -> Self:
        if not self.source_ref.startswith(f"mock-{self.kind}/") or self.source_ref == f"mock-{self.kind}/":
            raise ValueError("sourceRef must identify a simulated source of the same kind")
        if self.effective_to_exclusive is not None and (
            self.effective_from is None or self.effective_to_exclusive <= self.effective_from
        ):
            raise ValueError("effectiveToExclusive must be after effectiveFrom")
        return self


@dataclass(frozen=True)
class KnowledgeDocument:
    source: DocumentSource
    markdown: str


def _document_path(root: Path, relative: str) -> Path:
    parts = relative.split("/")
    if (any(part in {"", ".", ".."} for part in parts) or any(char in relative for char in "\\:\x00")
            or not relative.endswith(".md")):
        raise CorpusError(f"Invalid relative Markdown path: {relative}")
    path = root.joinpath(*parts).resolve()
    if not path.is_relative_to(root):
        raise CorpusError(f"Document path leaves the corpus directory: {relative}")
    return path


def load_corpus(root: Path = CORPUS_DIR) -> tuple[KnowledgeDocument, ...]:
    root = root.resolve()
    try:
        entries = TypeAdapter(list[DocumentSource]).validate_json((root / "manifest.json").read_bytes(), strict=True)
    except (OSError, ValidationError) as error:
        raise CorpusError(f"Cannot load manifest.json: {error}") from None
    if not entries:
        raise CorpusError("The knowledge manifest is empty.")

    documents = []
    seen_citations = set()
    seen_paths = set()
    for source in entries:
        citation = (source.source_ref, source.version)
        path = _document_path(root, source.path)
        if citation in seen_citations or path in seen_paths:
            raise CorpusError(f"Duplicate source version or document path: {source.path}")
        try:
            markdown = path.read_text(encoding="utf-8")
        except (OSError, UnicodeError) as error:
            raise CorpusError(f"Cannot read document {source.path}: {error}") from None
        if TOP_LEVEL_HEADING.findall(markdown) != [source.title]:
            raise CorpusError(f"Expected one top-level heading matching the manifest title: {source.path}")
        seen_citations.add(citation)
        seen_paths.add(path)
        documents.append(KnowledgeDocument(source=source, markdown=markdown))
    return tuple(documents)


def main() -> int:
    try:
        documents = load_corpus()
    except CorpusError as error:
        print(f"KNOWLEDGE_CORPUS_ERROR: {error}", file=sys.stderr)
        return 1
    summary = {
        "documents": len(documents),
        "byKind": dict(Counter(document.source.kind for document in documents)),
    }
    print(json.dumps(summary))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
