"""Validation tests for monitoring, pod logs and Discord alerts (Issues 164/165).

Uses Python standard library only so it runs in every CI/runner environment without extra packages.
"""
from __future__ import annotations

import json
import re
import textwrap
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
MON_DIR = REPO_ROOT / "Kubernetes" / "cluster-addons" / "monitoring"
ENVOY_GATEWAY_DIR = REPO_ROOT / "Kubernetes" / "cluster-addons" / "envoy-gateway"


def _extract_embedded_json(configmap_text: str) -> dict:
    """Extract the embedded Grafana dashboard JSON block from a ConfigMap YAML."""
    match = re.search(r"^\s+[A-Za-z0-9_.-]+\.json:\s*\|\s*\n((?:[ \t]+.*\n?|\s*\n)*)", configmap_text, re.MULTILINE)
    if not match:
        raise AssertionError("Could not find embedded *.json block in dashboard ConfigMap")
    raw_json = textwrap.dedent(match.group(1)).strip()
    return json.loads(raw_json)


class TestMonitoringConfig(unittest.TestCase):
    def test_loki_addresses_work_with_custom_cluster_dns_domains(self):
        # Testing and Production use essers-k8s-<environment>.lan, not cluster.local.
        collector = (MON_DIR / "alloy/config.alloy").read_text(encoding="utf-8")
        datasource = (MON_DIR / "datasources/loki-datasource-cm.yaml").read_text(encoding="utf-8")
        self.assertIn('url = "http://loki.monitoring:3100/loki/api/v1/push"', collector)
        self.assertIn('url: http://loki.monitoring:3100', datasource)
        self.assertNotIn('.svc.cluster.local', collector + datasource)

    def test_helm_values_define_minipc_retention_limits_cluster_labels_and_discord_alerts(self):
        expected = {
            "testing": {
                "file": MON_DIR / "values-testing.yaml",
                "retention": "retention: 7d",
                "retentionSize": "retentionSize: 8GiB",
                "prom_pvc": "storage: 10Gi",
                "badge": "[TESTING]",
                "url": "https://monitor-testing.shystack.com",
            },
            "production": {
                "file": MON_DIR / "values-production.yaml",
                "retention": "retention: 14d",
                "retentionSize": "retentionSize: 12GiB",
                "prom_pvc": "storage: 15Gi",
                "badge": "[PRODUCTION]",
                "url": "https://monitor-production.shystack.com",
            },
        }
        for env, cfg in expected.items():
            with self.subTest(env=env):
                text = cfg["file"].read_text(encoding="utf-8")
                self.assertIn(cfg["retention"], text)
                self.assertIn(cfg["retentionSize"], text)
                self.assertIn(cfg["prom_pvc"], text)
                self.assertIn(f"cluster: {env}", text)
                self.assertIn(f"environment: {env}", text)
                self.assertIn(f"replacement: {env}", text)

                # All monitoring components have bounded requests & limits
                for section in ("prometheusOperator:", "grafana:", "prometheus:", "alertmanager:", "kube-state-metrics:"):
                    self.assertIn(section, text)
                self.assertGreaterEqual(text.count("requests:"), 8)
                self.assertGreaterEqual(text.count("limits:"), 6)

                # Unreachable kubeadm localhost targets disabled
                for disabled in ("kubeEtcd:", "kubeControllerManager:", "kubeScheduler:", "kubeProxy:"):
                    self.assertRegex(text, rf"{disabled}\s*\n\s+enabled:\s*false")

                # Alertmanager Discord config: Watchdog silenced, inhibition rules, env badge, real newlines
                self.assertIn("inhibit_rules:", text)
                self.assertIn('alertname =~ "Watchdog|InfoInhibitor"', text)
                self.assertIn('receiver: "null"', text)
                self.assertIn(
                    'webhook_url: "https://discord.com/api/webhooks/PLACEHOLDER_DISCORD_WEBHOOK_URL"',
                    text,
                )
                self.assertIn(cfg["badge"], text)
                self.assertIn(cfg["url"], text)
                self.assertNotIn("\\n**Description:**", text)
                self.assertIn("message: |-", text)

    def test_dashboards_are_valid_json_registered_in_kustomization_and_have_required_filters(self):
        kustom_text = (MON_DIR / "dashboards" / "kustomization.yaml").read_text(encoding="utf-8")
        expected_dashboards = [
            "k8s-cluster-overview-cm.yaml",
            "essers-proposals-ai-pipeline-cm.yaml",
            "essers-services-overview-cm.yaml",
            "essers-pod-logs-cm.yaml",
        ]
        for filename in expected_dashboards:
            self.assertIn(filename, kustom_text)
            cm_text = (MON_DIR / "dashboards" / filename).read_text(encoding="utf-8")
            self.assertIn("kind: ConfigMap", cm_text)
            self.assertIn('grafana_dashboard: "1"', cm_text)

            dash = _extract_embedded_json(cm_text)
            var_names = [v["name"] for v in dash["templating"]["list"]]
            if filename != "essers-pod-logs-cm.yaml":
                self.assertIn("datasource", var_names, f"{filename} missing datasource variable")
            self.assertIn("cluster", var_names, f"{filename} missing cluster variable")
            self.assertIn("namespace", var_names, f"{filename} missing namespace variable")

            serialized = json.dumps(dash)
            for panel in dash.get("panels", []):
                if panel.get("type") == "logs":
                    for target in panel.get("targets", []):
                        self.assertIn('cluster=~"$cluster"', target["expr"], filename)
                        self.assertIn('namespace=~"$namespace"', target["expr"], filename)
            if filename == "k8s-cluster-overview-cm.yaml":
                self.assertIn("pod", var_names)
                for metric in (
                    "container_cpu_usage_seconds_total",
                    "container_memory_working_set_bytes",
                    "container_network_receive_bytes_total",
                    "container_fs_reads_bytes_total",
                    "kubelet_volume_stats_used_bytes",
                    "node_disk_read_bytes_total",
                ):
                    self.assertIn(metric, serialized)
            if filename == "essers-proposals-ai-pipeline-cm.yaml":
                for metric in (
                    "essers_proposals_total",
                    "essers_proposals_failed_total",
                    "essers_proposals_sftp_up",
                    "essers_proposals_oldest_running_age_seconds",
                    "essers_converter_ai_reviews_total",
                ):
                    self.assertIn(metric, serialized)

    def test_prometheus_rules_have_required_groups_alerts_and_annotations(self):
        text = (MON_DIR / "alerts" / "essers-alerts.yaml").read_text(encoding="utf-8")
        self.assertIn("kind: PrometheusRule", text)
        for group in (
            "name: essers-workload-alerts",
            "name: essers-proposal-pipeline-alerts",
            "name: essers-infrastructure-alerts",
        ):
            self.assertIn(group, text)

        expected_alerts = (
            "ServiceZeroReplicasAvailable",
            "PodCrashLooping",
            "PodOOMKilled",
            "PodFrequentRestarts",
            "PodStuckPending",
            "ContainerNearMemoryLimit",
            "ContainerHighCpuThrottling",
            "MappingProposalSftpUnreachable",
            "MappingProposalAiFailed",
            "MappingProposalAiStuck",
            "MappingProposalUploadErrors",
            "MappingConverterAiReviewErrors",
            "RuntimeSftpBacklogHigh",
            "RuntimeSftpBacklogCritical",
            "RuntimeSftpPollerErrors",
            "RuntimeSftpStorageErrors",
            "RuntimeFilesFailedHigh",
            "RuntimeWorkersSaturated",
            "PvcStorageSpaceWarning",
            "PvcStorageSpaceCritical",
            "PvcInodesHigh",
            "NodeNotReady",
            "NodeHighMemoryUsage",
            "NodeHighDiskUsage",
            "GatewayHigh5xxErrorRate",
            "PrometheusTargetDown",
        )
        for alert in expected_alerts:
            self.assertIn(f"alert: {alert}", text)
        self.assertGreaterEqual(text.count("runbook:"), len(expected_alerts))
        self.assertGreaterEqual(text.count("dashboard_uid:"), len(expected_alerts))

    def test_servicemonitors_network_policies_and_ingress_metrics_align(self):
        sm_text = (MON_DIR / "service-monitors" / "essers-mapping-servicemonitor.yaml").read_text(encoding="utf-8")
        self.assertIn("- mapping-proposal", sm_text)
        self.assertIn("- mapping-converter", sm_text)
        self.assertIn("path: /metrics", sm_text)
        self.assertIn("app.kubernetes.io/name: runtime-backend", sm_text)
        self.assertIn("app.kubernetes.io/name: version-control-backend", sm_text)
        self.assertIn("- sftp-runtime", sm_text)
        self.assertIn("- sftp-shared", sm_text)
        self.assertIn("path: /actuator/prometheus", sm_text)
        self.assertNotIn("frontend", sm_text.split("spec:", 1)[1])

        np_text = (MON_DIR / "network-policies.yaml").read_text(encoding="utf-8")
        self.assertIn("name: allow-prometheus-scrape-monitoring-components", np_text)
        self.assertIn("kubernetes.io/metadata.name: keda", np_text)
        self.assertIn("kubernetes.io/metadata.name: envoy-gateway-system", np_text)
        self.assertIn("port: 19001", np_text)
        self.assertIn("port: 9090", np_text)

        pm_text = (MON_DIR / "service-monitors" / "envoy-gateway-podmonitor.yaml").read_text(encoding="utf-8")
        self.assertIn("envoy-gateway-system", pm_text)
        self.assertIn("/stats/prometheus", pm_text)

        for env in ("testing", "production"):
            eg_text = (ENVOY_GATEWAY_DIR / f"values-{env}.yaml").read_text(encoding="utf-8")
            self.assertIn('prometheus.io/scrape: "true"', eg_text)
            self.assertIn('prometheus.io/port: "19001"', eg_text)
            ep_text = (ENVOY_GATEWAY_DIR / env / "envoy-proxy.yaml").read_text(encoding="utf-8")
            self.assertRegex(ep_text, r"prometheus:\s*\n\s+disable:\s*false")

    def test_log_labels_are_extracted_from_real_kubelet_paths(self):
        config = (MON_DIR / "alloy/config.alloy").read_text(encoding="utf-8")
        encoded = re.search(r'expression\s*=\s*("(?:[^"\\]|\\.)*")', config)
        self.assertIsNotNone(encoded)
        pattern = re.compile(json.loads(encoded.group(1)))
        for namespace, pod, container in [
            ("essers-mapping-testing", "mapping-proposal-7d8f6c-a1b2c", "mapping-proposal"),
            ("kube-system", "kube-apiserver-k8s-master", "kube-apiserver"),
        ]:
            with self.subTest(pod=pod):
                path = f"/var/log/pods/{namespace}_{pod}_12345678-abcd-1234-abcd-123456789abc/{container}/0.log"
                match = pattern.fullmatch(path)
                self.assertIsNotNone(match)
                self.assertEqual(match.groupdict(), {"namespace": namespace, "pod": pod, "container": container})
        self.assertIn('source     = "filename"', config)
        self.assertIn("stage.cri {}", config)
        self.assertIn('cluster     = sys.env("CLUSTER_NAME")', config)
        self.assertIn('environment = sys.env("CLUSTER_NAME")', config)

    def test_cluster_is_a_scrape_target_label_including_kubelet_endpoints(self):
        # Metric relabeling alone does not label the automatically generated `up` series.
        for env in ("testing", "production"):
            text = (MON_DIR / f"values-{env}.yaml").read_text(encoding="utf-8")
            self.assertNotIn("metricRelabelings:", text)
            for name in ("prometheusOperator", "grafana", "prometheus", "alertmanager", "kube-state-metrics", "coreDns", "kubeApiServer"):
                section = re.search(rf"^{re.escape(name)}:\n(.*?)(?=^[A-Za-z][\w-]*:|\Z)", text, re.MULTILINE | re.DOTALL)
                self.assertIsNotNone(section)
                self.assertRegex(section.group(1), rf"relabelings:\s+- targetLabel: cluster\s+replacement: {env}")
            kubelet = text.split("kubelet:\n", 1)[1].split("\ncoreDns:", 1)[0]
            for endpoint in ("relabelings", "cAdvisorRelabelings", "probesRelabelings", "resourceRelabelings"):
                self.assertRegex(kubelet, rf"{endpoint}:\s+- sourceLabels: \[__metrics_path__\]\s+targetLabel: metrics_path\s+- targetLabel: cluster\s+replacement: {env}")

    def test_collector_receives_cluster_and_can_run_on_control_plane(self):
        daemon = (MON_DIR / "alloy/alloy-daemonset.yaml").read_text(encoding="utf-8")
        self.assertRegex(daemon, r"name: CLUSTER_NAME\s+valueFrom:\s+configMapKeyRef:\s+name: monitoring-environment\s+key: CLUSTER_NAME")
        self.assertRegex(daemon, r"key: node-role.kubernetes.io/control-plane\s+operator: Exists\s+effect: NoSchedule")
        self.assertIn("path: /-/ready", daemon)
        self.assertIn("path: /-/healthy", daemon)
        workflow = (REPO_ROOT / ".github/workflows/kubernetes-deploy.yml").read_text(encoding="utf-8")
        create = workflow.index("kubectl create configmap monitoring-environment")
        apply = workflow.index('kubectl apply -k "cluster-addons/monitoring/alloy/"')
        self.assertLess(create, apply)
        self.assertIn('--from-literal=CLUSTER_NAME="${OVERLAY}"', workflow[create:apply])

    def test_pod_log_dashboard_uses_loki_labels_and_scopes_every_query(self):
        dashboard = _extract_embedded_json((MON_DIR / "dashboards/essers-pod-logs-cm.yaml").read_text(encoding="utf-8"))
        variables = {v["name"]: v for v in dashboard["templating"]["list"]}
        for name in ("cluster", "namespace", "pod"):
            self.assertEqual(variables[name]["datasource"], {"type": "loki", "uid": "loki"})
            self.assertEqual(variables[name]["query"]["label"], name)
        self.assertIn('$cluster', variables['namespace']['query']['stream'])
        self.assertIn('$namespace', variables['pod']['query']['stream'])
        for panel in dashboard["panels"]:
            self.assertEqual(panel["datasource"], {"type": "loki", "uid": "loki"})
            for target in panel["targets"]:
                for label in ("cluster", "namespace", "pod"):
                    self.assertIn(f'{label}=~"${label}"', target["expr"])

    def test_loki_retention_has_persistent_compactor_and_bounded_storage(self):
        config = (MON_DIR / "loki/loki.yaml").read_text(encoding="utf-8")
        self.assertRegex(config, r"retention_period:\s*168h")
        self.assertRegex(config, r"retention_enabled:\s*true")
        self.assertRegex(config, r"delete_request_store:\s*filesystem")
        self.assertRegex(config, r"working_directory:\s*/var/loki/compactor")
        self.assertRegex(config, r"period:\s*24h")
        # TSDB retention is performed by the compactor, not the legacy Table Manager.
        self.assertNotIn("table_manager:", config)
        stateful = (MON_DIR / "loki/loki-statefulset.yaml").read_text(encoding="utf-8")
        self.assertIn("mountPath: /var/loki", stateful)
        self.assertIn("volumeClaimTemplates:", stateful)
        self.assertIn("storage: 15Gi", stateful)

    def test_changed_collector_and_loki_configs_roll_out_with_kustomize(self):
        for folder, name, filename in (("alloy", "alloy-k8s-config", "config.alloy"), ("loki", "loki-config", "loki.yaml")):
            with self.subTest(folder=folder):
                text = (MON_DIR / folder / "kustomization.yaml").read_text(encoding="utf-8")
                self.assertIn("configMapGenerator:", text)
                self.assertIn("name: " + name, text)
                self.assertIn("- " + filename, text)
                self.assertNotIn("disableNameSuffixHash: true", text)


if __name__ == "__main__":
    unittest.main()
