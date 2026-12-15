"""Configuration, security, and persistence tests for Kubernetes Keycloak (story 323)."""

import json
import shutil
import subprocess
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
K8S_DIR = ROOT / "Kubernetes"
AUTH_DIR = K8S_DIR / "base" / "auth"
WORKFLOW_FILE = ROOT / ".github" / "workflows" / "kubernetes-deploy.yml"


def _load_yaml_docs(path: Path) -> list[dict]:
    return [doc for doc in yaml.safe_load_all(path.read_text(encoding="utf-8")) if doc]


def _find_doc(docs: list[dict], kind: str, name: str) -> dict:
    for doc in docs:
        if doc.get("kind") == kind and doc.get("metadata", {}).get("name") == name:
            return doc
    raise AssertionError(f"Missing {kind}/{name}")


class KeycloakKubernetesConfigTests(unittest.TestCase):
    def test_postgres_uses_statefulset_with_longhorn_pvc_and_secrets(self):
        docs = _load_yaml_docs(AUTH_DIR / "keycloak-postgres.yaml")
        sts = _find_doc(docs, "StatefulSet", "keycloak-postgres")

        spec = sts["spec"]
        self.assertEqual(spec["serviceName"], "keycloak-postgres")
        self.assertEqual(spec["replicas"], 1)

        vcts = spec["volumeClaimTemplates"]
        self.assertEqual(len(vcts), 1)
        pvc_spec = vcts[0]["spec"]
        self.assertEqual(pvc_spec["storageClassName"], "longhorn")
        self.assertIn("ReadWriteOnce", pvc_spec["accessModes"])

        pod_sec = spec["template"]["spec"]["securityContext"]
        self.assertTrue(pod_sec["runAsNonRoot"])

        container = spec["template"]["spec"]["containers"][0]
        self.assertEqual(container["image"], "postgres:16-alpine")
        env_by_name = {item["name"]: item for item in container["env"]}
        for key in ("POSTGRES_DB", "POSTGRES_USER", "POSTGRES_PASSWORD"):
            secret_ref = env_by_name[key]["valueFrom"]["secretKeyRef"]
            self.assertEqual(secret_ref["name"], "keycloak-db-credentials")
            self.assertEqual(secret_ref["key"], key)

    def test_keycloak_deployment_uses_postgres_import_realm_https_proxy_and_secrets(self):
        docs = _load_yaml_docs(AUTH_DIR / "keycloak.yaml")
        dep = _find_doc(docs, "Deployment", "keycloak")
        container = dep["spec"]["template"]["spec"]["containers"][0]

        self.assertEqual(container["args"], ["start", "--import-realm"])
        env_by_name = {item["name"]: item for item in container["env"]}
        self.assertEqual(env_by_name["KC_DB"]["value"], "postgres")
        self.assertEqual(env_by_name["KC_DB_URL_HOST"]["value"], "keycloak-postgres")
        self.assertEqual(env_by_name["KC_HTTP_RELATIVE_PATH"]["value"], "/auth")
        self.assertEqual(env_by_name["KC_PROXY_HEADERS"]["value"], "xforwarded")
        self.assertEqual(env_by_name["KC_HEALTH_ENABLED"]["value"], "true")

        self.assertEqual(
            env_by_name["KC_DB_PASSWORD"]["valueFrom"]["secretKeyRef"]["name"],
            "keycloak-db-credentials",
        )
        self.assertEqual(
            env_by_name["KC_BOOTSTRAP_ADMIN_PASSWORD"]["valueFrom"]["secretKeyRef"]["name"],
            "keycloak-admin-credentials",
        )
        self.assertEqual(container["readinessProbe"]["httpGet"]["path"], "/auth/health/ready")
        self.assertEqual(container["livenessProbe"]["httpGet"]["path"], "/auth/health/live")

    def test_realm_configs_define_pkce_client_roles_https_and_no_passwords_in_git(self):
        realm_files = [
            (AUTH_DIR / "realm-configmap.yaml", "https://your-domain.example.com/*"),
            (K8S_DIR / "overlays" / "testing" / "patches" / "auth-config-patch.yaml", "https://testing-essers.shystack.com/*"),
            (K8S_DIR / "overlays" / "production" / "patches" / "auth-config-patch.yaml", "https://production-essers.shystack.com/*"),
        ]

        for path, expected_redirect in realm_files:
            docs = _load_yaml_docs(path)
            cm = _find_doc(docs, "ConfigMap", "keycloak-realm-config")
            realm = json.loads(cm["data"]["essers-mapping-realm.json"])

            self.assertEqual(realm["realm"], "essers-mapping")
            self.assertEqual(realm["sslRequired"], "external")
            self.assertNotIn("users", realm, f"No plaintext users/passwords allowed in {path}")

            role_names = {role["name"] for role in realm["roles"]["realm"]}
            self.assertIn("analyst", role_names)

            client = next(c for c in realm["clients"] if c["clientId"] == "essers-frontend")
            self.assertTrue(client["publicClient"])
            self.assertTrue(client["standardFlowEnabled"])
            self.assertFalse(client["implicitFlowEnabled"])
            self.assertFalse(client["directAccessGrantsEnabled"])
            self.assertEqual(client["attributes"]["pkce.code.challenge.method"], "S256")
            self.assertIn(expected_redirect, client["redirectUris"])

    def test_httproutes_expose_auth_over_https_to_keycloak(self):
        docs = _load_yaml_docs(K8S_DIR / "base" / "preparation" / "httproute.yaml")
        for route_name in ("essers-frontend-route", "essers-frontend-lan-route"):
            route = _find_doc(docs, "HTTPRoute", route_name)
            callback_rules = [
                r for r in route["spec"]["rules"]
                if any(m.get("path", {}).get("value") == "/auth/callback" for m in r.get("matches", []))
            ]
            self.assertEqual(len(callback_rules), 1, f"{route_name} must route /auth/callback to frontend")
            self.assertEqual(callback_rules[0]["backendRefs"][0]["name"], "frontend")
            self.assertEqual(callback_rules[0]["backendRefs"][0]["port"], 8080)

            auth_rules = [
                r for r in route["spec"]["rules"]
                if any(m.get("path", {}).get("value") == "/auth" for m in r.get("matches", []))
            ]
            self.assertEqual(len(auth_rules), 1, f"{route_name} must route /auth")
            self.assertEqual(auth_rules[0]["backendRefs"][0]["name"], "keycloak")
            self.assertEqual(auth_rules[0]["backendRefs"][0]["port"], 8080)

    def test_network_policies_isolate_postgres_and_allow_jwks_from_backends(self):
        docs = _load_yaml_docs(K8S_DIR / "base" / "common" / "network-policies.yaml")

        pg_policy = _find_doc(docs, "NetworkPolicy", "allow-keycloak-to-postgres")
        self.assertEqual(pg_policy["spec"]["podSelector"]["matchLabels"]["app.kubernetes.io/name"], "keycloak-postgres")
        self.assertEqual(len(pg_policy["spec"]["ingress"]), 1)
        self.assertEqual(
            pg_policy["spec"]["ingress"][0]["from"][0]["podSelector"]["matchLabels"]["app.kubernetes.io/name"],
            "keycloak",
        )
        self.assertEqual(pg_policy["spec"]["ingress"][0]["ports"][0]["port"], 5432)

        kc_policy = _find_doc(docs, "NetworkPolicy", "allow-ingress-to-keycloak")
        sources = [rule["from"][0] for rule in kc_policy["spec"]["ingress"]]
        has_envoy = any(
            s.get("namespaceSelector", {}).get("matchLabels", {}).get("kubernetes.io/metadata.name") == "envoy-gateway-system"
            for s in sources
        )
        has_prep_backends = any(
            s.get("podSelector", {}).get("matchLabels", {}).get("essers.io/zone") == "preparation"
            and s.get("podSelector", {}).get("matchLabels", {}).get("app.kubernetes.io/tier") == "backend"
            for s in sources
        )
        self.assertTrue(has_envoy)
        self.assertTrue(has_prep_backends)

        prep_egress = _find_doc(docs, "NetworkPolicy", "restrict-preparation-backends-egress")
        egress_to_keycloak = any(
            any(
                dest.get("podSelector", {}).get("matchLabels", {}).get("app.kubernetes.io/name") == "keycloak"
                for dest in rule.get("to", [])
            )
            for rule in prep_egress["spec"]["egress"]
        )
        self.assertTrue(egress_to_keycloak)

    def test_secrets_templates_have_placeholders_and_cd_workflow_injects_them(self):
        secret_docs = _load_yaml_docs(K8S_DIR / "base" / "common" / "secrets.yaml")
        db_secret = _find_doc(secret_docs, "Secret", "keycloak-db-credentials")
        admin_secret = _find_doc(secret_docs, "Secret", "keycloak-admin-credentials")

        self.assertEqual(db_secret["stringData"]["POSTGRES_PASSWORD"], "CHANGE_ME_KEYCLOAK_DB_PASSWORD")
        self.assertEqual(admin_secret["stringData"]["KC_BOOTSTRAP_ADMIN_PASSWORD"], "CHANGE_ME_KEYCLOAK_ADMIN_PASSWORD")

        workflow_text = WORKFLOW_FILE.read_text(encoding="utf-8")
        self.assertIn("secrets.KEYCLOAK_DB_PASSWORD", workflow_text)
        self.assertIn("secrets.KEYCLOAK_ADMIN_PASSWORD", workflow_text)
        self.assertIn("CHANGE_ME_KEYCLOAK_DB_PASSWORD", workflow_text)
        self.assertIn("CHANGE_ME_KEYCLOAK_ADMIN_PASSWORD", workflow_text)

        github_secret = _find_doc(secret_docs, "Secret", "keycloak-github-sso-credentials")
        self.assertEqual(github_secret["stringData"]["GITHUB_SSO_CLIENT_ID"], "CHANGE_ME_GITHUB_SSO_CLIENT_ID")
        self.assertEqual(github_secret["stringData"]["GITHUB_SSO_CLIENT_SECRET"], "CHANGE_ME_GITHUB_SSO_CLIENT_SECRET")
        self.assertIn("vars.SSO_GITHUB_CLIENT_ID", workflow_text)
        self.assertIn("secrets.SSO_GITHUB_CLIENT_SECRET", workflow_text)
        self.assertIn("CHANGE_ME_GITHUB_SSO_CLIENT_ID", workflow_text)
        self.assertIn("CHANGE_ME_GITHUB_SSO_CLIENT_SECRET", workflow_text)

    def test_github_sso_sync_job_and_egress_policies(self):
        job_docs = _load_yaml_docs(AUTH_DIR / "keycloak-github-idp-job.yaml")
        job = _find_doc(job_docs, "Job", "keycloak-github-idp-sync")
        annotations = job["metadata"].get("annotations", {})
        self.assertEqual(annotations.get("argocd.argoproj.io/hook"), "PostSync")
        self.assertEqual(annotations.get("argocd.argoproj.io/hook-delete-policy"), "BeforeHookCreation")

        container = job["spec"]["template"]["spec"]["containers"][0]
        script = "\n".join(container["command"])
        self.assertIn("CHANGE_ME_GITHUB_SSO_CLIENT_ID", script)
        self.assertIn("CHANGE_ME_GITHUB_SSO_CLIENT_SECRET", script)
        env_by_name = {item["name"]: item for item in container["env"]}

        for key in ("GITHUB_SSO_CLIENT_ID", "GITHUB_SSO_CLIENT_SECRET"):
            secret_ref = env_by_name[key]["valueFrom"]["secretKeyRef"]
            self.assertEqual(secret_ref["name"], "keycloak-github-sso-credentials")
            self.assertEqual(secret_ref["key"], key)

        netpol_docs = _load_yaml_docs(K8S_DIR / "base" / "common" / "network-policies.yaml")
        kc_egress = _find_doc(netpol_docs, "NetworkPolicy", "restrict-keycloak-egress")
        egress_ports = [
            p.get("port")
            for rule in kc_egress["spec"]["egress"]
            for p in rule.get("ports", [])
        ]
        self.assertIn(443, egress_ports)
        _find_doc(netpol_docs, "NetworkPolicy", "restrict-keycloak-github-idp-sync-egress")

    def test_overlay_frontend_runtime_config_matches_oidc_issuer_uri(self):
        overlays = {
            "testing": "https://testing-essers.shystack.com/auth/realms/essers-mapping",
            "production": "https://production-essers.shystack.com/auth/realms/essers-mapping",
        }
        for env_name, expected_issuer in overlays.items():
            overlay_dir = K8S_DIR / "overlays" / env_name
            kustomization = yaml.safe_load((overlay_dir / "kustomization.yaml").read_text(encoding="utf-8"))
            literals = kustomization["configMapGenerator"][0]["literals"]
            self.assertIn(f"OIDC_ISSUER_URI={expected_issuer}", literals)
            self.assertIn(
                "OIDC_JWKS_URI=http://keycloak:8080/auth/realms/essers-mapping/protocol/openid-connect/certs",
                literals,
            )

            patch_docs = _load_yaml_docs(overlay_dir / "patches" / "auth-config-patch.yaml")
            fe_cm = _find_doc(patch_docs, "ConfigMap", "frontend-runtime-config")
            fe_cfg = json.loads(fe_cm["data"]["config.json"])
            self.assertEqual(fe_cfg["oidcAuthority"], expected_issuer)
            self.assertEqual(fe_cfg["oidcClientId"], "essers-frontend")
            self.assertEqual(fe_cfg["oidcRequiredRole"], "analyst")

    @unittest.skipUnless(shutil.which("kubectl"), "kubectl not installed")
    def test_kustomize_builds_all_overlays_cleanly(self):
        for rel in ("base", "overlays/testing", "overlays/production", "overlays/datacenter"):
            result = subprocess.run(
                ["kubectl", "kustomize", str(K8S_DIR / rel)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(result.returncode, 0, f"kustomize failed for {rel}: {result.stderr}")


if __name__ == "__main__":
    unittest.main()
