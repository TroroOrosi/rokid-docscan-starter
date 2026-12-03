"""Build the offline review summary from the final, question-bound scoring evidence."""

from decimal import Decimal, ROUND_HALF_UP


EXAMPLE_LIMITS = {"answer": 1000, "cause": 500, "knowledge": 500, "prevention": 500}


def valid_points(value: object) -> bool:
    return type(value) in (int, float) and 0 <= value <= 1_000_000


def example_text(example: object) -> dict | None:
    if not isinstance(example, dict) or example.keys() != EXAMPLE_LIMITS.keys():
        return None
    if any(not isinstance(example[k], str) or not 0 < len(example[k].strip()) <= limit
           for k, limit in EXAMPLE_LIMITS.items()):
        return None
    return {k: example[k].strip() for k in EXAMPLE_LIMITS}


def study_summary(target: int, items: list[dict], scores: dict, *, pending: bool) -> dict:
    summary = {"target_percent": target}
    if pending or any(item["status"] == "pending" for item in items):
        return {**summary, "status": "pending", "reason": "全問の解答を確認中です"}
    if not items or any(item["status"] != "ready" for item in items):
        return {**summary, "status": "unavailable", "reason": "全問の通常解答が揃うと得点を算出できます"}

    unavailable = {**summary, "status": "unavailable", "reason": "全問分の配点・採点結果を確認できません"}
    maximum = earned = Decimal(0)
    estimated = False
    examples = {}
    for item in items:
        qid = item["question_id"]
        score = scores.get(qid)
        if not isinstance(score, dict) or type(score.get("estimated")) is not bool:
            return unavailable
        if not valid_points(score.get("max_points")) or not valid_points(score.get("earned_points")):
            return unavailable
        possible, awarded = Decimal(str(score["max_points"])), Decimal(str(score["earned_points"]))
        if awarded > possible:
            return unavailable
        example = score.get("example")
        if example is not None:
            # A later question may give full credit for a correct method using an earlier wrong value.
            text = example_text(example)
            if target == 100 or not possible or text is None or text["answer"] == item["answer"].strip():
                return unavailable
            examples[qid] = text
        elif awarded < possible:
            return unavailable
        maximum += possible
        earned += awarded
        estimated |= score["estimated"]

    if not maximum:
        return unavailable
    if target < 100 and earned == maximum:
        return {**summary, "status": "unavailable", "reason": "解説できる誤答例を作成できませんでした"}
    percent = (100 * earned / maximum).quantize(Decimal("0.1"), rounding=ROUND_HALF_UP)
    return {**summary, "status": "ready", "earned_points": float(earned), "max_points": float(maximum),
            "result_percent": float(percent), "estimated": estimated, "examples": examples}
