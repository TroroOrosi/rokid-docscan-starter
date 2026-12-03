"""The offline answer bundle the glasses read (see
docs/superpowers/specs/2026-09-11-glasses-offline-answer-bundle-design.md)."""

import importlib
import json
import sqlite3
import time

import pytest
from fastapi.testclient import TestClient


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setenv("ROKID_DATA_DIR", str(tmp_path))
    monkeypatch.delenv("ROKID_ALLOW_REAL_EXAM_SOLVE", raising=False)
    import app.config as config
    importlib.reload(config)
    import app.db as db
    importlib.reload(db)
    import app.main as main
    importlib.reload(main)
    main.ensure_dirs()
    main.db.init_db()
    return TestClient(main.app)


def _session_with(client, pages, mode="study", **settings):
    doc_id = client.post("/v1/documents", json={"title": "t"}).json()["document_id"]
    for index, text in enumerate(pages):
        client.post(
            f"/v1/documents/{doc_id}/pages",
            data={"page_index": index, "ocr_text": text},
        )
    client.post(f"/v1/documents/{doc_id}/finalize")
    session_id = client.post(
        "/v1/exam-sessions",
        json={
            "mode": mode,
            "document_id": doc_id,
            "exam_type": "written",
            "answer_format": "mark",
            **settings,
        },
    ).json()["session_id"]
    return doc_id, session_id


PAGE = "\n".join([
    "第1問 次の問いに答えよ。",
    "問1 2x + 3 = 7 を解け。",
    "問2 その理由を述べよ。",
    "第2問 図を見て答えよ。",
])


@pytest.mark.parametrize("numbers", [list(range(1, 22)), [1000, 2026, 9999], [10000]])
def test_bundle_preserves_program_text_and_never_silently_drops_number_lists(client, numbers):
    from app import db

    _, session_id = _session_with(client, [PAGE])
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")
    bundle = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    qid = int(bundle["items"][0]["question_id"][1:])
    answer = '    total_cost += i\n    print("$x_1$")'
    with db.connect() as conn:
        conn.execute("INSERT INTO solutions(question_id, answer, answer_metadata_json) VALUES (?, ?, ?)",
                     (qid, answer, json.dumps({"answer_no": numbers})))
    item = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()["items"][0]
    assert item["answer"] == answer
    if numbers == [10000]:
        assert item["status"] == "needs_review" and "解答番号" in item["issue"]
    else:
        assert item["status"] == "ready"
        assert item["answer_no"] == numbers


def test_vector_answer_round_trip_and_invalid_stored_diagram(client):
    import json
    from app import db

    _, session_id = _session_with(client, [PAGE])
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")
    bundle = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    question_id = int(bundle["items"][0]["question_id"][1:])
    diagram = {"alt": "円", "aspect_ratio": 1, "elements": [
        {"type": "circle", "cx": 0.5, "cy": 0.5, "r": 0.3}]}
    with db.connect() as conn:
        conn.execute("INSERT INTO solutions(question_id, answer, diagrams_json) VALUES (?, '', ?)",
                     (question_id, json.dumps([diagram])))
    bundle = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    assert bundle["schema_version"] == 2
    assert bundle["items"][0]["status"] == "ready"
    assert bundle["items"][0]["answer"] == ""
    assert bundle["items"][0]["diagrams"] == [diagram]
    diagram["elements"][0]["filled"] = True
    with db.connect() as conn:
        conn.execute("UPDATE solutions SET diagrams_json = ? WHERE question_id = ?",
                     (json.dumps([diagram]), question_id))
    styled = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    assert styled["schema_version"] == 3
    assert styled["items"][0]["diagrams"] == [diagram]
    with db.connect() as conn:
        conn.execute("UPDATE solutions SET diagrams_json = '[{}]' WHERE question_id = ?", (question_id,))
    item = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()["items"][0]
    assert item["status"] == "failed" and "図" in item["issue"]
    with db.connect() as conn:
        conn.execute("UPDATE solutions SET diagrams_json = NULL, answer_metadata_json = ? WHERE question_id = ?",
                     (json.dumps({"answer_status": "needs_input", "missing_material": "図の寸法が不明"}), question_id))
    item = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()["items"][0]
    assert item["status"] == "needs_input" and item["issue"] == "図の寸法が不明"


def test_bundle_groups_sub_questions_under_their_section(client):
    _, session_id = _session_with(client, [PAGE])
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")

    body = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()

    assert body["schema_version"] == 1
    assert body["session_id"] == str(session_id)
    assert len(body["input_digest"]) == 64
    assert body["revision"] >= 1
    assert [(i["group_label"], i["question_label"]) for i in body["items"]] == [
        ("第1問", "問1"),
        ("第1問", "問2"),
        ("第2問", "全問"),
    ]
    assert body["items"][0]["group_id"] == "g1"
    assert body["items"][2]["group_id"] == "g2"
    assert all(i["question_id"].startswith("q") for i in body["items"])


def test_a_printed_sub_question_number_is_not_taken_for_the_mark_of_a_repeat():
    """The operator's trial of 2026-11-17: in nine booklets of mathematics 5 to 21 items each were shown as "1 " or
    "全問" where the paper prints (1), (2), (3). A repeated number gets "(2)" from the server so that it stays unique,
    and the label shown took every "(digits)" at the end for that mark. The row's body keeps the label as it was
    given: a number that the body ends with carries no mark."""
    from app.main import _printed_label

    assert _printed_label({"question_no": "(1)", "body_text": "第1問 (1)"}) == "(1)"
    assert _printed_label({"question_no": "1 (2)", "body_text": "1 (2)"}) == "1 (2)"
    assert _printed_label({"question_no": "10(3)", "body_text": "10(3)"}) == "10(3)"
    # the second "(1)" and the second "1 (2)" of a booklet: the mark is the server's
    assert _printed_label({"question_no": "(1)(2)", "body_text": "第2問 (1)"}) == "(1)"
    assert _printed_label({"question_no": "1 (2)(2)", "body_text": "1 (2)"}) == "1 (2)"
    assert _printed_label({"question_no": "問1(2)", "body_text": "第2問 問1"}) == "問1"
    # a row whose body is the page's text, as the older routes store it, is treated as before
    assert _printed_label({"question_no": "問1(2)", "body_text": "次の文章を読んで答えよ。"}) == "問1"
    assert _printed_label({"question_no": None, "body_text": None}) == ""


def test_unsolved_items_are_pending_with_no_answer_text(client):
    _, session_id = _session_with(client, [PAGE])
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")

    items = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()["items"]

    for item in items:
        if item["status"] != "ready":
            assert item["answer"] == ""
            assert item["issue"]


def test_a_section_without_sub_questions_becomes_one_whole_item(client):
    # tests/fixtures/answer_forms/cases.json stores each page as a single
    # line, so the segmenter yields the 第N問 heading alone. The group must
    # still carry one item, or AnswerBundle rejects the whole snapshot.
    _, session_id = _session_with(
        client, ["第1問 問1 頂点の y 座標を求めよ。 問2 最小値を答えよ。"]
    )
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")

    items = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()["items"]

    assert [(i["group_label"], i["question_label"]) for i in items] == [
        ("第1問", "全問"),
    ]


def test_digest_is_stable_and_revision_advances_when_an_answer_is_ingested(client):
    _, session_id = _session_with(client, [PAGE])
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")
    first = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()

    ingested = client.post(
        f"/v1/exam-sessions/{session_id}/solutions",
        json={"solutions": [{"problem_no": "問1", "answer": "x = 2"}]},
    )
    assert ingested.status_code == 200

    second = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()

    assert second["input_digest"] == first["input_digest"]
    assert second["revision"] > first["revision"]
    item = second["items"][0]
    assert (item["group_label"], item["question_label"]) == ("第1問", "問1")
    assert item["status"] == "ready"
    assert item["answer"] == "x = 2"


def test_reading_phase_is_409(client):
    _, session_id = _session_with(client, [PAGE])

    response = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle")

    assert response.status_code == 409
    assert "finalize-reading" in response.json()["detail"]


def test_real_mode_lock_is_409(client):
    # finalize-reading still segments/transitions in mode=real (it reveals
    # nothing); the lock is on answers, so it must reject the bundle itself.
    _, session_id = _session_with(client, [PAGE], mode="real")
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")

    response = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle")

    assert response.status_code == 409
    assert "locked" in response.json()["detail"]


def test_unknown_session_is_404(client):
    assert client.get("/v1/exam-sessions/9999/answer-bundle").status_code == 404


