"""Extractive synthesis from ranked, model-filtered evidence. No model-generated facts."""
import re
from collections import defaultdict
from dataclasses import dataclass

from app.knowledge_retrieval import _tokenize

# A product name alone cannot support a diagnosis.
GENERIC = set("故障 维修 问题 电脑 申请 设备 笔记 记本 鼠标 键盘 触摸 摸板 风扇 开机 电源 源键 显示 示器 充电 无线 内存 主板".split())


@dataclass(frozen=True)
class Finding:
    cause: str
    action: str
    references: tuple[dict, ...]


def summarize(fault, hits, chunks):
    # Symptoms select a case. Complete missing sibling sections from the same version only.
    groups = defaultdict(list)
    fault = re.sub(r"不开机|开不了机|电源键.{0,8}(?:没反应|无响应|毫无反应)", "无法开机", fault)
    terms = set(_tokenize(fault)) - GENERIC
    for hit in hits:
        src = hit.chunk.source
        if src.kind == "case":
            groups[src.source_ref, src.version].append(hit.chunk)
    findings = []
    for key, ranked in groups.items():
        siblings = [c for c in chunks if (c.source.source_ref, c.source.version) == key]
        evidence = ranked + [c for c in siblings if c not in ranked]
        symptoms = ranked[0].source.title.partition(" ")[2]
        if terms.isdisjoint(_tokenize(symptoms)):
            continue
        cause = next((c for c in evidence if c.section.startswith("可能原因")), None)
        action = next((c for c in evidence if c.section in {"基础排查", "逐项排查", "下一步建议"}), None)
        if not cause or not action:
            continue
        points = re.findall(r"^- (.+)", cause.text, re.M)
        findings.append(Finding("".join(points[:3]) or cause.text, action.text,
                                (cause.citation(), action.citation())))
        if len(findings) == 2:
            break
    return findings


def render(findings):
    if not findings:
        return "目前检索证据不足，请售后进一步排查。"
    parts = []
    for finding in findings:
        refs = "、".join(f"{r['sourceRef']} v{r['version']}「{r['section']}」" for r in finding.references)
        parts.append(f"可能原因（待核实）：{finding.cause}\n处理建议：{finding.action}\n证据引用：{refs}")
    return "\n".join(parts)
