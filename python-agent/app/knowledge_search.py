import argparse
import json
import sys
from contextlib import closing
from datetime import date

from app.knowledge_eval import evaluate, load_retrieval_cases
from app.knowledge_retrieval import METHODS, SearchFilters, open_retriever


def main() -> int:
    parser = argparse.ArgumentParser(description="Search and evaluate the ServicePilot simulated knowledge base.")
    commands = parser.add_subparsers(dest="command", required=True)
    search = commands.add_parser("search", help="Retrieve cited evidence from the knowledge base")
    search.add_argument("query")
    search.add_argument("--method", choices=(*METHODS, "rerank"), default="dense")
    search.add_argument("--top-k", type=int, default=3)
    search.add_argument("--kind", choices=("policy", "manual", "case"))
    search.add_argument("--model", help="Product model code")
    search.add_argument("--source-ref")
    search.add_argument("--version", type=int)
    search.add_argument("--signed-on", type=date.fromisoformat)
    benchmark = commands.add_parser("benchmark", help="Compare the four methods on the fixed evaluation set")
    benchmark.add_argument("--details", action="store_true", help="Include per-case rankings")
    args = parser.parse_args()

    try:
        if args.command == "benchmark":
            with closing(open_retriever()) as retriever:
                result = evaluate(retriever, load_retrieval_cases())
            if not args.details:
                del result["cases"]
        else:
            filters = SearchFilters(kind=args.kind, model=args.model, source_ref=args.source_ref,
                                    version=args.version, signed_on=args.signed_on)
            with closing(open_retriever(dense=args.method != "bm25")) as retriever:
                hits = retriever.rankings(args.query, (args.method,), top_k=args.top_k, filters=filters)[args.method]
            result = {
                "method": args.method,
                "status": "CANDIDATES_FOUND" if hits else "EVIDENCE_INSUFFICIENT",
                "evidence": [hit.as_evidence() for hit in hits],
            }
    except (OSError, ValueError, RuntimeError) as error:
        print(f"KNOWLEDGE_SEARCH_ERROR: {error}", file=sys.stderr)
        return 1

    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