def test_items_without_a_group_heading_fall_back_to_one_default_group(client):
    # No 大問N / 第N問 heading anywhere on the page: _answer_groups opens the
    # synthesized "全体" default group instead of leaving the first row
    # groupless.
    page = "\n".join([
        "問1 2x + 3 = 7 を解け。",
        "問2 その理由を述べよ。",
    ])
    _, session_id = _session_with(client, [page])
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")

    items = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()["items"]

    assert [(i["group_id"], i["group_label"], i["question_label"]) for i in items] == [
        ("g1", "全体", "問1"),
        ("g1", "全体", "問2"),
    ]


# --- FS-65: 未対応要素を落としたREADYを禁止 ----------------------------------


def _ingest(client, session_id, answer):
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")
    posted = client.post(
        f"/v1/exam-sessions/{session_id}/solutions",
        json={"solutions": [{"problem_no": "問1", "answer": answer}]},
    )
    assert posted.status_code == 200
    body = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    return next(i for i in body["items"] if i["question_label"] == "問1")


def test_a_latex_fraction_reaches_the_operator_as_writable_text(client):
    _, session_id = _session_with(client, [PAGE])
    item = _ingest(client, session_id, chr(92) + "frac{1}{2}")
    assert item["status"] == "ready"
    assert item["answer"] == "(1/2)"


@pytest.mark.parametrize("answer, expected", [
    ("{−1, 1}", "{−1, 1}"),
    ("function f() { return 1; }", "function f() { return 1; }"),
    (r"\text{速さ} = 2 \mathrm{m/s}", "速さ = 2 m/s"),
    (r"\frac{\mathrm{kg}}{2}", "((kg)/2)"),
])
def test_answer_bundle_preserves_braces_and_removes_only_latex_groups(client, answer, expected):
    _, session_id = _session_with(client, [PAGE])
    item = _ingest(client, session_id, answer)
    assert item["status"] == "ready"
    assert item["answer"] == expected
    assert item["issue"] == ""


def test_an_answer_with_a_table_is_not_reported_ready(client):
    """The HUD renders characters, not columns. Reporting this ready would put
    a row of pipes in front of the operator and call it an answer."""
    _, session_id = _session_with(client, [PAGE])
    item = _ingest(client, session_id, "| a | b |\n|---|---|\n| 1 | 2 |")
    assert item["status"] == "needs_review"
    assert "表" in item["issue"]
    # The text is still carried: a partial answer beats no answer.
    assert item["answer"]


@pytest.mark.parametrize("source, issue_fragment", [
    pytest.param(
        "項目 | 値\n--- | ---\n質量 | 2",
        "表", id="table-without-outer-pipes"),
    pytest.param(
        "| 項目 | 値\n| --- | ---\n| 質量 | 2",
        "表", id="table-leading-pipe-only"),
    pytest.param(
        "項目 | 値 |\n--- | --- |\n質量 | 2 |",
        "表", id="table-trailing-pipe-only"),
    pytest.param(
        "| 式 | 値\n| --- | ---\n| `a|b` | 1",
        "表", id="table-with-code-pipe"),
    pytest.param(
        "| 日本語の見出し | 詳しい記述 |\n| --- | --- |\n"
        "| 条件 | このセルには測定した値だけでなく条件と理由を含めます。"
        "途中で文章を短くせず、同じ行に属する説明を最後まで残します。"
        "計算結果は $x^2=4$ であり、表の列と行の対応も確認する必要があります。 |",
        "表", id="table-long-japanese-cell-with-math"),
    pytest.param(
        r"計算すると $A=\begin{pmatrix}1 & \frac{1}{2}\\x^2 & -3\end{pmatrix}B=C$ となる。",
        r"\begin", id="matrix-dollar-delimiter-and-surrounding-expression"),
    pytest.param(
        "次の等式を得る。\n"
        r"\[A=\begin{bmatrix}\frac{a+1}{2} & x^{12}\\-3 & 4\end{bmatrix}+I\]"
        "\nこれを代入する。",
        r"\begin", id="matrix-display-delimiter-fraction-and-power"),
    pytest.param(
        r"A=\begin{matrix}\frac{1}{2} & x^2\\3 & 4\end{matrix}, AB=C",
        r"\begin", id="matrix-without-math-delimiter"),
    pytest.param(
        r"A''=\begin{pmatrix}\frac{1}{2}&x^2\end{pmatrix}B''",
        r"\begin", id="matrix-between-double-primed-variables"),
    pytest.param(
        r"\[M=\begin{array}{cc}\frac{1}{2} & x^{2}\\3 & 4\end{array}\]",
        r"\begin", id="array-keeps-column-specification"),
])
def test_structured_source_is_preserved_in_review_bundle_and_storage(client, source, issue_fragment):
    from app import db

    _, session_id = _session_with(client, [PAGE])
    item = _ingest(client, session_id, source)
    bundle = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    question_id = int(item["question_id"][1:])
    with db.connect() as conn:
        saved = conn.execute(
            "SELECT answer FROM solutions WHERE question_id = ? ORDER BY id DESC LIMIT 1",
            (question_id,),
        ).fetchone()
    assert saved["answer"] == source
    assert bundle["schema_version"] == 1
    assert item["answer"] == source
    assert item["status"] == "needs_review"
    assert issue_fragment in item["issue"]


@pytest.mark.parametrize("source, expected", [
    pytest.param(
        "```tex\n" + r"A=\begin{pmatrix}\frac{1}{2} & x^2\\3 & 4\end{pmatrix}" + "\n```",
        r"A=\begin{pmatrix}\frac{1}{2} & x^2\\3 & 4\end{pmatrix}",
        id="fenced-matrix-is-literal"),
    pytest.param(
        r"`$A=\begin{pmatrix}\frac{1}{2} & x^2\\3 & 4\end{pmatrix}$`",
        r"$A=\begin{pmatrix}\frac{1}{2} & x^2\\3 & 4\end{pmatrix}$",
        id="inline-matrix-is-literal"),
    pytest.param(
        "```text\n項目 | 値\n--- | ---\n質量 | 2\n```",
        "項目 | 値\n--- | ---\n質量 | 2",
        id="fenced-table-is-literal"),
    pytest.param(
        "`| 項目 | 値 |`",
        "| 項目 | 値 |",
        id="inline-table-row-is-literal"),
    pytest.param(
        "`項目 | 値`\n`--- | ---`\n`質量 | 2`",
        "項目 | 値\n--- | ---\n質量 | 2",
        id="individually-inline-coded-table-rows-are-literal"),
])
def test_structured_source_in_code_remains_ready_with_literal_contents(client, source, expected):
    from app import db

    _, session_id = _session_with(client, [PAGE])
    item = _ingest(client, session_id, source)
    bundle = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    question_id = int(item["question_id"][1:])
    with db.connect() as conn:
        saved = conn.execute(
            "SELECT answer FROM solutions WHERE question_id = ? ORDER BY id DESC LIMIT 1",
            (question_id,),
        ).fetchone()
    assert saved["answer"] == source
    assert bundle["schema_version"] == 1
    assert item["answer"] == expected
    assert item["status"] == "ready"
    assert item["issue"] == ""


def test_unknown_notation_is_named_and_kept_out_of_ready(client):
    _, session_id = _session_with(client, [PAGE])
    item = _ingest(client, session_id, chr(92) + "begin{array}{c}1" + chr(92) + "end{array}")
    assert item["status"] == "needs_review"
    assert chr(92) + "begin" in item["issue"]


def test_an_answer_two_reads_disagreed_on_is_shown_for_review_with_its_reason_and_still_carries_the_answer(client):
    """The glasses render such an item as the review mark, the reason and the answer (AnswerReader)."""
    from app import db

    _, session_id = _session_with(client, [PAGE])
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")
    bundle = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    qid = int(bundle["items"][0]["question_id"][1:])
    with db.connect() as conn:
        conn.execute("INSERT INTO solutions(question_id, answer, answer_metadata_json) VALUES (?, ?, ?)",
                     (qid, "④", json.dumps({"answer_status": "ready", "review_note": "2回の読みで不一致。他方：②"}, ensure_ascii=False)))
    item = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()["items"][0]
    assert (item["status"], item["answer"], item["issue"]) == ("needs_review", "④", "2回の読みで不一致。他方：②")


