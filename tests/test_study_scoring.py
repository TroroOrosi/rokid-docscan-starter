import pytest

from app.study_scoring import study_summary


def test_score_uses_printed_weights_partial_credit_and_decimal_points():
    items = [{"question_id": qid, "answer": answer, "status": "ready"}
             for qid, answer in [("q7", "20 m"), ("q3", "5 m"), ("q8", "補足")]]
    example = {"answer": "50 m", "cause": "縮尺を一桁誤った", "knowledge": "縮尺と単位",
               "prevention": "図上と実物の長さを同じ単位で比べる"}
    scores = {"q7": {"earned_points": 7.25, "max_points": 7.25, "estimated": False},
              "q3": {"earned_points": 1.5, "max_points": 5.25, "example": example, "estimated": True},
              "q8": {"earned_points": 0, "max_points": 0, "estimated": False}}
    review = study_summary(90, items, scores, pending=False)
    assert review == {"target_percent": 90, "status": "ready", "earned_points": 8.75, "max_points": 12.5,
                      "result_percent": 70, "estimated": True, "examples": {"q3": example}}


@pytest.mark.parametrize("score", [None, {}, {"earned_points": -1}, {"earned_points": True},
                                  {"max_points": float("nan")}, {"max_points": 0},
                                  {"earned_points": 101}, {"estimated": "yes"},
                                  {"earned_points": 70, "example": {"answer": "不明"}}])
def test_invalid_or_missing_score_never_reports_a_percentage(score):
    inputs = [{"question_id": "q1", "answer": "100", "status": "ready"}]
    evidence = {"earned_points": 100, "max_points": 100, "estimated": False}
    scores = {"q1": {**evidence, **score}} if score is not None else {}
    result = study_summary(70, inputs, scores, pending=False)
    assert result["status"] == "unavailable" and "result_percent" not in result


def test_partial_booklet_or_unfinished_comparison_never_gets_full_credit():
    first = {"question_id": "q1", "answer": "4", "status": "ready"}
    scores = {"q1": {"earned_points": 2, "max_points": 2, "estimated": False}}
    assert study_summary(100, [first], scores, pending=True)["status"] == "pending"
    for state, expected in [("pending", "pending"), ("needs_input", "unavailable"), ("needs_review", "unavailable")]:
        second = {"question_id": "q2", "answer": "", "status": state}
        result = study_summary(100, [first, second], scores, pending=False)
        assert result["status"] == expected and "earned_points" not in result


def test_wrong_value_carried_forward_can_receive_full_method_credit():
    items = [{"question_id": "q1", "answer": "3", "status": "ready"},
             {"question_id": "q2", "answer": "6", "status": "ready"}]
    detail = {"cause": "前問の数値を使った", "knowledge": "比例", "prevention": "元の値も確かめる"}
    scores = {"q1": {"earned_points": 0, "max_points": 1, "estimated": False, "example": {**detail, "answer": "5"}},
              "q2": {"earned_points": 9, "max_points": 9, "estimated": False, "example": {**detail, "answer": "10"}}}
    report = study_summary(90, items, scores, pending=False)
    assert report["earned_points"] == 9 and report["result_percent"] == 90
    assert report["examples"]["q2"]["answer"] == "10"
