from collections.abc import Sequence
from pathlib import Path
from statistics import mean

from pydantic import BaseModel, ConfigDict, Field, TypeAdapter

from app.knowledge_retrieval import (
    CANDIDATE_LIMIT, DENSE_SCORE_FLOOR, EMBEDDING_MODEL, METHODS, RRF_K, KnowledgeRetriever, SearchFilters, SearchHit,
)

EVAL_CASES = Path(__file__).resolve().parents[1] / "evaluation" / "knowledge_cases.json"
CitationKey = tuple[str, int, str]


class RetrievalCase(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)

    id: str = Field(min_length=1)
    query: str = Field(min_length=1)
    filters: SearchFilters = Field(default_factory=SearchFilters)
    expected: tuple[CitationKey, ...]


def load_retrieval_cases(path: Path = EVAL_CASES) -> list[RetrievalCase]:
    cases = TypeAdapter(list[RetrievalCase]).validate_json(path.read_bytes(), strict=True)
    if not cases or len({case.id for case in cases}) != len(cases):
        raise ValueError("Evaluation cases must be non-empty and have unique IDs.")
    return cases


def _citation_key(hit: SearchHit) -> CitationKey:
    chunk = hit.chunk
    return chunk.source.source_ref, chunk.source.version, chunk.section


def score_case(found: Sequence[CitationKey], expected: set[CitationKey], k: int) -> tuple[float, float]:
    shortlist = found[:k]
    recall = len(expected.intersection(shortlist)) / len(expected)
    reciprocal_rank = next((1 / rank for rank, citation in enumerate(shortlist, 1) if citation in expected), 0.0)
    return recall, reciprocal_rank


def evaluate(retriever: KnowledgeRetriever, cases: Sequence[RetrievalCase]) -> dict:
    positive = sum(bool(case.expected) for case in cases)
    if not positive:
        raise ValueError("The evaluation requires cases with known evidence.")
    rows = []
    methods = (*METHODS, "rerank") if retriever.reranker else METHODS
    negatives_correct = dict.fromkeys(methods, 0)
    metrics: dict[str, list[dict[str, float]]] = {method: [] for method in methods}
    for case in cases:
        eligible = {(chunk.source.source_ref, chunk.source.version, chunk.section)
                    for chunk in retriever.chunks.values() if case.filters.allows(chunk)}
        expected = set(case.expected)
        if not expected <= eligible:
            raise ValueError(f"Evaluation case {case.id} references unavailable evidence.")
        rankings = retriever.rankings(case.query, methods, top_k=5, filters=case.filters)
        row = {"caseId": case.id, "query": case.query, "expected": sorted(expected), "methods": {}}
        for method, hits in rankings.items():
            found = [_citation_key(hit) for hit in hits]
            row["methods"][method] = {"top5": found}
            if not expected:
                negatives_correct[method] += not hits
                row["methods"][method]["returnedEvidence"] = bool(hits)
                continue
            recall1, _ = score_case(found, expected, 1)
            recall3, _ = score_case(found, expected, 3)
            recall5, reciprocal_rank = score_case(found, expected, 5)
            scores = {"recall@1": recall1, "recall@3": recall3, "recall@5": recall5, "mrr@5": reciprocal_rank}
            metrics[method].append(scores)
            row["methods"][method].update(scores)
        rows.append(row)

    return {
        "model": EMBEDDING_MODEL, "qdrantMode": "in-memory", "chunks": len(retriever.chunks),
        "positiveCases": positive, "noEvidenceCases": len(cases) - positive,
        "candidateLimit": CANDIDATE_LIMIT, "denseScoreFloor": DENSE_SCORE_FLOOR, "rrfK": RRF_K,
        "methods": {
            method: {**{key: round(mean(scores[key] for scores in metric_rows), 6) for key in metric_rows[0]},
                     "noEvidenceCorrect": negatives_correct[method]}
            for method, metric_rows in metrics.items()
        },
        "cases": rows,
    }