def test_a_review_note_survives_beside_an_element_the_display_cannot_carry(client):
    """A figure left out at intake must still be named when the text also holds a table."""
    from app import db

    _, session_id = _session_with(client, [PAGE])
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")
    bundle = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    qid = int(bundle["items"][0]["question_id"][1:])
    with db.connect() as conn:
        conn.execute("INSERT INTO solutions(question_id, answer, answer_metadata_json) VALUES (?, ?, ?)",
                     (qid, "| a | b |\n|---|---|\n| 1 | 2 |",
                      json.dumps({"answer_status": "ready", "review_note": "図の形式を表示できません"}, ensure_ascii=False)))
    item = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()["items"][0]
    assert item["status"] == "needs_review" and item["answer"]
    assert "表" in item["issue"] and item["issue"].endswith("。図の形式を表示できません")


def test_input_digest_changes_for_image_bytes_even_with_identical_phash_and_ocr(client, tmp_path):
    from app import db, main
    doc_id, session_id = _session_with(client, [PAGE])
    path = tmp_path / "same-path.png"
    path.write_bytes(b"first-original")
    with db.connect() as conn:
        conn.execute("UPDATE pages SET image_path = ?, phash = 'same', ocr_md5 = 'same' WHERE document_id = ?",
                     (str(path), doc_id))
        session = conn.execute("SELECT * FROM exam_sessions WHERE id = ?", (session_id,)).fetchone()
        first = main._answer_input_digest(conn, session)
        assert first == main._answer_input_digest(conn, session)
        path.write_bytes(b"other-original")
        assert first != main._answer_input_digest(conn, session)


def test_input_digest_includes_vision_text_not_only_ocr(client):
    from app import db, main
    doc_id, session_id = _session_with(client, [PAGE])
    with db.connect() as conn:
        session = conn.execute("SELECT * FROM exam_sessions WHERE id = ?", (session_id,)).fetchone()
        first = main._answer_input_digest(conn, session)
        conn.execute("UPDATE pages SET vision_text = 'changed diagram' WHERE document_id = ?", (doc_id,))
        assert first != main._answer_input_digest(conn, session)


def test_audio_digest_works_without_python_311_file_digest(client, tmp_path, monkeypatch):
    import hashlib
    from app import db, main
    _, session_id = _session_with(client, [PAGE])
    path = tmp_path / "original.wav"
    path.write_bytes(b"audio original")
    monkeypatch.delattr(hashlib, "file_digest", raising=False)
    with db.connect() as conn:
        conn.execute("UPDATE exam_sessions SET audio_path = ? WHERE id = ?", (str(path), session_id))
        session = conn.execute("SELECT * FROM exam_sessions WHERE id = ?", (session_id,)).fetchone()
        first = main._answer_input_digest(conn, session)
        path.write_bytes(b"audio changed")
        assert first != main._answer_input_digest(conn, session)


def test_failed_solve_is_persisted_without_leaking_exception_text(client, monkeypatch):
    from app import main
    _, session_id = _session_with(client, [PAGE])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    def fail(**_):
        raise RuntimeError("private OCR text and credential must not be returned")
    monkeypatch.setattr(main, "solve_with_fallback", fail)
    assert client.post(f"/v1/exam-sessions/{session_id}/finalize-reading").status_code == 200
    first = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    assert all(item["status"] == "failed" for item in first["items"])
    assert "private OCR" not in str(first)
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")
    second = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    assert second["revision"] > first["revision"]


