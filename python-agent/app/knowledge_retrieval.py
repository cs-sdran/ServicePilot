import re
from collections import Counter, defaultdict
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from datetime import date
from math import log1p
from pathlib import Path
from typing import Literal, Protocol

from app.reranker import CrossEncoder, model_dir

from pydantic import BaseModel, ConfigDict, Field
from qdrant_client import QdrantClient, models

from app.knowledge_chunks import KnowledgeChunk, chunk_documents
from app.knowledge_corpus import CORPUS_DIR, load_corpus

EMBEDDING_MODEL = "BAAI/bge-small-zh-v1.5"
EMBEDDING_CACHE = CORPUS_DIR.parent / ".rag-cache" / "models"
DENSE_SCORE_FLOOR = 0.55
CANDIDATE_LIMIT = 12
RRF_K = 60
Method = Literal["bm25", "dense", "hybrid", "rrf", "rerank"]
METHODS = ("bm25", "dense", "hybrid", "rrf")
TERMS = re.compile(r"[\u3400-\u9fff]+|[a-z0-9]+(?:[-_][a-z0-9]+)*")


class SearchFilters(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)

    kind: Literal["policy", "manual", "case"] | None = None
    model: str | None = None
    source_ref: str | None = None
    version: int | None = Field(default=None, ge=1)
    signed_on: date | None = None

    def allows(self, chunk: KnowledgeChunk) -> bool:
        source = chunk.source
        if self.kind and self.kind != source.kind:
            return False
        if self.model and source.models and self.model.casefold() not in {model.casefold() for model in source.models}:
            return False
        if self.source_ref and self.source_ref != source.source_ref:
            return False
        if self.version is not None and self.version != source.version:
            return False
        if self.signed_on:
            if source.effective_from and self.signed_on < source.effective_from:
                return False
            if source.effective_to_exclusive and self.signed_on >= source.effective_to_exclusive:
                return False
        return True


class Embedder(Protocol):
    def passage_embed(self, texts: Iterable[str]) -> Iterable[Iterable[float]]: ...

    def query_embed(self, query: str) -> Iterable[Iterable[float]]: ...


@dataclass(frozen=True)
class SearchHit:
    chunk: KnowledgeChunk
    score: float

    def as_evidence(self) -> dict:
        return {"chunkId": self.chunk.id, "citation": self.chunk.citation(),
                "excerpt": self.chunk.text, "score": round(self.score, 6)}


def _tokenize(text: str) -> list[str]:
    terms = []
    for match in TERMS.finditer(text.casefold()):
        word = match[0]
        if "\u3400" <= word[0] <= "\u9fff" and len(word) > 1:
            terms.extend(word[i:i + 2] for i in range(len(word) - 1))
        else:
            terms.append(word)
    return terms


def _rank(scores: dict[str, float], limit: int) -> list[tuple[str, float]]:
    return sorted(scores.items(), key=lambda candidate: (-candidate[1], candidate[0]))[:limit]


class BM25Index:
    def __init__(self, chunks: Sequence[KnowledgeChunk]) -> None:
        self.frequencies = {chunk.id: Counter(_tokenize(chunk.search_text)) for chunk in chunks}
        lengths = {chunk_id: counts.total() for chunk_id, counts in self.frequencies.items()}
        mean_length = sum(lengths.values()) / len(lengths) or 1
        self.normalization = {key: 1.2 * (0.25 + 0.75 * length / mean_length) for key, length in lengths.items()}
        document_frequencies = Counter(term for counts in self.frequencies.values() for term in counts)
        self.idf = {term: log1p((len(chunks) - count + 0.5) / (count + 0.5))
                    for term, count in document_frequencies.items()}

    def search(self, query: str, allowed: list[str], limit: int) -> list[tuple[str, float]]:
        terms = set(_tokenize(query)) & self.idf.keys()
        scores = {}
        for chunk_id in allowed:
            counts = self.frequencies[chunk_id]
            score = sum(self.idf[term] * counts[term] * 2.2 / (counts[term] + self.normalization[chunk_id])
                        for term in sorted(terms & counts.keys()))
            if score > 0:
                scores[chunk_id] = score
        return _rank(scores, limit)


