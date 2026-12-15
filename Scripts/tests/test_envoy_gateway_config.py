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
        self.assertIn("podAntiAffinity:", prod_proxy)

    def test_http_to_https_redirect_and_client_policy(self):
        base_kustomization = (EG_DIR / "base" / "kustomization.yaml").read_text(encoding="utf-8")
        self.assertIn("http-redirect.yaml", base_kustomization)
        self.assertIn("client-traffic-policy.yaml", base_kustomization)

        redirect = (EG_DIR / "base" / "http-redirect.yaml").read_text(encoding="utf-8")
        self.assertIn("type: RequestRedirect", redirect)
        self.assertIn("scheme: https", redirect)
        self.assertIn("statusCode: 301", redirect)

        ctp = (EG_DIR / "base" / "client-traffic-policy.yaml").read_text(encoding="utf-8")
        self.assertIn("kind: ClientTrafficPolicy", ctp)
        self.assertIn("numTrustedHops: 1", ctp)
        self.assertIn('minVersion: "1.2"', ctp)

    def test_grafana_certificates_separate_public_and_internal_domains(self):
        testing_certs = (EG_DIR / "testing" / "certificates.yaml").read_text(encoding="utf-8")
        self.assertIn("name: grafana-testing-tls", testing_certs)
        self.assertIn("name: grafana-local-testing-tls", testing_certs)
        self.assertNotIn("letsencrypt-staging", testing_certs)

        prod_certs = (EG_DIR / "production" / "certificates.yaml").read_text(encoding="utf-8")
        self.assertIn("name: grafana-production-tls", prod_certs)
        self.assertIn("name: grafana-internal-production-tls", prod_certs)

        for env in ("testing", "production"):
            with self.subTest(env=env):
                gateway = (EG_DIR / env / "gateway.yaml").read_text(encoding="utf-8")
                self.assertNotIn("from: All", gateway)
                self.assertIn("from: Selector", gateway)
                self.assertIn(f"kubernetes.io/metadata.name: essers-mapping-{env}", gateway)
                self.assertIn("kubernetes.io/metadata.name: monitoring", gateway)

    def test_deploy_workflow_waits_for_programmed_gateway(self):
        workflow = (ROOT / ".github" / "workflows" / "kubernetes-deploy.yml").read_text(encoding="utf-8")
        self.assertIn("kubectl wait --for=condition=Programmed gateway/essers-gateway -n envoy-gateway-system", workflow)
        self.assertEqual(workflow.count("Validating Kustomize build for cluster addon: envoy-gateway"), 1)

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

        prod_exposure = (K8S_DIR / "overlays" / "production" / "runtime-public-exposure.yaml").read_text(encoding="utf-8")
        self.assertIn("sftp-runtime-production-essers.shystack.com", prod_exposure)
        self.assertIn("type: ConsistentHash", prod_exposure)
        self.assertIn("name: sftpgo_runtime_route", prod_exposure)
        self.assertIn("allow-ingress-to-sftp-runtime-web-production", prod_exposure)

        prod_certs = (EG_DIR / "production" / "certificates.yaml").read_text(encoding="utf-8")
        self.assertIn("name: essers-sftp-runtime-production-tls", prod_certs)
        prod_gateway = (EG_DIR / "production" / "gateway.yaml").read_text(encoding="utf-8")
        self.assertIn("hostname: sftp-runtime-production-essers.shystack.com", prod_gateway)

        prod_grafana = (K8S_DIR / "cluster-addons" / "monitoring" / "gateway" / "httproute-production.yaml").read_text(encoding="utf-8")
        self.assertIn("requestTimeout: 600s", prod_grafana)

    def test_cloudflared_netpol_and_readme_match_envoy_gateway(self):
        cf_netpol = (K8S_DIR / "cluster-addons" / "cloudflared" / "network-policy.yaml").read_text(encoding="utf-8")
        self.assertIn("kubernetes.io/metadata.name: envoy-gateway-system", cf_netpol)
        self.assertIn("port: 10080", cf_netpol)
        self.assertIn("port: 10443", cf_netpol)

        cf_readme = (K8S_DIR / "cluster-addons" / "cloudflared" / "README.md").read_text(encoding="utf-8")
        self.assertNotIn("http://192.168.100.101:80", cf_readme)
        self.assertNotIn("http://192.168.100.201:80", cf_readme)
        self.assertIn("https://192.168.100.101:443", cf_readme)
        self.assertIn("https://192.168.100.201:443", cf_readme)
        self.assertIn("sftp-runtime-production-essers.shystack.com", cf_readme)

    def test_rollback_procedure_is_documented(self):
        readme = (EG_DIR / "README.md").read_text(encoding="utf-8")
        self.assertIn("## Rollback Procedure", readme)
        self.assertIn("git revert", readme)
        self.assertIn("ingress-nginx", readme)


if __name__ == "__main__":
    unittest.main()