def test_uncertain_browser_send_stops_batch_before_other_questions(client, monkeypatch):
    from app import main
    from app.solvers.chatgpt_web import ChatGptWebUncertain
    _, session_id = _session_with(client, ["問1 2+2を求めよ。\n問2 3+3を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    calls = []
    def fail(**_):
        calls.append(1)
        raise ChatGptWebUncertain("send needs inspection")
    monkeypatch.setattr(main, "solve_with_fallback", fail)
    assert client.post(f"/v1/exam-sessions/{session_id}/finalize-reading").status_code == 200
    assert len(calls) == 1
    body = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    assert body["items"][0]["status"] == "failed"
    assert "再送" in body["items"][0]["issue"]
    assert any(item["status"] == "pending" for item in body["items"][1:])


CHAT_LOST_ISSUE = "教科のチャットへ戻れません。新しいチャットは作っていません"


def test_a_lost_subject_chat_stops_the_batch_and_says_why(client, monkeypatch):
    # Every later question would cost ATTEMPTS page loads and end the same way.
    from app import main
    from app.solvers.chatgpt_web import ChatGptWebChatLost
    _, session_id = _session_with(client, ["問1 2+2を求めよ。\n問2 3+3を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    calls = []
    def lost(**_):
        calls.append(1)
        raise ChatGptWebChatLost("could not return to the subject's chat")
    monkeypatch.setattr(main, "solve_with_fallback", lost)
    assert client.post(f"/v1/exam-sessions/{session_id}/finalize-reading").status_code == 200
    assert len(calls) == 1
    body = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    assert body["items"][0]["status"] == "failed"
    assert body["items"][0]["issue"] == CHAT_LOST_ISSUE
    assert any(item["status"] == "pending" for item in body["items"][1:])


def test_bundle_keeps_items_and_revision_in_one_snapshot(client, monkeypatch):
    """Concurrent committed answers cannot lend their revision to older items.

    WAL is enabled only in this fixture to commit deterministically while the
    read is paused, without timing assumptions or changing production settings.
    """
    from app import db, main

    _, session_id = _session_with(client, [PAGE])
    client.post(f"/v1/exam-sessions/{session_id}/finalize-reading")
    url = f"/v1/exam-sessions/{session_id}/answer-bundle"
    before = client.get(url).json()
    question_id = int(before["items"][0]["question_id"][1:])
    with db.connect() as conn:
        assert conn.execute("PRAGMA journal_mode=WAL").fetchone()[0] == "wal"
    original_revision = main._answer_revision
    inserted = False

    def publish_answer_during_snapshot(conn, selected_session):
        nonlocal inserted
        if not inserted:
            inserted = True
            with db.connect() as writer:
                writer.execute("INSERT INTO solutions(question_id, answer) VALUES (?, ?)",
                               (question_id, "new concurrent answer"))
        return original_revision(conn, selected_session)

    monkeypatch.setattr(main, "_answer_revision", publish_answer_during_snapshot)
    during = client.get(url).json()
    after = client.get(url).json()
    assert inserted
    assert during == before
    assert after["items"][0]["answer"] == "new concurrent answer"
    assert after["revision"] > during["revision"]
    assert after["input_digest"] == during["input_digest"]


def test_background_finalize_publishes_each_answer_before_the_batch_ends(client, monkeypatch):
    """RP-15: the glasses read saved 小問 while later ones are still solving."""
    import threading
    import time

    from app import main
    from app.solvers.base import SolveResult

    _, session_id = _session_with(client, ["問1 2+2を求めよ。\n問2 3+3を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    second_may_finish = threading.Event()
    calls = []

    class Solver:
        name = "test-provider"

    def solve(*, question):
        calls.append(question.question_id)
        if len(calls) == 2:
            assert second_may_finish.wait(5)
        return SolveResult(answer=f"answer {len(calls)}"), Solver()

    monkeypatch.setattr(main, "solve_with_fallback", solve)
    url = f"/v1/exam-sessions/{session_id}/answer-bundle"
    finalize = f"/v1/exam-sessions/{session_id}/finalize-reading?solve=background"
    body = client.post(finalize).json()
    assert body["status"] == "reviewing" and body["solving"] == "background"

    def statuses():
        response = client.get(url)  # 409 while the answers are being made
        return [item["status"] for item in response.json()["items"]] if response.status_code == 200 else []

    deadline = time.monotonic() + 5
    while statuses() != ["ready", "pending"] and time.monotonic() < deadline:
        time.sleep(0.01)
    partial = client.get(url).json()
    assert [i["status"] for i in partial["items"]] == ["ready", "pending"]
    # A repeated call while the batch runs must not start a second browser user.
    assert client.post(finalize).json()["solving"] == "background"
    second_may_finish.set()
    while statuses() != ["ready", "ready"] and time.monotonic() < deadline:
        time.sleep(0.01)
    final = client.get(url).json()
    assert [i["status"] for i in final["items"]] == ["ready", "ready"]
    assert final["revision"] > partial["revision"]
    assert len(calls) == 2


def test_finalize_without_background_still_solves_before_returning(client, monkeypatch):
    from app import main
    from app.solvers.base import SolveResult

    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")

    class Solver:
        name = "test-provider"

    monkeypatch.setattr(main, "solve_with_fallback", lambda **_: (SolveResult(answer="4"), Solver()))
    body = client.post(f"/v1/exam-sessions/{session_id}/finalize-reading").json()
    assert body["server_solved"] == 1 and "solving" not in body


def _background_finalize_and_wait(client, session_id, done, *, target=None):
    import time

    url = f"/v1/exam-sessions/{session_id}/answer-bundle"
    params = {"solve": "background"}
    if target is not None:
        params["target_score_percent"] = target
    body = client.post(f"/v1/exam-sessions/{session_id}/finalize-reading", params=params).json()
    assert body["solving"] == "background"
    if target is not None:
        assert body["target_score_percent"] == target
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        response = client.get(url)
        if response.status_code == 200 and done(response.json()["items"]):
            return response.json()
        time.sleep(0.01)
    raise AssertionError("background batch did not finish")


def _replies(*rows):
    """answer_all's shape: (item, SolveResult or the error that item raised)."""
    from app.solvers.base import SolveResult

    return [({"group": group, "label": label, "pages": pages},
             SolveResult(answer=answer) if isinstance(answer, str) else answer)
            for group, label, pages, answer in rows]


@pytest.mark.parametrize(("target", "awarded", "percent"), [(100, 3, 100), (90, 2, 90), (70, 0, 70)])
def test_study_score_from_session_through_finalized_offline_bundle(client, monkeypatch, target, awarded, percent):
    from app import main

    previous = 70 if target == 100 else 100
    _, sid = _session_with(client, ["問1 長方形の周長を求めよ。\n問2 面積を求めよ。"],
                           mode="mock", target_score_percent=previous)
    url = f"/v1/exam-sessions/{sid}"
    assert client.get(url).json()["target_score_percent"] == previous
    assert client.get(url + "/answer-bundle").status_code == 409
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    calls = []
    example = {"answer": "14 cm²", "cause": "周長の式を面積にも使った", "knowledge": "長方形の面積と周長",
               "prevention": "求める量と単位を確かめ、縦と横を掛ける"}

    def answer_all(question):
        calls.append(question.target_score_percent)
        replies = _replies(("第1問", "問1", [1], "14 cm"), ("第1問", "問2", [1], "12 cm²"))
        for (_, result), possible, earned in zip(replies, [7, 3], [7, awarded]):
            result.extras["study_score"] = {"max_points": possible, "earned_points": earned,
                                            "estimated": target == 90,
                                            **({"example": example} if earned < possible else {})}
        return replies

    monkeypatch.setattr(main, "_answer_all", answer_all)
    bundle = _background_finalize_and_wait(client, sid, lambda items: all(i["status"] == "ready" for i in items),
                                           target=target)
    first, second = bundle["items"]
    assert [first["answer"], second["answer"]] == ["14 cm", "12 cm²"]
    assert "example" not in second and "study_score" not in second
    assert bundle["study_review"] == {"target_percent": target, "status": "ready", "result_percent": percent,
                                      "earned_points": 7 + awarded, "max_points": 10, "estimated": target == 90,
                                      "examples": {second["question_id"]: example} if target < 100 else {}}
    # The durable latest solution and session settings survive a fresh API client and a repeated finalize.
    reopened = TestClient(main.app)
    retry = reopened.post(url + "/finalize-reading", params={"solve": "background", "target_score_percent": previous})
    assert retry.json()["target_score_percent"] == target
    assert reopened.get(url).json()["target_score_percent"] == target
    assert reopened.get(url + "/answer-bundle").json() == bundle
    assert calls == [target]


def test_study_setting_is_opt_in_and_scoped_to_permitted_sessions(client):
    normal = client.post("/v1/exam-sessions", json={}).json()
    assert "target_score_percent" not in normal
    for value in [80, "90", True, 70.5]:
        assert client.post("/v1/exam-sessions", json={"target_score_percent": value}).status_code in (400, 422)
    assert client.post("/v1/exam-sessions", json={"mode": "real", "target_score_percent": 90}).status_code == 400


def test_finalize_target_validation_and_legacy_sessions(client):
    _, sid = _session_with(client, [PAGE])
    url = f"/v1/exam-sessions/{sid}/finalize-reading"
    for value in ("80", "90.5", "true"):
        assert client.post(url, params={"target_score_percent": value}).status_code == 422
    assert "target_score_percent" not in client.post(url).json()
    assert "target_score_percent" not in client.post(url, params={"target_score_percent": 90}).json()

    _, sid = _session_with(client, [PAGE], mode="real")
    url = f"/v1/exam-sessions/{sid}/finalize-reading"
    for value in (70, 90):
        assert client.post(url, params={"target_score_percent": value}).status_code == 400
    result = client.post(url, params={"target_score_percent": 100}).json()
    assert result["locked"] and "target_score_percent" not in result

    _, sid = _session_with(client, [PAGE], exam_type="listening")
    result = client.post(f"/v1/exam-sessions/{sid}/finalize-reading", params={"target_score_percent": 70}).json()
    assert result["status"] == "reviewing" and "target_score_percent" not in result


def test_retake_keeps_target_and_cannot_mix_grades_from_two_readings(client, monkeypatch):
    from app import main

    doc, sid = _session_with(client, ["問1 長さ。\n問2 面積。"], target_score_percent=100)
    url = f"/v1/exam-sessions/{sid}"
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    targets = []

    def answer(question):
        targets.append(question.target_score_percent)
        replies = _replies(("第1問", "問1", [1], "5 m"), ("第1問", "問2", [1], "6 m²"))
        for _, result in replies:
            result.extras["study_score"] = {"earned_points": 5, "max_points": 5, "estimated": False}
        return replies[:1] if len(targets) == 2 else replies

    monkeypatch.setattr(main, "_answer_all", answer)
    ready = lambda items: items and all(item["status"] == "ready" for item in items)  # noqa: E731
    first = _background_finalize_and_wait(client, sid, ready)
    assert first["study_review"]["max_points"] == 10
    assert client.post(url + "/retake").status_code == 200
    assert client.get(url + "/answer-bundle").status_code == 409
    assert client.post(f"/v1/documents/{doc}/finalize").status_code == 200
    second = _background_finalize_and_wait(client, sid, ready)
    assert targets == [100, 100]
    assert second["study_review"]["status"] == "unavailable"
    assert "earned_points" not in second["study_review"]
    assert second["items"][1]["answer"] == first["items"][1]["answer"]


def test_new_retake_target_owns_its_scores_while_the_old_read_is_comparing(client, monkeypatch):
    import threading
    from app import main

    doc, sid = _session_with(client, ["問1 長さ。\n問2 面積。"], target_score_percent=90)
    url = f"/v1/exam-sessions/{sid}"
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    showed_first, finish_comparison = threading.Event(), threading.Event()
    calls = []

    def answer(question):
        calls.append(question.target_score_percent)
        replies = _replies(("第1問", "問1", [1], "5 m"), ("第1問", "問2", [1], "6 m²"))
        for _, result in replies:
            result.extras["study_score"] = {"earned_points": 5, "max_points": 5, "estimated": False}
        if len(calls) == 1:
            return replies
        if len(calls) == 2:
            question.on_first_read(replies)
            showed_first.set()
            assert finish_comparison.wait(10)
            return replies
        # Only the first revised answer is present. The late comparison of the previous capture has
        # supplied a full-credit score for the second row, which must not complete this retake's grade.
        first = replies[0][1]
        first.answer = "4 m"
        first.extras["study_score"].update(earned_points=2, example={
            "answer": "2 m", "cause": "辺を一辺だけ数えた", "knowledge": "同じ長さの辺",
            "prevention": "対応する辺を両方数える",
        })
        return replies[:1]

    def finalize(target, mark=None):
        params = {"solve": "background", "target_score_percent": target}
        if mark is not None:
            params["retake_mark"] = mark
        return client.post(url + "/finalize-reading", params=params)

    monkeypatch.setattr(main, "_answer_all", answer)
    assert client.get(url).json()["retake_mark"] == 0
    _background_finalize_and_wait(client, sid, lambda items: all(i["status"] == "ready" for i in items), target=100)
    first_retake = client.post(url + "/retake", params={"retake_mark": 0}).json()["retake_mark"]
    assert first_retake > 0 and client.get(url).json()["retake_mark"] == first_retake
    assert finalize(100).status_code == 409  # older client, retake document still open
    assert client.post(url + "/retake").json()["retake_mark"] == first_retake
    assert client.post(url + "/retake", params={"retake_mark": 0}).json()["retake_mark"] == first_retake
    assert client.post(url + "/retake", params={"retake_mark": first_retake}).status_code == 409
    assert client.post(f"/v1/documents/{doc}/finalize").status_code == 200
    assert finalize(90, 0).status_code == 409  # the prior round arrives after the document was frozen
    try:
        assert finalize(100, first_retake).json()["target_score_percent"] == 100
        assert showed_first.wait(5)
        assert finalize(90, first_retake).json()["target_score_percent"] == 100
        second_retake = client.post(url + "/retake", params={"retake_mark": first_retake}).json()["retake_mark"]
        assert second_retake > first_retake
        assert client.post(url + "/retake", params={"retake_mark": 0}).status_code == 409
        assert client.post(f"/v1/documents/{doc}/finalize").status_code == 200
        assert finalize(100, first_retake).status_code == 409
        assert finalize(70, second_retake).json()["target_score_percent"] == 70
        assert finalize(90, second_retake).json()["target_score_percent"] == 70
        assert client.get(url + "/answer-bundle").status_code == 409
    finally:
        finish_comparison.set()
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        response = client.get(url + "/answer-bundle")
        if response.status_code == 200:
            break
        time.sleep(0.01)
    assert response.status_code == 200
    assert calls == [100, 100, 70]
    bundle = response.json()
    assert [i["answer"] for i in bundle["items"]] == ["4 m", "6 m²"]
    assert bundle["study_review"]["target_percent"] == 70
    assert bundle["study_review"]["status"] == "unavailable"
    assert "earned_points" not in bundle["study_review"]
    late_retake = client.post(url + "/retake", params={"retake_mark": first_retake})
    assert late_retake.json()["already"] and late_retake.json()["retake_mark"] == second_retake
    assert client.get(url + "/answer-bundle").json() == bundle


def test_each_retake_has_a_new_mark_even_if_the_last_attempt_saved_no_new_solution(client, monkeypatch):
    from app import db, main

    doc, sid = _session_with(client, [PAGE])
    url = f"/v1/exam-sessions/{sid}"
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    calls = []

    def answer(question):
        calls.append(question.target_score_percent)
        if len(calls) > 1:
            raise ValueError("この撮り直しを読み取れませんでした")
        return _replies(("第1問", "問1", [1], "4"))

    monkeypatch.setattr(main, "_answer_all", answer)
    _background_finalize_and_wait(client, sid, lambda items: bool(items), target=100)
    with db.connect() as conn:
        original_solution = conn.execute("SELECT MAX(id) FROM solutions").fetchone()[0]
    first = client.post(url + "/retake").json()["retake_mark"]
    assert client.post(f"/v1/documents/{doc}/finalize").status_code == 200
    _background_finalize_and_wait(client, sid, lambda items: bool(items), target=90)
    with db.connect() as conn:
        assert conn.execute("SELECT MAX(id) FROM solutions").fetchone()[0] == original_solution
        # A session started on a server that only stored the solution watermark can also resume.
        state = json.loads(conn.execute("SELECT retake_json FROM exam_sessions WHERE id = ?", (sid,)).fetchone()[0])
        del state["retake_mark"]
        conn.execute("UPDATE exam_sessions SET retake_json = ? WHERE id = ?", (json.dumps(state), sid))
    assert client.get(url).json()["retake_mark"] == first
    second = client.post(url + "/retake").json()["retake_mark"]
    assert second > first and client.get(url).json()["retake_mark"] == second
    assert client.post(f"/v1/documents/{doc}/finalize").status_code == 200
    delayed = client.post(url + "/finalize-reading", params={"solve": "background", "target_score_percent": 90,
                                                             "retake_mark": first})
    assert delayed.status_code == 409 and calls == [100, 90]
    assert client.get(url).json()["phase"] == "reading"


def test_finalize_recovery_before_any_deck_rows_reuses_the_original_target(client, monkeypatch):
    import threading
    from app import main

    _, sid = _session_with(client, [PAGE])
    url = f"/v1/exam-sessions/{sid}"
    monkeypatch.setenv("ROKID_SOLVER", "codex-cli")
    monkeypatch.setattr(main, "chatgpt_send_enabled", lambda: False)
    finished = threading.Event()
    worker = main._solve_deck_in_background

    def observed_worker(*args):
        try:
            worker(*args)
        finally:
            finished.set()

    monkeypatch.setattr(main, "_solve_deck_in_background", observed_worker)
    first = client.post(url + "/finalize-reading", params={"solve": "background", "target_score_percent": 90})
    assert first.json()["target_score_percent"] == 90 and finished.wait(5)
    assert client.get(url).json()["questions"] == []
    calls = []

    def answer(question):
        calls.append(question.target_score_percent)
        return _replies(("第1問", "問1", [1], "4"))

    finished.clear()
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    monkeypatch.setattr(main, "_answer_all", answer)
    retried = client.post(url + "/finalize-reading", params={"solve": "background", "target_score_percent": 70})
    assert retried.json()["target_score_percent"] == 90 and finished.wait(5)
    assert calls == [90]
    assert client.get(url + "/answer-bundle").json()["study_review"]["target_percent"] == 90


def test_one_message_names_and_answers_the_whole_deck(client, monkeypatch):
    """9/29: the next message went out before anything was answered. Now one does it all."""
    from app import main

    _, session_id = _session_with(client, ["問1 Choose\n(1) a\n(2) b"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    asked, per_question = [], []

    def answer_all(question):
        asked.append(question)
        return _replies(("第1問", "問1", [1], "④"), ("第1問", "問2", [1, 99], "②"),
                        ("第2問", "問1", [], "③"), ("", "", [1], "x"))

    monkeypatch.setattr(main, "_answer_all", answer_all)
    monkeypatch.setattr(main, "solve_with_fallback", lambda **_: per_question.append(1))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: all(i["status"] == "ready" for i in items))
    assert [(i["group_label"], i["question_label"], i["answer"]) for i in bundle["items"]] == [
        ("第1問", "問1", "④"), ("第1問", "問2", "②"), ("第2問", "問1", "③"),
        ("第2問", "P1 項目4（印字なし）", "x")]
    assert len(asked) == 1 and per_question == []
    assert asked[0].chat_key == f"session:{session_id}" and asked[0].document_pages

    # A repeated finalize after the answers are in asks nothing again.
    _background_finalize_and_wait(
        client, session_id, lambda items: all(i["status"] == "ready" for i in items))
    assert len(asked) == 1


def test_the_reply_shape_the_model_may_use_still_lands_on_the_right_rows(client, monkeypatch):
    """Audit 2026-09-29: one 問 with two answer slots, the 大問 repeated in the
    label, and an answer for a whole 大問 with no label of its own."""
    from app import main

    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    monkeypatch.setattr(main, "_answer_all", lambda question: _replies(
        ("第1問", "問3", [1], "4"), ("第1問", "問3", [1], "2"),
        ("第2問", "第2問 問1", [1], "⑤"), ("第3問", "", [1], "図")))
    monkeypatch.setattr(main, "solve_with_fallback", lambda **_: pytest.fail("per-question send"))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and all(i["status"] != "pending" for i in items))
    assert [(i["group_label"], i["question_label"], i["status"], i["answer"])
            for i in bundle["items"]] == [
        ("第1問", "問3", "ready", "4"), ("第1問", "問3", "ready", "2"),
        ("第2問", "問1", "ready", "⑤"), ("第3問", "全問", "ready", "図")]


def test_a_kanji_numbered_group_stays_a_group(client, monkeypatch):
    """Run 4b (2026-09-30): "第一問" was folded into its labels and shown as one 全体."""
    from app import main

    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    monkeypatch.setattr(main, "_answer_all", lambda question: _replies(
        ("第一問", "問一（一）", [1], "4"), ("第一問", "問一（二）", [1], "2"),
        ("大問二", "問1", [1], "⑤")))
    monkeypatch.setattr(main, "solve_with_fallback", lambda **_: pytest.fail("per-question send"))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and all(i["status"] != "pending" for i in items))
    assert [(i["group_label"], i["question_label"], i["answer"]) for i in bundle["items"]] == [
        ("第一問", "問一（一）", "4"), ("第一問", "問一（二）", "2"), ("大問二", "問1", "⑤")]


@pytest.mark.parametrize("error, status, issue", [
    ("limit", "failed", "ChatGPTの利用制限です。解除後に再開してください"),
    ("busy", "pending", "別の解析がブラウザを使用中です。自動で再試行します"),
    ("no chrome", "pending", "ChatGPTへ送れませんでした。自動で再試行します")])
def test_a_limit_or_a_busy_browser_says_so_on_the_glasses(client, monkeypatch, error, status, issue):
    from app import main
    from app.solvers.chatgpt_web import ChatGptWebBusy, ChatGptWebError, ChatGptWebRateLimit

    monkeypatch.setattr(main, "PRESEND_RETRY_S", 0)  # nothing sent: tried again, then shown
    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")

    def answer_all(question):
        raise (ChatGptWebRateLimit("usage limit") if error == "limit"
               else ChatGptWebBusy("browser is busy; no message sent") if error == "busy"
               else ChatGptWebError("no Chrome on http://127.0.0.1:9222"))

    monkeypatch.setattr(main, "_answer_all", answer_all)
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items[0]["issue"] == issue)
    assert bundle["items"][0]["status"] == status


def test_a_failure_before_anything_was_sent_is_tried_again(client, monkeypatch):
    """No PC at the venue: an unreachable Chrome must not cost the subject."""
    from app import main
    from app.solvers.chatgpt_web import ChatGptWebError, ChatGptWebUncertain

    monkeypatch.setattr(main, "PRESEND_RETRY_S", 0)
    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    calls = []

    def answer_all(question):
        calls.append(1)
        if len(calls) < 3:
            raise ChatGptWebError("no Chrome on http://127.0.0.1:9222")
        return _replies(("第1問", "問1", [1], "4"))

    monkeypatch.setattr(main, "_answer_all", answer_all)
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and all(i["status"] == "ready" for i in items))
    assert len(calls) == 3 and bundle["items"][0]["answer"] == "4"

    # After a send whose outcome is unknown, never again.
    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    calls.clear()

    def uncertain(question):
        calls.append(1)
        raise ChatGptWebUncertain("send outcome unknown")

    monkeypatch.setattr(main, "_answer_all", uncertain)
    _background_finalize_and_wait(client, session_id, lambda items: items[0]["status"] == "failed")
    assert len(calls) == 1


def test_a_failure_that_sent_nothing_is_answered_later_without_the_operator(client, monkeypatch):
    """Chrome was away for the whole batch; the glasses' next poll starts it again."""
    from app import main
    from app.solvers.chatgpt_web import ChatGptWebError

    monkeypatch.setattr(main, "PRESEND_RETRY_S", 0)
    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    chrome = []

    def answer_all(question):
        if not chrome:
            raise ChatGptWebError("no Chrome on http://127.0.0.1:9222")
        return _replies(("第1問", "問1", [1], "4"), ("第1問", "問2", [1], "6"))

    monkeypatch.setattr(main, "_answer_all", answer_all)
    _background_finalize_and_wait(client, session_id,
                                  lambda items: items[0]["status"] == "pending" and items[0]["issue"])
    chrome.append(True)
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and all(i["status"] == "ready" for i in items))
    assert [i["answer"] for i in bundle["items"]] == ["4", "6"]


def test_a_restart_that_lost_the_batch_starts_it_again(client, monkeypatch):
    """A reviewing session with no deck and no batch running is picked up again."""
    import time

    from app import main, db

    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    with db.connect() as conn:  # what a restart mid-analysis leaves behind
        conn.execute("UPDATE exam_sessions SET status = 'reviewing' WHERE id = ?", (session_id,))
    monkeypatch.setattr(main, "_answer_all", lambda question: _replies(("第1問", "問1", [1], "4")))
    main._resume_all_answers()
    url = f"/v1/exam-sessions/{session_id}/answer-bundle"
    deadline = time.monotonic() + 5
    while client.get(url).status_code != 200 and time.monotonic() < deadline:
        time.sleep(0.01)
    assert client.get(url).json()["items"][0]["answer"] == "4"


def test_an_item_without_a_valid_answer_fails_alone(client, monkeypatch):
    from app import main

    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    monkeypatch.setattr(main, "_answer_all", lambda question: _replies(
        ("第1問", "問1", [1], "4"), ("第1問", "問2", [1], ValueError("empty answer"))))
    monkeypatch.setattr(main, "solve_with_fallback", lambda **_: pytest.fail("per-question send"))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: all(i["status"] != "pending" for i in items))
    assert [(i["question_label"], i["status"]) for i in bundle["items"]] == [
        ("問1", "ready"), ("問2", "failed")]


def test_an_unusable_reply_fails_the_deck_without_another_send(client, monkeypatch):
    from app import main

    _, session_id = _session_with(client, ["問1 2+2を求めよ。\n問2 3+3を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")

    def answer_all(question):
        raise ValueError("no JSON")

    monkeypatch.setattr(main, "_answer_all", answer_all)
    monkeypatch.setattr(main, "solve_with_fallback", lambda **_: pytest.fail("per-question send"))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items[0]["status"] == "failed")
    # OCR does not sort the questions: one row for the booklet carries the reason.
    assert [i["question_label"] for i in bundle["items"]] == ["全体"]
    assert bundle["items"][0]["issue"] == "解析に失敗しました。資料は保持しています"

    # A retry that is answered replaces that row with the model's questions.
    monkeypatch.setattr(main, "_answer_all", lambda question: _replies(
        ("第1問", "問1", [1], "4"), ("第1問", "問2", [1], "6")))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and all(i["status"] == "ready" for i in items))
    assert [(i["question_label"], i["answer"]) for i in bundle["items"]] == [("問1", "4"), ("問2", "6")]


