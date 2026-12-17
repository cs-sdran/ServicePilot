"""Offline cross-encoder. Only load explicitly staged local assets."""
import os
from pathlib import Path
from math import isfinite


def model_dir():
    return Path(os.environ.get("SERVICEPILOT_RERANK_DIR") or
                Path(__file__).resolve().parents[1] / ".rag-cache" / "reranker")


class CrossEncoder:
    def __init__(self, root):
        import onnxruntime as ort
        from tokenizers import Tokenizer

        self.tokenizer = Tokenizer.from_file(str(root / "tokenizer.json"))
        self.tokenizer.enable_truncation(max_length=512)
        pad = self.tokenizer.token_to_id("<pad>")
        if pad is None:
            raise ValueError("Expected XLM-R tokenizer")
        self.tokenizer.enable_padding(pad_id=pad, pad_token="<pad>")
        options = ort.SessionOptions()
        options.intra_op_num_threads = 2
        self.session = ort.InferenceSession(str(root / "model_quantized.onnx"), options,
                                            providers=["CPUExecutionProvider"])

    def __call__(self, query, passages):
        import numpy as np

        encoded = self.tokenizer.encode_batch([(query, p) for p in passages])
        fields = {"input_ids": "ids", "attention_mask": "attention_mask", "token_type_ids": "type_ids"}
        inputs = {i.name: np.asarray([getattr(e, fields[i.name]) for e in encoded], dtype=np.int64)
                  for i in self.session.get_inputs()}
        scores = self.session.run(None, inputs)[0].reshape(-1).tolist()
        if len(scores) != len(passages) or not all(map(isfinite, scores)):
            raise ValueError("Invalid cross-encoder output")
        return scores
