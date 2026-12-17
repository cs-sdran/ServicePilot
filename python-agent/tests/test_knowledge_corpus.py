import json
from collections import Counter
from datetime import date

import pytest

from app.knowledge_corpus import CorpusError, load_corpus


def test_imported_corpus_preserves_warranty_source_identity_and_dates():
    documents = load_corpus()

    assert Counter(document.source.kind for document in documents) == {"policy": 9, "manual": 2, "case": 22}
    warranty = {document.source.version: document for document in documents
                if document.source.source_ref.startswith("mock-policy/w-demo14/")}
    assert set(warranty) == {1, 2}
    old, current = warranty[1], warranty[2]
    assert old.source.source_ref == "mock-policy/w-demo14/v1"
    assert current.source.source_ref == "mock-policy/w-demo14/v2"
    assert old.source.models == current.source.models == ("DEMO-14",)
    assert old.source.effective_from == date(2025, 1, 1)
    assert old.source.effective_to_exclusive == current.source.effective_from == date(2026, 1, 1)
    assert current.source.effective_to_exclusive is None
    assert "12 个月" in old.markdown
    assert "24 个月" in current.markdown


def sample_entry(**updates):
    return {
        "path": "policy.md",
        "title": "模拟政策",
        "kind": "policy",
        "sourceRef": "mock-policy/example/v1",
        "version": 1,
        "models": [],
        **updates,
    }


def write_manifest(root, *entries):
    (root / "manifest.json").write_text(json.dumps(entries), encoding="utf-8")


def test_rejects_a_duplicate_citation_even_for_distinct_files(tmp_path):
    write_manifest(tmp_path, sample_entry(), sample_entry(path="other.md"))
    (tmp_path / "policy.md").write_text("# 模拟政策\n\n政策正文", encoding="utf-8")

    with pytest.raises(CorpusError, match="Duplicate source version"):
        load_corpus(tmp_path)


@pytest.mark.parametrize("path", ["../outside.md", "/absolute.md", "policy.md:note.md"])
def test_rejects_paths_outside_the_corpus_or_not_portable(tmp_path, path):
    write_manifest(tmp_path, sample_entry(path=path))

    with pytest.raises(CorpusError, match="Invalid relative Markdown path"):
        load_corpus(tmp_path)


def test_reports_a_missing_document_instead_of_silently_skipping_it(tmp_path):
    write_manifest(tmp_path, sample_entry())

    with pytest.raises(CorpusError, match="Cannot read document policy.md"):
        load_corpus(tmp_path)


def test_rejects_title_mismatch(tmp_path):
    write_manifest(tmp_path, sample_entry())
    (tmp_path / "policy.md").write_text("# 错误的标题\n\n正文", encoding="utf-8")

    with pytest.raises(CorpusError, match="manifest title"):
        load_corpus(tmp_path)


def test_rejects_invalid_effective_dates(tmp_path):
    write_manifest(tmp_path, sample_entry(effectiveFrom="2026-01-01", effectiveToExclusive="2026-01-01"))

    with pytest.raises(CorpusError, match="must be after effectiveFrom"):
        load_corpus(tmp_path)
