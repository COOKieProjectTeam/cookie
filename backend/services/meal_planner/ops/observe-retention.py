"""Run on the monitoring host with a dedicated read-only NATS CLI context."""
import datetime
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def info(kind, *names):
    result = subprocess.run(
        ["nats", kind, "info", *names, "--json"], capture_output=True, timeout=5, check=True
    )
    return json.loads(result.stdout)


def sample(fetch=info):
    stamp = datetime.datetime.now(datetime.timezone.utc).isoformat()
    before = fetch("stream", "COOKIE_EVENTS")
    consumer = fetch("consumer", "COOKIE_EVENTS", "meal-planner-lifecycle-v1")
    after = fetch("stream", "COOKIE_EVENTS")
    if (before["config"]["name"] != "COOKIE_EVENTS" or after["config"]["name"] != "COOKIE_EVENTS"
            or consumer["stream_name"] != "COOKIE_EVENTS" or consumer["name"] != "meal-planner-lifecycle-v1"):
        raise ValueError("Unexpected topology")
    return dict(
        sampled=stamp, stream=before["created"], durable=consumer["created"],
        first=after["state"]["first_seq"], last=before["state"]["last_seq"],
        drained=consumer["num_pending"] == 0 and consumer["num_ack_pending"] == 0,
        consistent=before["created"] == after["created"] and
            all(state.get("num_deleted", 0) == 0 for state in (before["state"], after["state"])),
    )


if __name__ == "__main__":
    target = Path(sys.argv[1])
    observation = sample()
    with tempfile.NamedTemporaryFile(mode="w", dir=target.parent, delete=False) as out:
        json.dump(observation, out)
    os.chmod(out.name, 0o640)
    os.replace(out.name, target)
