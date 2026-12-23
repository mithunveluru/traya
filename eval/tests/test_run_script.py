"""run.sh against programs that only write down how they were called."""

import os
import shlex
import shutil
import socket
import subprocess
from pathlib import Path

import pytest

EVAL = Path(__file__).parents[1]
PORTS = (8082, 8083, 8085)

DOCKER = """#!/bin/sh
echo "docker $*" >>"$LOG"
case "$*" in
  *" ps "*)
    [ ! -e "$ROOT/ps-fails" ] || exit 1
    [ ! -e "$ROOT/stack" ] || echo 0123abc ;;
  *" up "*) touch "$ROOT/stack" ;;
esac
"""
PYTHON = """#!/bin/sh
echo "python $* [${KAFKA_BOOTSTRAP_SERVERS-}${POSTGRES_URL-}]" >>"$LOG"
case "$*" in
  *replay.py*download*) [ ! -e "$ROOT/late" ] || touch "$ROOT/stack" ;;
  *replay.py*env*) echo TRAYA_CLOCK_SPEED=10 ;;
esac
"""


def _busy(port):
    with socket.socket() as s:
        return s.connect_ex(("127.0.0.1", port)) == 0


@pytest.fixture
def root(tmp_path):
    if any(map(_busy, PORTS)):
        pytest.skip("something listens on the service ports")
    # a blank in the path, as a home directory may have
    root = tmp_path / "a checkout"
    (root / "eval/.venv/bin").mkdir(parents=True)
    for name in ("run.sh", "merge.sh"):
        shutil.copy(EVAL / name, root / "eval" / name)
    log = 'echo "{0} $*" >>"$LOG"\n'
    programs = {
        "bin/docker": DOCKER,
        "bin/curl": "#!/bin/sh\n",
        "bin/java": "#!/bin/sh\n" + log.format("java") + "echo $$ >>\"$ROOT/pids\"\nexec sleep 60\n",
        "gradlew": "#!/bin/sh\n" + log.format("gradlew"),
        "eval/.venv/bin/python": PYTHON,
        "eval/.venv/bin/pip": "#!/bin/sh\n",
    }
    for name, text in programs.items():
        (root / name).parent.mkdir(exist_ok=True)
        (root / name).write_text(text)
        (root / name).chmod(0o755)
    return root


def run(root, **environment):
    env = {"PATH": f"{root}/bin:/usr/bin:/bin", "HOME": str(root), "ROOT": str(root), "LOG": str(root / "log"), "RUN": "r1"}
    done = subprocess.run(["bash", str(root / "eval/run.sh")], env=env | environment, capture_output=True, text=True, timeout=60)
    log = (root / "log").read_text().splitlines() if (root / "log").exists() else []
    return done, log


def calls(log, *words):
    return [line for line in log if all(w in line for w in words)]


def test_a_whole_run_scores_and_leaves_nothing_behind(root):
    ledger = root / ".cache/traya-eval/simulated-until-ms"
    ledger.parent.mkdir(parents=True)
    ledger.write_text("9")
    done, log = run(root)
    assert done.returncode == 0, done.stderr
    assert calls(log, "python", "score.py") and calls(log, "python", "baselines.py")
    assert calls(log, "docker", "down -v")
    [replayed] = calls(log, "replay.py run")
    mint = shlex.split(replayed.split("--mint ")[1])
    assert mint[:3] == [f"{root}/eval/.venv/bin/python", f"{root}/eval/mint.py", "{tenant}"]
    assert len(calls(log, "java")) == 3
    for pid in (root / "pids").read_text().split():
        with pytest.raises(ProcessLookupError):
            os.kill(int(pid), 0)
    # its stores were new, so earlier simulated time does not matter
    assert not ledger.exists()


def test_a_shard_stops_after_collecting(root):
    done, log = run(root, SHARD="2/16", SPLIT="development", DATASETS="RE1-SS RE1-OB")
    assert done.returncode == 0, done.stderr
    for command in ("download", "env", "run"):
        [line] = calls(log, f"replay.py {command} ")
        assert "--split development" in line and "--shard 2/16" in line and "--datasets RE1-SS RE1-OB" in line
    assert calls(log, "collect.py", "development-r1-shard-2-of-16/collected.json")
    assert not calls(log, "score.py") and not calls(log, "baselines.py")


def test_another_stack_is_left_alone(root):
    (root / "stack").touch()
    done, log = run(root)
    assert done.returncode == 1 and "already exists" in done.stderr
    assert not calls(log, " down ") and not calls(log, " up ")


def test_not_being_able_to_look_is_not_the_same_as_no_stack(root):
    (root / "ps-fails").touch()
    done, log = run(root)
    assert done.returncode != 0
    assert not calls(log, " down ") and not calls(log, " up ")


def test_a_stack_started_during_the_download_is_left_alone(root):
    (root / "late").touch()
    done, log = run(root)
    assert done.returncode == 1
    assert not calls(log, " down ") and not calls(log, " up ")


def test_services_already_listening_are_not_measured(root):
    with socket.socket() as taken:
        taken.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        taken.bind(("127.0.0.1", 8083))
        taken.listen()
        done, log = run(root)
    assert done.returncode == 1 and "8083" in done.stderr
    assert not calls(log, " up ")


def test_inherited_addresses_do_not_reach_the_services(root):
    done, log = run(root, KAFKA_BOOTSTRAP_SERVERS="prod:9092", POSTGRES_URL="jdbc:prod", COMPOSE_PROJECT_NAME="other")
    assert done.returncode == 0, done.stderr
    assert not calls(log, "prod")
    assert all("-p traya " in line for line in calls(log, "docker compose"))
