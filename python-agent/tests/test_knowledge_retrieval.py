from contextlib import closing
from datetime import date

import pytest

from app.knowledge_chunks import KnowledgeChunk, chunk_documents
from app.knowledge_corpus import DocumentSource, KnowledgeDocument, load_corpus
from app.knowledge_eval import evaluate, load_retrieval_cases, score_case
from app.knowledge_retrieval import (
    BM25Index, KnowledgeRetriever, SearchFilters, _reciprocal_rank_fusion, _score_fusion,
)


@pytest.fixture
def chunks() -> tuple[KnowledgeChunk, ...]:
    return chunk_documents(load_corpus())


def test_chunks_keep_deterministic_ids_and_refer_back_to_original_lines(chunks):
    documents = load_corpus()
    originals = {doc.source.path: doc.markdown.splitlines() for doc in documents}
    assert len({chunk.id for chunk in chunks}) == len(chunks)
    assert chunks == chunk_documents(documents)
    assert {chunk.source.path for chunk in chunks} == set(originals)
    for chunk in chunks:
        assert "元数据" not in chunk.section
        assert len(chunk.text) <= 360
        original = "\n".join(originals[chunk.source.path][chunk.line_start - 1:chunk.line_end]).strip()
        assert chunk.text in original


def test_long_single_line_splits_without_crossing_sections():
    source = DocumentSource(path="example.md", title="测试", kind="manual", sourceRef="mock-manual/example",
                            version=1, models=())
    long_line = "长" * 365
    chunks = chunk_documents([KnowledgeDocument(source, f"# 测试\n## 第一节\n{long_line}\n## 第二节\n第二段")])

    assert [(chunk.section, chunk.line_start, chunk.line_end) for chunk in chunks] == [
        ("第一节", 3, 3), ("第一节", 3, 3), ("第二节", 5, 5),
    ]
    assert "".join(chunk.text for chunk in chunks[:2]) == long_line


def test_bm25_favors_a_distinctive_policy_phrase(chunks):
    index = BM25Index(chunks)
    by_id = {chunk.id: chunk for chunk in chunks}

    ranking = index.search("幂等键重试", list(by_id), 5)

    assert by_id[ranking[0][0]].section == "工单创建与幂等重试"
    assert index.search("乌拉圭首都是哪里？", list(by_id), 5) == []


def test_exact_policy_version_conflicting_with_sign_date_has_no_candidates(chunks):
    filters = SearchFilters(source_ref="mock-policy/w-demo14/v1", version=1, signed_on=date(2026, 1, 1))
    with closing(KnowledgeRetriever(chunks)) as retriever:
        assert retriever.rankings("DEMO-14 保修期限", ("bm25",), filters=filters) == {"bm25": []}


class SimulatedEmbedder:
    def passage_embed(self, texts):
        for text in texts:
            yield [1.0, 0.0] if "24 个月" in text else [0.0, 1.0]

    def query_embed(self, query):
        yield [1.0, 0.0]


def test_qdrant_filters_before_ranking_and_returns_a_versioned_citation(chunks):
    filters = SearchFilters(kind="policy", model="DEMO-14", source_ref="mock-policy/w-demo14/v2",
                            version=2, signed_on=date(2026, 1, 1))
    with closing(KnowledgeRetriever(chunks, SimulatedEmbedder())) as retriever:
        result = retriever.rankings("DEMO-14 保修期限", ("dense",), filters=filters)["dense"]
        empty = retriever.rankings("！！！", ("dense",), filters=filters)["dense"]

    assert len(result) == 1
    evidence = result[0].as_evidence()
    assert evidence["citation"]["sourceRef"] == "mock-policy/w-demo14/v2"
    assert evidence["citation"]["version"] == 2
    assert evidence["citation"]["section"] == "保修期限"
    assert "24 个月" in evidence["excerpt"]
    assert empty == []


def test_fusion_rewards_evidence_present_in_both_rankings():
    lexical = [("a", 100.0), ("b", 10.0)]
    dense = [("c", 0.9), ("b", 0.8)]

    normalized = dict(_score_fusion(lexical, dense, limit=3))
    assert normalized == pytest.approx({"a": 1.0, "c": 1.0, "b": 0.1 + 0.8 / 0.9})
    assert _reciprocal_rank_fusion(lexical, dense, limit=3)[0] == ("b", pytest.approx(2 / 62))


def test_recall_counts_unique_sections_and_mrr_uses_first_relevant_position():
    target = ("mock-policy/example/v1", 1, "申请范围")
    second = ("mock-policy/example/v1", 1, "申请时限")
    irrelevant = ("mock-policy/example/v1", 1, "资料边界")
    assert score_case([irrelevant, target, target, second], {target, second}, 3) == (0.5, 0.5)


def test_evaluation_reuses_the_same_cases_and_checks_citation_labels(chunks):
    cases = load_retrieval_cases()
    with closing(KnowledgeRetriever(chunks, SimulatedEmbedder())) as retriever:
        report = evaluate(retriever, cases)

    assert report["positiveCases"] == 16
    assert report["noEvidenceCases"] == 3
    assert all(set(row["methods"]) == {"bm25", "dense", "hybrid", "rrf"} for row in report["cases"])
