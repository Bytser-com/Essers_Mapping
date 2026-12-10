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
        for kind in ("Deployment", "Service", "Ingress", "NetworkPolicy", "ScaledObject", "PodDisruptionBudget"):
            self.assertIn(f"kind: {kind}", project)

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
        self.assertIn("ARGOCD_CHART_VERSION:", workflow)
        self.assertIn("helm upgrade --install argocd argo/argo-cd", workflow)
        self.assertIn('--version "${ARGOCD_CHART_VERSION}"', workflow)
        self.assertIn('grep -q "CHANGE_ME_" "base/common/secrets.yaml"', workflow)
        self.assertIn('cluster-addons/argocd/applications/${OVERLAY}.yaml', workflow)
        self.assertIn('kubectl apply -n "$NAMESPACE" -f "base/common/secrets.yaml"', workflow)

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


if __name__ == "__main__":
    unittest.main()