@pytest.mark.parametrize("error, issue", [
    ("uncertain", "再送"), ("lost", CHAT_LOST_ISSUE)])
def test_an_uncertain_or_lost_chat_stops_the_one_message(client, monkeypatch, error, issue):
    from app import main
    from app.solvers.chatgpt_web import ChatGptWebChatLost, ChatGptWebUncertain

    _, session_id = _session_with(client, ["問1 2+2を求めよ。\n問2 3+3を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")

    def answer_all(question):
        raise (ChatGptWebUncertain("send needs inspection") if error == "uncertain"
               else ChatGptWebChatLost("could not return to the subject's chat"))

    monkeypatch.setattr(main, "_answer_all", answer_all)
    monkeypatch.setattr(main, "solve_with_fallback", lambda **_: pytest.fail("per-question send"))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items[0]["status"] == "failed")
    assert issue in bundle["items"][0]["issue"]


class _BookletChat:
    """ChatGptWebSolver's client, counting sends; the chat holds its one reply."""

    model = "chatgpt-web"
    last_image_attached = None

    def __init__(self, reply):
        self.reply, self.sends, self.chats = reply, 0, set()

    def complete_json(self, *, chat_key, **kw):
        self.sends += 1
        self.chats.add(chat_key)
        return json.loads(self.reply)

    def recorded(self, chat_key):
        return chat_key in self.chats

    def recover(self, *, chat_key, expect):
        return self.reply


