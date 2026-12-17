"""Build the reviewable test matrix from the same fixtures used by each runner."""
import argparse
import csv
import hashlib
import xml.etree.ElementTree as ET
import json
from pathlib import Path

from app.benchmark_cases import CASES_PATH, load_cases
from app.knowledge_eval import EVAL_CASES, load_retrieval_cases

JAVA = CASES_PATH.parents[2] / "java-service/src/test/resources"


def matrix():
    data = json.loads(CASES_PATH.read_bytes()) + json.loads(CASES_PATH.with_name("agent_extension.json").read_bytes())
    for c in load_cases(json.dumps(data).encode()):
        yield dict(case_id=c.id, category=c.category or c.group, runner="benchmark --full --extended",
                   input=dict(message=c.message, steps=[s.model_dump(exclude_unset=True) for s in c.steps]),
                   expected=dict(intent=c.intent, result=c.expected.model_dump(exclude_unset=True),
                                 tools=[t.model_dump() for t in c.tools], noWrites=c.noWrites),
                   criterion="strictPassed: intent + all expected fields + ordered HTTP plan + steps + write guard")
    for path in (EVAL_CASES, EVAL_CASES.with_name("qa_retrieval.json")):
        for c in load_retrieval_cases(path):
            yield dict(case_id=c.id, category="检索有证据" if c.expected else "检索无证据",
                       runner="benchmark --retrieval-cases evaluation/" + path.name,
                       input=dict(query=c.query, filters=c.filters.model_dump(mode="json", exclude_none=True)),
                       expected=c.expected, criterion="rerank.recall@3 == 1" if c.expected else "rerank.top5 == []")
    for filename, method, keys in [
        ("warranty-boundaries.csv", "WarrantyCalculatorTest#checksShanghaiPolicyCutover", ("status","expiresOn","reason")),
        ("refund-boundaries.csv", "RefundRulesTest#checksItemBeforeDeadline", ("deadline","reason")),
    ]:
        with (JAVA / filename).open(encoding="utf-8", newline="") as stream:
            for row in csv.DictReader(stream):
                yield dict(case_id=row.pop("case_id"), category=row.pop("category") + "边界",
                           runner=method, expected={k: row.pop(k) or None for k in keys}, input=row.copy(),
                           criterion="JUnit CSV row assertions, no skip")
    for n, (category, method, scenario, expected) in enumerate([
        ("政策版本切换","refundPolicySwitchUsesExclusiveEndAndInclusiveStart",
         "商品82，两个7天模拟版本，以2026-01-01切换，分别查询前一天与当天", {"versions":[1,2]}),
        ("多政策冲突","aPolicyConflictPreservesTheJavaResultAndCreatesABadCase",
         "临时将Java规则改成10个月，与知识库12个月冲突", {"flag":"POLICY_CONFLICT","reviewRequired":True,"policyRefs":[]}),
        ("中断恢复","refundSurvivesWorkerRestartAndKeepsHistoryAcrossRejectionAndApproval",
         "审批等待时停Worker，拒绝，重启，重复投递，重新申请并批准", {"history":["REJECTED","APPROVED"],"duplicateSequenceDelta":0}),
        ("并发退款","concurrentRefundsLeaveOneApplicationAndEarlyDecisionWaitsForProjection",
         "两个任务申请同一明细47021，对胜出方并发重放，审批早于等待投影", {"http":[201,409],"applications":1,"replays":2}),
        ("事件乱序重复","repeatedGapAndLateDuplicateNeverAdvanceProjectionTwice",
         "同任务按2、2、1、2、1投递，尾部重复STARTED", {"eventCount":2,"lastEventSeq":2,"intent":"REFUND"}),
    ], 1):
        yield dict(case_id=f"IT{n:02}", category=category, input=scenario, expected=expected,
                   runner="AgentFlowIntegrationTest#" + method, criterion="JUnit method passed, no skip")


def score(rows, live, additional, reports):
    """Combine independent runners without counting the second intent run twice."""
    data = json.loads(CASES_PATH.read_bytes()) + json.loads(CASES_PATH.with_name("agent_extension.json").read_bytes())
    fingerprint = hashlib.sha256(json.dumps(data, ensure_ascii=False).encode()).hexdigest()
    if live["fingerprints"]["agentCasesSha256"] != fingerprint:
        raise ValueError("Agent dataset mismatch")
    if live["fingerprints"]["corpusSha256"] != additional["fingerprints"]["corpusSha256"]:
        raise ValueError("Retrieval corpus mismatch")
    evidence = {}
    for run, path in [(live, EVAL_CASES), (additional, EVAL_CASES.with_name("qa_retrieval.json"))]:
        if hashlib.sha256(path.read_bytes()).hexdigest() != run["fingerprints"]["retrievalCasesSha256"]:
            raise ValueError("Retrieval dataset mismatch")
        for case in run["retrieval"]["cases"]:
            scores = case["methods"]["rerank"]
            evidence[case["caseId"]] = scores["recall@3"] == 1 if case["expected"] else not scores["top5"]
    flow = live["endToEnd"]
    if flow["infrastructureErrors"]:
        raise ValueError("Incomplete workflow measurement")
    for case in flow["cases"]:
        evidence[case["caseId"]] = case["strictPassed"]
    classes = {}
    for path in reports.glob("TEST-com.servicepilot.*.xml"):
        suite = ET.parse(path).getroot()
        if any(int(suite.attrib[key]) for key in ("errors", "failures", "skipped")):
            raise ValueError(f"Incomplete test suite: {path.name}")
        classes[suite.attrib["name"].split(".")[-1]] = {case.attrib["name"] for case in suite.findall("testcase")}
    for row in rows:
        if "#" not in row["runner"]:
            continue
        name, method = row["runner"].split("#")
        key = row["case_id"]
        if key.startswith("IT"):
            present = method in classes[name]
        else:
            index = int(key[-2:])
            present = any(test.startswith(method + "(") and test.endswith(f"[{index}]") for test in classes[name])
        if not present:
            raise ValueError(f"Missing Java test for {key}")
        evidence[key] = True
    if "benchmarkRunsAgainstRealServicesAndAuditsTheSafetyCases" not in classes["AgentFlowIntegrationTest"]:
        raise ValueError("Missing Java safety audit")
    if set(evidence) != {row["case_id"] for row in rows}:
        raise ValueError("Incomplete matrix")
    return {"runs": [live["runId"], additional["runId"]], "passed": sum(evidence.values()),
            "total": len(rows), "failed": [k for k,v in evidence.items() if not v], "verdicts": evidence}


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--reports", nargs=2, type=Path, metavar=("FULL", "RETRIEVAL"))
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    rows = list(matrix())
    if len(rows) != len({r["case_id"] for r in rows}):
        raise ValueError("Repeated case_id")
    result = rows
    if args.reports:
        full, extra = (json.loads(path.read_bytes()) for path in args.reports)
        result = score(rows, full, extra, JAVA.parents[2] / "target/surefire-reports")
    text = json.dumps(result, ensure_ascii=False, indent=2)
    if args.output:
        args.output.write_text(text + "\n", encoding="utf8")
    else:
        print(text)
