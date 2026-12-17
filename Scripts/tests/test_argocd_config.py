"""Basic sanity tests for the Argo CD GitOps configuration (IT2627T06-316)."""

from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[2]
ARGOCD_DIR = ROOT / "Kubernetes" / "cluster-addons" / "argocd"


class ArgoCdConfigTests(unittest.TestCase):
    def test_secrets_template_is_excluded_from_kustomize_base(self):
        kustomization = (ROOT / "Kubernetes/base/common/kustomization.yaml").read_text(encoding="utf-8")
        # Only check non-comment lines so a helpful comment can still explain why.
        active_lines = [line.strip() for line in kustomization.splitlines() if not line.strip().startswith("#")]
        self.assertFalse(any("secrets.yaml" in line for line in active_lines))

    def test_argocd_server_stays_internal_only(self):
        values = (ARGOCD_DIR / "values.yaml").read_text(encoding="utf-8")
        self.assertIn("type: ClusterIP", values)
        self.assertIn("enabled: false", values)
        self.assertNotIn("LoadBalancer", values)

    def test_project_restricts_repo_and_namespaces(self):
        project = (ARGOCD_DIR / "project.yaml").read_text(encoding="utf-8")
        self.assertIn("kind: AppProject", project)
        self.assertIn("name: essers-mapping", project)
        self.assertIn("https://github.com/Bytser-com/Essers_Mapping.git", project)
        self.assertIn("essers-mapping-testing", project)
        self.assertIn("essers-mapping-production", project)
        self.assertNotIn('kind: "*"', project)
        self.assertNotIn("kind: Secret", project)
        for kind in ("Deployment", "StatefulSet", "Job", "Service", "HTTPRoute", "BackendTrafficPolicy", "NetworkPolicy", "ScaledObject", "PodDisruptionBudget"):
            self.assertIn(f"kind: {kind}", project)
        self.assertNotIn("kind: Ingress", project)

    def test_applications_match_branches_and_auto_sync(self):
        expected = {
            "testing": ("Testing", "Kubernetes/overlays/testing", "essers-mapping-testing"),
            "production": ("main", "Kubernetes/overlays/production", "essers-mapping-production"),
        }
        for env, (branch, path, namespace) in expected.items():
            with self.subTest(env=env):
                app = (ARGOCD_DIR / "applications" / f"{env}.yaml").read_text(encoding="utf-8")
                self.assertIn("kind: Application", app)
                self.assertIn(f"name: {namespace}", app)
                self.assertIn("project: essers-mapping", app)
                self.assertIn(f"targetRevision: {branch}", app)
                self.assertIn(f"path: {path}", app)
                self.assertIn(f"namespace: {namespace}", app)
                self.assertIn("prune: true", app)
                self.assertIn("selfHeal: true", app)
                self.assertIn("RespectIgnoreDifferences=true", app)

    def test_deploy_workflow_installs_and_syncs_argocd(self):
        workflow = (ROOT / ".github/workflows/kubernetes-deploy.yml").read_text(encoding="utf-8")
        for var in (
            "LONGHORN_CHART_VERSION",
            "ENVOY_GATEWAY_CHART_VERSION",
            "PROMETHEUS_STACK_CHART_VERSION",
            "KEDA_CHART_VERSION",
            "METRICS_SERVER_CHART_VERSION",
            "ARGOCD_CHART_VERSION",
        ):
            self.assertIn(f"{var}:", workflow)
            self.assertIn(f'--version "${{{var}}}"', workflow)
        self.assertIn("helm upgrade --install metrics-server metrics-server/metrics-server", workflow)
        self.assertIn("helm upgrade --install argocd argo/argo-cd", workflow)
        self.assertIn('grep -q "CHANGE_ME_" "base/common/secrets.yaml"', workflow)
        self.assertIn('cluster-addons/argocd/applications/${OVERLAY}.yaml', workflow)
        self.assertIn('kubectl apply -n "$NAMESPACE" -f "base/common/secrets.yaml"', workflow)

    def test_metrics_server_and_keda_dns_config(self):
        ms_values = (ROOT / "Kubernetes/cluster-addons/metrics-server/values.yaml").read_text(encoding="utf-8")
        self.assertIn("--kubelet-insecure-tls", ms_values)
        for overlay in ("testing", "production", "datacenter"):
            with self.subTest(overlay=overlay):
                scaled = (ROOT / f"Kubernetes/overlays/{overlay}/keda-scaledobject.yaml").read_text(encoding="utf-8")
                self.assertIn("http://kube-prometheus-stack-prometheus.monitoring.svc:9090", scaled)
                self.assertNotIn(".svc.cluster.local", scaled)

    def test_monitoring_operator_netpol_and_skip_addons_wiring(self):
        netpol = (ROOT / "Kubernetes/cluster-addons/monitoring/network-policies.yaml").read_text(encoding="utf-8")
        self.assertIn("app: k8s-mon-operator", netpol)
        self.assertNotIn("app: kube-prometheus-stack-operator", netpol)

        infra = (ROOT / ".github/workflows/infra-pipeline.yml").read_text(encoding="utf-8")
        self.assertIn("skip_addons:", infra)
        self.assertIn("inputs.skip_addons", infra)

        deploy = (ROOT / ".github/workflows/kubernetes-deploy.yml").read_text(encoding="utf-8")
        self.assertIn("steps.addons.outputs.run == 'true'", deploy)
        self.assertIn(":(top)Kubernetes/cluster-addons", deploy)
        self.assertNotIn('git diff --name-only "${EVENT_BEFORE}" "${GITHUB_SHA}" | grep -qE', deploy)

    def test_service_accounts_use_public_ghcr_pulls(self):
        manifests = [
            "Kubernetes/base/preparation/frontend.yaml",
            "Kubernetes/base/preparation/mapping-converter.yaml",
            "Kubernetes/base/preparation/mapping-proposal.yaml",
            "Kubernetes/base/preparation/version-control-backend.yaml",
            "Kubernetes/base/runtime/runtime-backend.yaml",
        ]
        for rel in manifests:
            with self.subTest(manifest=rel):
                text = (ROOT / rel).read_text(encoding="utf-8")
                self.assertIn("imagePullSecrets: []", text)
                self.assertNotIn("name: ghcr-pull-secret", text)

    def test_argocd_applications_ignore_keda_scaledobject_mutations(self):
        for env in ("testing", "production"):
            with self.subTest(env=env):
                app = (ARGOCD_DIR / "applications" / f"{env}.yaml").read_text(encoding="utf-8")
                self.assertIn("kind: ScaledObject", app)
                self.assertIn("keda-operator", app)

    def test_argocd_applications_use_hybrid_image_ignore_for_service_cd(self):
        for env in ("testing", "production"):
            with self.subTest(env=env):
                app = (ARGOCD_DIR / "applications" / f"{env}.yaml").read_text(encoding="utf-8")
                self.assertIn(".spec.template.spec.containers[].image", app)
        workflow = (ROOT / ".github/workflows/service-cd.yml").read_text(encoding="utf-8")
        self.assertIn("needs.select.outputs.branch == 'main' && 'production' || 'testing'", workflow)
        self.assertNotIn("gitops_handoff:", workflow)

    def test_production_overlay_fits_single_8gb_worker(self):
        kustomization = (ROOT / "Kubernetes/overlays/production/kustomization.yaml").read_text(encoding="utf-8")
        self.assertNotIn("count: 3", kustomization)
        hpa = (ROOT / "Kubernetes/overlays/production/hpa.yaml").read_text(encoding="utf-8")
        self.assertNotIn("minReplicas: 3", hpa)
        patch = (ROOT / "Kubernetes/overlays/production/patches/resources-patch.yaml").read_text(encoding="utf-8")
        self.assertNotIn("minAvailable: 2", patch)
        self.assertIn("maxSurge: 0", patch)


if __name__ == "__main__":
    unittest.main()