def _booklet_solver(monkeypatch, reply):
    from app import main
    from app.solvers import chatgpt_web

    chat = _BookletChat(reply)
    solver = chatgpt_web.ChatGptWebSolver(client=chat)
    monkeypatch.setattr(chatgpt_web, "_booklet_chat_key", lambda question, audio: "session:booklet")
    monkeypatch.setattr(main, "_answer_all", lambda question: solver.answer_all(question=question))
    return chat


def test_a_repeated_finalize_reads_the_booklet_chat_and_never_sends_again(client, monkeypatch):
    """glassdoc finalizes again after a restart; one item's answer was invalid."""
    chat = _booklet_solver(monkeypatch, json.dumps({"questions": [
        {"group": "第1問", "label": "問1", "status": "ready", "answer": "4"},
        {"group": "第1問", "label": "問2", "status": "ready", "answer": ""}]}))
    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    done = lambda items: items and all(i["status"] != "pending" for i in items)  # noqa: E731

    _background_finalize_and_wait(client, session_id, done)
    bundle = _background_finalize_and_wait(client, session_id, done)

    assert chat.sends == 1
    assert [i["status"] for i in bundle["items"]] == ["ready", "failed"]


def test_an_item_whose_figure_or_separate_field_cannot_be_shown_keeps_its_text_for_review(client, monkeypatch):
    """Until 2026-11-16 one invalid diagram element or one field outside the format
    failed the whole question and the text the model did give was thrown away."""
    bad = {"alt": "曲線", "aspect_ratio": 1, "elements": [{"type": "bezier", "points": [[0, 0], [1, 1]]}]}
    _booklet_solver(monkeypatch, json.dumps({"questions": [
        {"group": "第1問", "label": "問1", "status": "ready", "answer": "y=2x+1", "diagrams": [bad]},
        {"group": "第1問", "label": "問2", "status": "ready", "answer": "x=2", "derivation": "2x=4"},
        {"group": "第1問", "label": "問3", "status": "ready", "answer": "", "diagrams": [bad]},
        {"group": "第1問", "label": "問4", "status": "ready", "answer": "4"}]}))
    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")

    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and all(i["status"] != "pending" for i in items))

    assert [(i["status"], i["answer"], i["issue"], i.get("diagrams", [])) for i in bundle["items"]] == [
        ("needs_review", "y=2x+1", "図の形式を表示できません", []),
        ("needs_review", "x=2", "形式外の内容は表示していません", []),
        ("failed", "", "解析に失敗しました。資料は保持しています", []),
        ("ready", "4", "", [])]


