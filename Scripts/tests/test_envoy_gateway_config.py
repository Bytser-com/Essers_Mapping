"""Configuration tests for the Envoy Gateway migration (Feature/315-Envoy_Gateway)."""

from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[2]
K8S_DIR = ROOT / "Kubernetes"
EG_DIR = K8S_DIR / "cluster-addons" / "envoy-gateway"


class EnvoyGatewayConfigTests(unittest.TestCase):
    def test_legacy_ingress_nginx_manifests_are_removed(self):
        self.assertFalse((K8S_DIR / "cluster-addons" / "ingress-nginx").exists())
        self.assertFalse((K8S_DIR / "base" / "preparation" / "ingress.yaml").exists())
        self.assertFalse((K8S_DIR / "cluster-addons" / "monitoring" / "service-monitors" / "ingress-nginx-servicemonitor.yaml").exists())

        for yaml_file in K8S_DIR.rglob("*.yaml"):
            text = yaml_file.read_text(encoding="utf-8")
            self.assertNotIn("kind: Ingress\n", text, f"Legacy Ingress still present in {yaml_file}")
            self.assertNotIn("kubernetes.io/metadata.name: ingress-nginx", text, f"Legacy ingress-nginx netpol selector in {yaml_file}")

    def test_envoy_gateway_metal_lb_ips_and_ha_settings(self):
        testing_proxy = (EG_DIR / "testing" / "envoy-proxy.yaml").read_text(encoding="utf-8")
        self.assertIn('metallb.io/loadBalancerIPs: "192.168.100.101"', testing_proxy)
        self.assertIn("replicas: 1", testing_proxy)

        prod_proxy = (EG_DIR / "production" / "envoy-proxy.yaml").read_text(encoding="utf-8")
        self.assertIn('metallb.io/loadBalancerIPs: "192.168.100.201"', prod_proxy)
        self.assertIn("replicas: 2", prod_proxy)
        self.assertIn("envoyPDB:", prod_proxy)

    def test_http_to_https_redirect_and_client_policy(self):
        for env in ("testing", "production"):
            with self.subTest(env=env):
                redirect = (EG_DIR / env / "http-redirect.yaml").read_text(encoding="utf-8")
                self.assertIn("type: RequestRedirect", redirect)
                self.assertIn("scheme: https", redirect)
                self.assertIn("statusCode: 301", redirect)

                ctp = (EG_DIR / env / "client-traffic-policy.yaml").read_text(encoding="utf-8")
                self.assertIn("kind: ClientTrafficPolicy", ctp)
                self.assertIn("numTrustedHops: 1", ctp)
                self.assertIn('minVersion: "1.2"', ctp)

    def test_timeouts_and_sftpgo_cookie_affinity_are_configured(self):
        frontend_route = (K8S_DIR / "base" / "preparation" / "httproute.yaml").read_text(encoding="utf-8")
        self.assertIn("kind: HTTPRoute", frontend_route)
        self.assertIn("kind: BackendTrafficPolicy", frontend_route)
        self.assertIn("requestTimeout: 300s", frontend_route)
        self.assertIn("connectTimeout: 60s", frontend_route)

        testing_exposure = (K8S_DIR / "overlays" / "testing" / "testing-public-exposure.yaml").read_text(encoding="utf-8")
        self.assertIn("type: ConsistentHash", testing_exposure)
        self.assertIn("name: sftpgo_shared_route", testing_exposure)
        self.assertIn("name: sftpgo_runtime_route", testing_exposure)
        self.assertIn("requestTimeout: 300s", testing_exposure)

        prod_grafana = (K8S_DIR / "cluster-addons" / "monitoring" / "gateway" / "httproute-production.yaml").read_text(encoding="utf-8")
        self.assertIn("requestTimeout: 600s", prod_grafana)

    def test_rollback_procedure_is_documented(self):
        readme = (EG_DIR / "README.md").read_text(encoding="utf-8")
        self.assertIn("## Rollback Procedure", readme)
        self.assertIn("git revert", readme)
        self.assertIn("ingress-nginx", readme)


if __name__ == "__main__":
    unittest.main()
