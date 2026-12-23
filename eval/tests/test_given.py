import sys

import pytest

import given


@pytest.mark.parametrize(
    "name, columns, expected",
    [
        ("RE1-OB", ["frontend_latency"], ("frontend", "http.server.request.duration")),
        ("RE2-SS", ["front-end_latency-50", "front-end_latency-90"], ("front-end", "http.server.request.duration.p90")),
        ("RE3-TT", ["ts-ui-dashboard_latency-90"], ("ts-ui-dashboard", "http.server.request.duration.p90")),
    ],
)
def test_symptom_is_the_entry_latency(name, columns, expected):
    assert given.symptom(name, columns) == expected


def test_jwt_comes_from_the_environment_or_the_mint_command(monkeypatch):
    mint = f"{sys.executable} -c \"import sys; print('noise'); print('jwt-' + sys.argv[1])\" {{tenant}}"
    assert given.jwt_for("eval_a", mint) == "jwt-eval_a"
    monkeypatch.setenv("EVAL_JWT_eval_a", "given")
    assert given.jwt_for("eval_a", mint) == "given"
    with pytest.raises(ValueError):
        given.jwt_for("eval_b", None)


class Answer:
    def __init__(self, body):
        self.body = body

    def raise_for_status(self):
        pass

    def json(self):
        return self.body


def ask(monkeypatch, body, asked_s=120.5, answered_s=121.0):
    def post(*_, **__):
        if isinstance(body, Exception):
            raise body
        return Answer(body)

    monkeypatch.setattr(given.requests, "post", post)
    times = iter([asked_s, answered_s])
    return given.ask("u", "j", "s", "m", 0, lambda: next(times))


CAUSES = {"candidates": [{"candidate": {"type": "CHANGE", "service": "carts", "ref": "e"}}]}


def test_failed_and_empty_answers_are_told_apart(monkeypatch):
    assert ask(monkeypatch, {"candidates": []})["status"] == "empty"
    answer = ask(monkeypatch, given.requests.ReadTimeout("slow"))
    assert answer["status"] == "failed" and "slow" in answer["error"]


def test_an_answer_after_the_limit_counts_as_failed(monkeypatch):
    in_time = ask(monkeypatch, CAUSES, 120.5, 150)
    assert (in_time["status"], in_time["ranking"]) == ("ok", [["carts", None]])
    assert (in_time["asked_s"], in_time["answered_s"]) == (120.5, 150)
    late = ask(monkeypatch, CAUSES, 120.5, 150.1)
    assert (late["status"], late["ranking"]) == ("failed", [])
    assert late["answered_s"] == 150.1 and "late" in late["error"]


def test_a_case_without_entry_latency_says_so():
    with pytest.raises(given.NoSymptomError, match="ts-ui-dashboard"):
        given.symptom("RE3-TT", ["ts-ui-dashboard_cpu", "ts-auth-service_latency-90"])