def test_the_recorded_derivation_and_graph_reply_reaches_the_bundle_whole(client, monkeypatch):
    """The stand-in reply for looking at a derivation and a graph on the glasses
    without the model: a result line with its working, a graph with its
    instructions in words, and a plain choice. Its content is synthetic."""
    from pathlib import Path

    fixture = Path(__file__).parent / "fixtures" / "recorded-reply-derivation-and-graph.json"
    recorded = json.loads(fixture.read_text(encoding="utf-8"))["questions"]
    monkeypatch.setenv("ROKID_SOLVER", "recorded")
    monkeypatch.setenv("ROKID_RECORDED_REPLY", str(fixture))
    monkeypatch.setenv("ROKID_CHATGPT_SEND_ENABLED", "0")
    monkeypatch.delenv("ROKID_SOLVER_FALLBACKS", raising=False)
    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])

    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and all(i["status"] != "pending" for i in items))

    assert [(i["group_label"], i["question_label"], i["status"], i["issue"], len(i.get("diagrams", [])))
            for i in bundle["items"]] == [
        ("第1問", "問1", "ready", "", 0), ("第1問", "問2", "ready", "", 1), ("第2問", "問1", "ready", "", 0)]
    assert [i["answer"] for i in bundle["items"]] == [question["answer"] for question in recorded]
    assert len(bundle["items"][0]["answer"].splitlines()) == 9, "the result line and eight lines of working"
    assert bundle["items"][1]["diagrams"] == recorded[1]["diagrams"]
    assert {e["type"] for e in bundle["items"][1]["diagrams"][0]["elements"]} == {"polygon", "line", "polyline", "circle", "text"}
    assert bundle["items"][2]["answer_no"] == [1]
    assert bundle["schema_version"] == 3


def test_answers_lost_before_their_commit_are_read_back_not_sent_again(client, monkeypatch):
    """A kill or a locked database after the reply: the resume reads the chat."""
    import threading
    import time

    from app import main

    chat = _booklet_solver(monkeypatch, json.dumps({"questions": [
        {"group": "第1問", "label": "問1", "status": "ready", "answer": "4"}]}))
    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    real_save = main._save_solution
    real_worker = main._solve_deck_in_background
    injected_error = sqlite3.OperationalError("database is locked")
    failures = []
    workers, worker_errors = [], []
    first_worker_finished = threading.Event()

    def save(*args, **kwargs):
        if not failures:
            failures.append(1)
            raise injected_error
        return real_save(*args, **kwargs)

    def worker(*args, **kwargs):
        workers.append(threading.current_thread())
        try:
            real_worker(*args, **kwargs)
        except BaseException as error:
            # Only this test's injected failure is expected; propagate others below.
            worker_errors.append(error)
        finally:
            first_worker_finished.set()

    monkeypatch.setattr(main, "_save_solution", save)
    monkeypatch.setattr(main, "_solve_deck_in_background", worker)
    url = f"/v1/exam-sessions/{session_id}/answer-bundle"
    try:
        assert client.post(f"/v1/exam-sessions/{session_id}/finalize-reading?solve=background").status_code == 200
        assert first_worker_finished.wait(5), "the injected worker did not finish"
        assert worker_errors == [injected_error]
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            response = client.get(url)  # the poll that resumes the lost batch
            if response.status_code == 200 and response.json()["items"][0]["status"] == "ready":
                break
            time.sleep(0.01)
    finally:
        for started_worker in workers:
            started_worker.join(5)
        for error in worker_errors:
            if error is not injected_error:
                raise error
        assert all(not started_worker.is_alive() for started_worker in workers)
    assert client.get(url).json()["items"][0]["answer"] == "4"
    assert chat.sends == 1 and failures == [1] and worker_errors == [injected_error]


def test_an_old_reviewing_session_is_never_resumed(client, monkeypatch):
    """B1: the phone DB holds earlier sessions; startup must not send any of them."""
    from app import main, db

    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    with db.connect() as conn:
        conn.execute("UPDATE exam_sessions SET status = 'reviewing', "
                     "created_at = datetime('now', '-4 hours') WHERE id = ?", (session_id,))
    calls = []
    monkeypatch.setattr(main, "_answer_all", lambda question: calls.append(1))
    main._resume_all_answers()
    assert client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").status_code == 409
    time.sleep(0.2)
    assert calls == []


def test_retries_that_never_send_stop_and_say_why(client, monkeypatch):
    """M5: after RESUME_LIMIT batches that sent nothing, the deck stops waiting."""
    import time

    from app import main
    from app.solvers.chatgpt_web import ChatGptWebError

    monkeypatch.setattr(main, "PRESEND_RETRY_S", 0)
    monkeypatch.setattr(main, "PRESEND_TRIES", 1)
    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    calls = []

    def answer_all(question):
        calls.append(1)
        raise ChatGptWebError("no Chrome on http://127.0.0.1:9222")

    monkeypatch.setattr(main, "_answer_all", answer_all)
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and items[0]["status"] == "failed")
    assert bundle["items"][0]["issue"] == "ChatGPTへ送れませんでした。ブラウザを確認して読取完了をやり直してください"
    time.sleep(0.2)
    client.get(f"/v1/exam-sessions/{session_id}/answer-bundle")
    time.sleep(0.2)
    assert len(calls) == main.RESUME_LIMIT


def test_the_revision_still_rises_when_the_failed_row_is_replaced(client, monkeypatch):
    """m3: the glasses refuse an older revision, so the failures carry over."""
    from app import main
    from app.solvers.chatgpt_web import ChatGptWebError

    monkeypatch.setattr(main, "PRESEND_RETRY_S", 0)
    monkeypatch.setattr(main, "PRESEND_TRIES", 1)
    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    chrome = []

    def answer_all(question):
        if not chrome:
            raise ChatGptWebError("no Chrome on http://127.0.0.1:9222")
        return _replies(("第1問", "問1", [1], "4"))

    monkeypatch.setattr(main, "_answer_all", answer_all)
    failed = _background_finalize_and_wait(
        client, session_id, lambda items: items and items[0]["issue"].endswith("自動で再試行します"))
    chrome.append(True)
    answered = _background_finalize_and_wait(
        client, session_id, lambda items: items and items[0]["status"] == "ready")
    assert answered["revision"] > failed["revision"]


def test_another_sessions_unconfirmed_send_is_waited_out_not_final(client, monkeypatch):
    """m4: blocked by someone else's pending send is retried, not 'uncertain'."""
    from app import main
    from app.solvers.chatgpt_web import ChatGptWebBlocked

    monkeypatch.setattr(main, "PRESEND_RETRY_S", 0)
    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")

    def answer_all(question):
        raise ChatGptWebBlocked("previous send outcome is unknown")

    monkeypatch.setattr(main, "_answer_all", answer_all)
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and items[0]["issue"])
    assert bundle["items"][0]["status"] == "pending"
    assert bundle["items"][0]["issue"] == "前の送信の結果確認待ちです。自動で再試行します"


def _numbered(*rows):
    """Items in the reply's own shape, answered through the real rules.

    Unlike :func:`_replies` this builds the SolveResult from the item, so the
    printed 解答番号 travels the path it travels in a session.
    """
    from app.solvers.llm_adapter import answer_sheet_result

    items = [{"group": group, "label": label, "answer_no": numbers, "pages": [1],
              "status": "ready", "answer": answer}
             for group, label, numbers, answer in rows]
    return [(item, answer_sheet_result(item, subject=None, extras={})) for item in items]


