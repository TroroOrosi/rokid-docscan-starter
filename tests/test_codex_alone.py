"""The Codex CLI answers alone (the operator, 2026-12-03): no route stands behind it unless one is named.

Until then Work and Chat followed it. Neither had ever answered a booklet inside a test's time, the daily message that
tried Chat had failed for three days without anyone being told, and it showed in the operator's own chat list. With
nothing behind it, a read that gave nothing must not end the subject at its first failure: it is made again by the CLI
itself, a bounded number of times.
"""

from tests.test_chatgpt_work import BrowserReply
from tests.test_route_order import Chat, Cli, answers, booklet
from tests.test_work_bridge import client as _client_fixture, wait_for

client = _client_fixture


class Later(Cli):
    """Fails as given the first times it is asked and answers after that."""

    def __init__(self, error, failures=1):
        super().__init__(error)
        self.failures = failures

    def answer_all(self, *, question):
        from app.solvers.base import SolveResult

        self.calls += 1
        if self.calls <= self.failures:
            raise self.error
        return [({"group": "第1問", "label": "問1", "pages": [1], "answer_no": [1]}, SolveResult(answer="4"))]


def bundle(client, session):
    return client.get(f"/v1/exam-sessions/{session}/answer-bundle").json()


def settled(session):
    from app import main

    wait_for(lambda: session not in main._background_solves)


def test_the_cli_answers_alone_unless_routes_are_named(monkeypatch):
    from app import main

    monkeypatch.setenv("ROKID_SOLVER", "codex-cli")
    monkeypatch.delenv("ROKID_SOLVER_FALLBACKS", raising=False)
    assert main._booklet_routes() == ["codex-cli"]
    monkeypatch.setenv("ROKID_SOLVER_FALLBACKS", "chatgpt-work,chatgpt-web")
    assert main._booklet_routes() == ["codex-cli", "chatgpt-work", "chatgpt-web"], "an order that is named is kept"


def test_a_read_that_gave_nothing_is_made_again_by_the_cli_itself(client, monkeypatch):
    from app.solvers.chatgpt_web import ChatGptWebReplyIncomplete

    cli, chat = Later(ChatGptWebReplyIncomplete("no read by the Codex CLI gave a usable reply")), Chat()
    _, session = booklet(client, monkeypatch, cli, BrowserReply(), chat, fallbacks=None)
    assert cli.calls == 1

    waiting = bundle(client, session)["items"]  # the glasses' poll is what takes the booklet up again
    assert [item["status"] for item in waiting] == ["pending"], waiting
    assert "再試行" in waiting[0]["issue"] and "経路" not in waiting[0]["issue"], "no other route is spoken of"
    settled(session)

    assert cli.calls == 2 and chat.questions == []
    assert answers(client, session) == [("ready", "4")]


def test_such_a_read_is_given_up_after_three_failures_and_says_so(client, monkeypatch):
    from app import main
    from app.solvers.chatgpt_web import ChatGptWebReplyIncomplete

    cli = Cli(ChatGptWebReplyIncomplete("the Codex CLI did not finish in time"))
    _, session = booklet(client, monkeypatch, cli, BrowserReply(), Chat(), fallbacks=None)
    for _ in range(main.RESUME_LIMIT + 2):
        bundle(client, session)
        settled(session)

    assert cli.calls == main.RESUME_LIMIT
    [item] = bundle(client, session)["items"]
    assert item["status"] == "failed" and "再試行" not in item["issue"]


def test_a_usage_limit_ends_the_booklet_at_once(client, monkeypatch):
    from app.solvers.chatgpt_web import ChatGptWebRateLimit

    cli, chat = Cli(ChatGptWebRateLimit("the Codex CLI reported a usage limit")), Chat()
    _, session = booklet(client, monkeypatch, cli, BrowserReply(), chat, fallbacks=None)
    bundle(client, session)
    settled(session)

    assert cli.calls == 1 and chat.questions == [], "asking again spends nothing and gains nothing"
    [item] = bundle(client, session)["items"]
    assert item["status"] == "failed" and "利用制限" in item["issue"]


def test_the_check_before_use_tries_the_cli_and_nothing_else(tmp_path, monkeypatch):
    from tests.test_route_check import _routes, _server

    main = _server(tmp_path, monkeypatch, fallbacks=None)
    called = _routes(monkeypatch, {"codex-cli": True})

    result = main.run_route_check(deep=True)

    assert called == ["codex-cli"], "no page of the browser is looked at and no message is sent"
    assert [route["name"] for route in result["routes"]] == ["codex-cli"] and result["ok"]