class DenseIndex:
    COLLECTION = "servicepilot_knowledge"

    def __init__(self, chunks: Sequence[KnowledgeChunk], embedder: Embedder) -> None:
        self.embedder = embedder
        vectors = [[float(value) for value in vector] for vector in embedder.passage_embed(
            [chunk.search_text for chunk in chunks]
        )]
        points = [models.PointStruct(id=chunk.id, vector=vector, payload=chunk.citation())
                  for chunk, vector in zip(chunks, vectors, strict=True)]
        self.client = QdrantClient(":memory:")
        try:
            self.client.create_collection(self.COLLECTION,
                                          vectors_config=models.VectorParams(size=len(vectors[0]), distance=models.Distance.COSINE))
            self.client.upsert(self.COLLECTION, points=points, wait=True)
        except Exception:
            self.client.close()
            raise

    def search(self, query: str, allowed: list[str], limit: int) -> list[tuple[str, float]]:
        vector = [float(value) for value in next(iter(self.embedder.query_embed(query)))]
        points = self.client.query_points(
            self.COLLECTION, query=vector, query_filter=models.Filter(must=[models.HasIdCondition(has_id=allowed)]),
            limit=limit, score_threshold=DENSE_SCORE_FLOOR, with_payload=False,
        ).points
        return _rank({str(point.id): point.score for point in points}, limit)

    def close(self) -> None:
        self.client.close()


def _score_fusion(*rankings: list[tuple[str, float]], limit: int) -> list[tuple[str, float]]:
    scores: defaultdict[str, float] = defaultdict(float)
    for ranking in rankings:
        if ranking:
            best_score = ranking[0][1]
            for chunk_id, score in ranking:
                scores[chunk_id] += score / best_score
    return _rank(scores, limit)


def _reciprocal_rank_fusion(*rankings: list[tuple[str, float]], limit: int) -> list[tuple[str, float]]:
    scores: defaultdict[str, float] = defaultdict(float)
    for ranking in rankings:
        for rank, (chunk_id, _) in enumerate(ranking, start=1):
            scores[chunk_id] += 1 / (RRF_K + rank)
    return _rank(scores, limit)


class KnowledgeRetriever:
    def __init__(self, chunks: Sequence[KnowledgeChunk], embedder: Embedder | None = None, *, reranker=None) -> None:
        if not chunks:
            raise ValueError("No searchable passages were found in the corpus.")
        self.chunks = {chunk.id: chunk for chunk in chunks}
        self.reranker = reranker
        self.bm25 = BM25Index(chunks)
        self.dense = DenseIndex(chunks, embedder) if embedder is not None else None

    def rankings(self, query: str, methods: Sequence[Method] = METHODS, *, top_k: int = 5,
                 filters: SearchFilters | None = None) -> dict[Method, list[SearchHit]]:
        query = query.strip()
        if not query or not 1 <= top_k <= 20:
            raise ValueError("Provide a non-empty query and top_k between 1 and 20.")
        allowed = [chunk_id for chunk_id, chunk in self.chunks.items() if filters is None or filters.allows(chunk)]
        if not allowed or not any(char.isalnum() for char in query):
            return {method: [] for method in methods}

        limit = max(CANDIDATE_LIMIT, top_k)
        ranks: dict[Method, list[tuple[str, float]]] = {}
        if any(method != "dense" for method in methods):
            ranks["bm25"] = self.bm25.search(query, allowed, limit)
        if any(method != "bm25" for method in methods):
            if self.dense is None:
                raise ValueError("This retrieval method requires a local embedding model.")
            ranks["dense"] = self.dense.search(query, allowed, limit)
        if "hybrid" in methods:
            ranks["hybrid"] = _score_fusion(ranks["bm25"], ranks["dense"], limit=top_k)
        if "rrf" in methods or "rerank" in methods:
            ranks["rrf"] = _reciprocal_rank_fusion(ranks["bm25"], ranks["dense"], limit=limit)
        if "rerank" in methods:
            if self.reranker is None:
                raise ValueError("Stage the local reranker first")
            ids = [key for key, _ in ranks["rrf"]]
            scores = self.reranker(query, [self.chunks[key].search_text for key in ids]) if ids else []
            ranks["rerank"] = sorted(zip(ids, scores, strict=True), key=lambda pair: -pair[1])
        return {method: [SearchHit(self.chunks[chunk_id], score) for chunk_id, score in ranks[method][:top_k]]
                for method in methods}

    def close(self) -> None:
        if self.dense is not None:
            self.dense.close()


def open_retriever(*, dense: bool = True, root: Path = CORPUS_DIR, cache: Path = EMBEDDING_CACHE) -> KnowledgeRetriever:
    chunks = chunk_documents(load_corpus(root))
    if not dense:
        return KnowledgeRetriever(chunks)

    from fastembed import TextEmbedding

    root_dir = model_dir()
    reranker = CrossEncoder(root_dir) if (root_dir / "model_quantized.onnx").exists() else None
    return KnowledgeRetriever(chunks, TextEmbedding(model_name=EMBEDDING_MODEL, cache_dir=str(cache), threads=2),
                              reranker=reranker)