def test_nonconsecutive_printed_answer_numbers_do_not_invent_questions(client, monkeypatch):
    """The returned printed numbers do not prove that intermediate slots exist."""
    from app import main

    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    monkeypatch.setattr(main, "_answer_all", lambda question: _numbered(
        ("第1問", "問1", [101], "④"), ("第1問", "問4", [104], "②")))
    monkeypatch.setattr(main, "solve_with_fallback", lambda **_: pytest.fail("per-question send"))

    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and all(i["status"] != "pending" for i in items))

    assert [(i["question_label"], i["status"], i["answer"] or i["issue"], i.get("answer_no"))
            for i in bundle["items"]] == [
        ("問1", "ready", "④", [101]),
        ("問4", "ready", "②", [104])]


def test_a_booklet_that_prints_no_answer_numbers_keeps_its_deck(client, monkeypatch):
    """Only printed numbers can name a gap; without them nothing is invented."""
    from app import main

    _, session_id = _session_with(client, ["問1 2+2を求めよ。"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    monkeypatch.setattr(main, "_answer_all", lambda question: _numbered(
        ("第1問", "問1", [], "④"), ("第1問", "問2", [], "②")))
    monkeypatch.setattr(main, "solve_with_fallback", lambda **_: pytest.fail("per-question send"))

    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and all(i["status"] != "pending" for i in items))

    assert [(i["question_label"], i["status"]) for i in bundle["items"]] == [
        ("問1", "ready"), ("問2", "ready")]



def test_unprinted_questions_keep_page_order_and_saved_answers_after_restart(client, monkeypatch):
    from app import main

    _, session_id = _session_with(client, ["説明と図", "解答する文章と図"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    calls = []

    def answer_all(question):
        calls.append(question)
        return _replies(("", "", [2], "理由を記す"), ("", "", [1, 2], "図を記す"),
                        ("", "", [2], "不等式を示す"))

    monkeypatch.setattr(main, "_answer_all", answer_all)
    monkeypatch.setattr(main, "solve_with_fallback", lambda **_: pytest.fail("per-question send"))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: len(items) == 3 and all(i["status"] == "ready" for i in items))
    assert [(i["question_label"], i["answer"], i.get("answer_no")) for i in bundle["items"]] == [
        ("P2 項目1（印字なし）", "理由を記す", None),
        ("P1 項目2（印字なし）", "図を記す", None),
        ("P2 項目3（印字なし）", "不等式を示す", None)]
    with main.db.connect() as conn:
        assert [json.loads(row["structure_json"])["page_indexes"]
                for row in main._deck_question_rows(conn, session_id)] == [[1], [0, 1], [1]]
    deadline = time.monotonic() + 5
    while session_id in main._background_solves and time.monotonic() < deadline:
        time.sleep(0.01)
    assert session_id not in main._background_solves
    assert len(calls) == 1

    importlib.reload(main)
    monkeypatch.setattr(main, "_answer_all", lambda _: pytest.fail("saved answers must not be sent again"))
    main._resume_all_answers()
    restored = client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()
    assert restored["items"] == bundle["items"]
    assert restored["input_digest"] == bundle["input_digest"]


def test_what_the_captures_leave_out_reaches_the_glasses_as_an_item_of_its_own(client, monkeypatch):
    """The booklet request asks for one extra item per skipped page or cut-off part (chatgpt_web._COVERAGE)."""
    from app import main
    from app.solvers.chatgpt_web import _booklet_replies

    _, session_id = _session_with(client, ["一頁目", "四頁目"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    reply = {"questions": [
        {"group": "第1問", "label": "問1", "answer_no": [1], "pages": [1], "status": "ready", "answer": "④",
         "missing_material": "", "diagrams": []},
        {"group": "", "label": "", "answer_no": [], "pages": [1, 2], "status": "needs_input", "answer": "",
         "missing_material": "印刷された2〜3頁が撮影にありません", "diagrams": []}]}
    monkeypatch.setattr(main, "_answer_all", lambda _: _booklet_replies(reply, subject=None, extras={}))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: len(items) == 2 and all(i["status"] != "pending" for i in items))
    assert [(item["status"], item["answer"], item["issue"]) for item in bundle["items"]] == [
        ("ready", "④", ""), ("needs_input", "", "印刷された2〜3頁が撮影にありません")]


def test_what_the_captures_leave_out_is_shown_behind_the_answers_and_splits_no_group(client, monkeypatch):
    """Phone, 2026-11-16: the model put "printed page 13 is not among the captures" where the gap lay, inside 第3問,
    and the glasses showed 第3問, the notice, then the rest under a second heading 第3問(2)."""
    from app import main
    from app.solvers.chatgpt_web import _booklet_replies

    _, session_id = _session_with(client, ["一頁目", "二頁目"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")

    def answered(label, number, answer):
        return {"group": "第3問", "label": label, "answer_no": [number], "pages": [1], "status": "ready",
                "answer": answer, "missing_material": "", "diagrams": []}

    reply = {"questions": [
        answered("問1", 1, "④"),
        {"group": "", "label": "", "answer_no": [], "pages": [1, 2], "status": "needs_input", "answer": "",
         "missing_material": "印刷ページ13が未収録です。", "diagrams": []},
        answered("問2", 2, "②"), answered("問3", 3, "③")]}
    monkeypatch.setattr(main, "_answer_all", lambda _: _booklet_replies(reply, subject=None, extras={}))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: len(items) == 4 and all(i["status"] != "pending" for i in items))
    assert [(item["group_label"], item["question_label"], item["status"]) for item in bundle["items"][:3]] == [
        ("第3問", "問1", "ready"), ("第3問", "問2", "ready"), ("第3問", "問3", "ready")]
    assert (bundle["items"][3]["status"], bundle["items"][3]["issue"]) == ("needs_input", "印刷ページ13が未収録です。")


def test_model_inventory_overflow_is_rejected_without_a_partial_deck(client, monkeypatch):
    from app import main

    _, session_id = _session_with(client, ["番号のない多数の設問"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    monkeypatch.setattr(main, "_answer_all", lambda _: _replies(
        *(("", f"欄{n}", [1], "x") for n in range(301))))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and all(i["status"] != "pending" for i in items))
    assert len(bundle["items"]) == 1
    assert bundle["items"][0]["status"] == "failed"
    with main.db.connect() as conn:
        assert conn.execute("SELECT count(*) FROM solutions").fetchone()[0] == 0
    with pytest.raises(ValueError, match="300"):
        main._model_problems([{"label": str(n), "pages": [1]} for n in range(301)], 1)



@pytest.mark.parametrize("unprinted_count", [1, 2])
def test_unprinted_items_under_a_shared_heading_keep_every_answer(client, monkeypatch, unprinted_count):
    from app import main

    _, session_id = _session_with(client, ["番号のない設問と印字小問がある用紙"])
    monkeypatch.setenv("ROKID_SOLVER", "test-provider")
    rows = [("第1問", "", [], f"記述{n}") for n in range(1, unprinted_count + 1)]
    rows.append(("第1問", "問B", [7], "図の答え"))
    monkeypatch.setattr(main, "_answer_all", lambda _: _numbered(*rows))
    monkeypatch.setattr(main, "solve_with_fallback", lambda **_: pytest.fail("per-question send"))
    bundle = _background_finalize_and_wait(
        client, session_id, lambda items: items and all(i["status"] == "ready" for i in items))
    expected = [(f"P1 項目{n}（印字なし）", f"記述{n}", []) for n in range(1, unprinted_count + 1)]
    expected.append(("問B", "図の答え", [7]))
    assert [(item["question_label"], item["answer"], item.get("answer_no", []))
            for item in bundle["items"]] == expected
    assert all(item["group_label"] == "第1問" for item in bundle["items"])
    deadline = time.monotonic() + 5
    while session_id in main._background_solves and time.monotonic() < deadline:
        time.sleep(0.01)
    assert session_id not in main._background_solves
    importlib.reload(main)
    monkeypatch.setattr(main, "_answer_all", lambda _: pytest.fail("saved answers must not be sent again"))
    main._resume_all_answers()
    assert client.get(f"/v1/exam-sessions/{session_id}/answer-bundle").json()["items"] == bundle["items"]


@pytest.mark.parametrize(("group", "label", "expected"), [
    ("I", "IV", ("I", "IV")),
    ("問1", "問10", ("問1", "問10")),
    ("第1問", "第1問 問1", ("第1問", "問1")),
    ("第1問", "第1問\u3000問1", ("第1問", "問1")),
    ("第1問", "第1問", ("第1問", "")),
])
def test_printed_question_label_prefix_is_not_a_duplicate_group(client, group, label, expected):
    from app import main

    assert main._item_labels({"group": group, "label": label}) == expected
