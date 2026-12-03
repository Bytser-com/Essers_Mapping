"""Test the real Alloy -> Loki log flow locally. Requires Docker; never uses Kubernetes."""
from __future__ import annotations

import hashlib
import http.client
import json
import subprocess
import time
import urllib.parse
import uuid
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MONITORING = ROOT / "Kubernetes/cluster-addons/monitoring"


def docker(*args: str) -> str:
    result = subprocess.run(["docker", *args], check=True, capture_output=True, text=True)
    return result.stdout.strip()


def get_local(port: int, path: str) -> bytes:
    # This smoke test can only query its own loopback port, never arbitrary URLs/files.
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
    try:
        connection.request("GET", path)
        response = connection.getresponse()
        if response.status != 200:
            raise RuntimeError(f"Local Loki returned HTTP {response.status}")
        return response.read()
    finally:
        connection.close()


def container_image(manifest: Path) -> str:
    return next(line.split("image:", 1)[1].strip() for line in manifest.read_text(encoding="utf-8").splitlines()
                if line.strip().startswith("image:"))


def main() -> None:
    assert docker("info", "--format", "{{.OSType}}") == "linux", "Start a local Linux Docker engine"
    run_id = uuid.uuid4().hex[:8]
    network = "essers-monitoring-" + run_id
    output = ROOT / ".cache/monitoring-smoke" / run_id
    output.mkdir(parents=True)
    containers: list[str] = []
    loki_image = container_image(MONITORING / "loki/loki-statefulset.yaml")
    alloy_image = container_image(MONITORING / "alloy/alloy-daemonset.yaml")
    report: dict = {"runId": run_id, "environment": "Local Docker", "images": {"loki": loki_image, "alloy": alloy_image}, "checks": []}
    docker("network", "create", network)
    try:
        loki_data = output / "loki-data"
        loki_data.mkdir()
        loki_name = network + "-loki"
        containers.append(loki_name)
        docker("run", "--detach", "--name", loki_name, "--network", network, "--network-alias", "loki",
               "--publish", "127.0.0.1::3100",
               "--mount", f"type=bind,source={MONITORING / 'loki/loki.yaml'},target=/etc/loki/loki.yaml,readonly",
               "--mount", f"type=bind,source={loki_data},target=/var/loki",
               loki_image, "-config.file=/etc/loki/loki.yaml")
        host, port_text = docker("port", loki_name, "3100/tcp").rsplit(":", 1)
        assert host == "127.0.0.1"
        port = int(port_text)
        deadline = time.monotonic() + 90
        while True:
            try:
                get_local(port, "/ready")
                break
            except (OSError, RuntimeError, http.client.HTTPException):
                if time.monotonic() > deadline:
                    raise TimeoutError("Local Loki did not become ready") from None
                time.sleep(2)

        # Only the destination URL changes. Labels, file discovery and CRI parsing are the real config.
        original = (MONITORING / "alloy/config.alloy").read_text(encoding="utf-8")
        config = output / "config.alloy"
        config.write_text(original.replace("loki.monitoring", "loki"), encoding="utf-8")
        report["alloyConfigSha256"] = hashlib.sha256(original.encode()).hexdigest()
        markers = {}
        for cluster in ("testing", "production"):
            logs = output / cluster
            for pod in ("qa-log-a", "qa-log-b"):
                directory = logs / f"monitoring-smoke_{pod}_{uuid.uuid4()}" / "marker"
                directory.mkdir(parents=True)
                marker = f"ESSERS-LOG-{run_id}-{cluster}-{pod}"
                markers[cluster, pod] = marker
                timestamp = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
                (directory / "0.log").write_text(f"{timestamp} stdout F {marker}\n", encoding="utf-8", newline="\n")
            name = network + "-" + cluster
            containers.append(name)
            docker("run", "--detach", "--name", name, "--network", network,
                   "--env", "CLUSTER_NAME=" + cluster, "--env", "HOSTNAME=qa-node-" + cluster,
                   "--mount", f"type=bind,source={config},target=/etc/alloy/config.alloy,readonly",
                   "--mount", f"type=bind,source={logs},target=/var/log/pods,readonly",
                   alloy_image, "run", "/etc/alloy/config.alloy", "--storage.path=/tmp/alloy-data")

        # Both environments use the same namespace/pod names. Filters must still isolate all four markers.
        for (cluster, pod), marker in markers.items():
            query = f'{{cluster="{cluster}",namespace="monitoring-smoke",pod="{pod}"}}'
            query_path = "/loki/api/v1/query_range?" + urllib.parse.urlencode({"query": query, "limit": 100})
            deadline = time.monotonic() + 60
            while True:
                results = json.loads(get_local(port, query_path))["data"]["result"]
                lines = [entry[1] for stream in results for entry in stream["values"]]
                if lines:
                    assert lines == [marker], f"Wrong or duplicate log lines for {cluster}/{pod}: {lines}"
                    for stream in results:
                        assert stream["stream"]["cluster"] == cluster
                        assert stream["stream"]["namespace"] == "monitoring-smoke"
                        assert stream["stream"]["pod"] == pod
                        assert stream["stream"]["container"] == "marker"
                    report["checks"].append({"cluster": cluster, "pod": pod, "query": query, "result": "PASS", "streams": results})
                    print(f"PASS: {cluster}/{pod}", flush=True)
                    break
                if time.monotonic() > deadline:
                    raise TimeoutError(f"Marker not found: {cluster}/{pod}")
                time.sleep(2)
        report["result"] = "PASS"
    except Exception as error:
        report.update({"result": "FAIL", "error": str(error)})
        raise
    finally:
        for name in containers:
            logs = subprocess.run(["docker", "logs", "--tail", "100", name], capture_output=True, text=True)
            (output / (name + ".log")).write_text(logs.stdout + logs.stderr, encoding="utf-8")
            subprocess.run(["docker", "rm", "--force", name], capture_output=True, check=False)
        subprocess.run(["docker", "network", "rm", network], capture_output=True, check=False)
        (output / "results.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
        print("Report:", output / "results.json", flush=True)


if __name__ == "__main__":
    main()
