"""Configuration and referential-integrity tests for Envoy Gateway (Feature/315-Envoy_Gateway)."""

from pathlib import Path
import unittest
import yaml

ROOT = Path(__file__).resolve().parents[2]
K8S_DIR = ROOT / "Kubernetes"
EG_DIR = K8S_DIR / "cluster-addons" / "envoy-gateway"
MON_DIR = K8S_DIR / "cluster-addons" / "monitoring"


def _load_yaml_docs(path: Path) -> list[dict]:
    return [doc for doc in yaml.safe_load_all(path.read_text(encoding="utf-8")) if doc]


class EnvoyGatewayConfigTests(unittest.TestCase):
    def test_legacy_ingress_nginx_manifests_are_removed(self):
        self.assertFalse((K8S_DIR / "cluster-addons" / "ingress-nginx").exists())
        self.assertFalse((K8S_DIR / "base" / "preparation" / "ingress.yaml").exists())
        self.assertFalse((MON_DIR / "service-monitors" / "ingress-nginx-servicemonitor.yaml").exists())

        for yaml_file in K8S_DIR.rglob("*.yaml"):
            text = yaml_file.read_text(encoding="utf-8")
            self.assertNotIn("kind: Ingress\n", text, f"Legacy Ingress still present in {yaml_file}")
            self.assertNotIn("kubernetes.io/metadata.name: ingress-nginx", text, f"Legacy ingress-nginx netpol selector in {yaml_file}")

    def test_envoy_gateway_metal_lb_ips_and_ha_settings(self):
        testing_proxy = _load_yaml_docs(EG_DIR / "testing" / "envoy-proxy.yaml")[0]
        testing_k8s = testing_proxy["spec"]["provider"]["kubernetes"]
        self.assertEqual(testing_k8s["envoyService"]["annotations"]["metallb.io/loadBalancerIPs"], "192.168.100.101")
        self.assertEqual(testing_k8s["envoyDeployment"]["replicas"], 1)

        prod_proxy = _load_yaml_docs(EG_DIR / "production" / "envoy-proxy.yaml")[0]
        prod_k8s = prod_proxy["spec"]["provider"]["kubernetes"]
        self.assertEqual(prod_k8s["envoyService"]["annotations"]["metallb.io/loadBalancerIPs"], "192.168.100.201")
        self.assertEqual(prod_k8s["envoyDeployment"]["replicas"], 2)
        self.assertEqual(prod_k8s["envoyPDB"]["minAvailable"], 1)
        self.assertIn("podAntiAffinity", prod_k8s["envoyDeployment"]["pod"]["affinity"])

        testing_values = _load_yaml_docs(EG_DIR / "values-testing.yaml")[0]
        self.assertEqual(testing_values["kubernetesClusterDomain"], "essers-k8s-testing.lan")

        prod_values = _load_yaml_docs(EG_DIR / "values-production.yaml")[0]
        self.assertEqual(prod_values["kubernetesClusterDomain"], "essers-k8s-production.lan")
        self.assertEqual(prod_values["deployment"]["replicas"], 2)
        self.assertEqual(prod_values["podDisruptionBudget"]["minAvailable"], 1)
        self.assertIn("podAntiAffinity", prod_values["deployment"]["pod"]["affinity"])

    def test_http_to_https_redirect_client_policy_and_proxy_netpol(self):
        base_kustomization = _load_yaml_docs(EG_DIR / "base" / "kustomization.yaml")[0]
        for res in ("gateway-class.yaml", "client-traffic-policy.yaml", "http-redirect.yaml", "network-policy.yaml"):
            self.assertIn(res, base_kustomization["resources"])

        redirect = _load_yaml_docs(EG_DIR / "base" / "http-redirect.yaml")[0]
        flt = redirect["spec"]["rules"][0]["filters"][0]
        self.assertEqual(flt["type"], "RequestRedirect")
        self.assertEqual(flt["requestRedirect"]["scheme"], "https")
        self.assertEqual(flt["requestRedirect"]["statusCode"], 301)

        ctp = _load_yaml_docs(EG_DIR / "base" / "client-traffic-policy.yaml")[0]
        self.assertEqual(ctp["kind"], "ClientTrafficPolicy")
        self.assertEqual(ctp["spec"]["clientIPDetection"]["xForwardedFor"]["numTrustedHops"], 1)
        self.assertEqual(ctp["spec"]["tls"]["minVersion"], "1.2")

        proxy_np = _load_yaml_docs(EG_DIR / "base" / "network-policy.yaml")[0]
        self.assertEqual(proxy_np["kind"], "NetworkPolicy")
        self.assertEqual(proxy_np["spec"]["podSelector"]["matchLabels"]["app.kubernetes.io/component"], "proxy")
        open_ports = {p["port"] for r in proxy_np["spec"]["ingress"] if "from" not in r for p in r.get("ports", [])}
        self.assertTrue({10080, 10443, 19003}.issubset(open_ports), f"Expected 10080, 10443, 19003 in {open_ports}")
        ports_19001 = [r for r in proxy_np["spec"]["ingress"] if any(p["port"] == 19001 for p in r.get("ports", []))]
        self.assertEqual(len(ports_19001), 1)
        self.assertEqual(ports_19001[0]["from"][0]["namespaceSelector"]["matchLabels"]["kubernetes.io/metadata.name"], "monitoring")
        self.assertEqual(ports_19001[0]["from"][0]["podSelector"]["matchLabels"]["app.kubernetes.io/name"], "prometheus")

    def test_gateway_certificates_and_listeners_referential_integrity(self):
        for env in ("testing", "production"):
            with self.subTest(env=env):
                certs = _load_yaml_docs(EG_DIR / env / "certificates.yaml")
                secret_names = {c["spec"]["secretName"] for c in certs if c["kind"] == "Certificate"}
                for c in certs:
                    self.assertNotEqual(c["spec"]["issuerRef"]["name"], "letsencrypt-staging")

                gateway = _load_yaml_docs(EG_DIR / env / "gateway.yaml")[0]
                self.assertEqual(gateway["kind"], "Gateway")
                listeners = gateway["spec"]["listeners"]
                for listener in listeners:
                    allowed = listener["allowedRoutes"]["namespaces"]["from"]
                    self.assertNotEqual(allowed, "All", f"Listener {listener['name']} in {env} must not allow All namespaces")
                    if listener["protocol"] == "HTTPS":
                        for cert_ref in listener["tls"]["certificateRefs"]:
                            self.assertIn(
                                cert_ref["name"],
                                secret_names,
                                f"Listener {listener['name']} in {env} references missing Certificate secret {cert_ref['name']}",
                            )

    def test_httproutes_and_backend_traffic_policies_referential_integrity(self):
        env_files = {
            "testing": [
                (K8S_DIR / "overlays" / "testing" / "testing-public-exposure.yaml", "essers-mapping-testing"),
                (MON_DIR / "gateway" / "httproute-testing.yaml", "monitoring"),
            ],
            "production": [
                (K8S_DIR / "overlays" / "production" / "runtime-public-exposure.yaml", "essers-mapping-production"),
                (MON_DIR / "gateway" / "httproute-production.yaml", "monitoring"),
            ],
        }

        base_docs = _load_yaml_docs(K8S_DIR / "base" / "preparation" / "httproute.yaml")
        base_route_names = {d["metadata"]["name"] for d in base_docs if d["kind"] == "HTTPRoute"}
        for btp in (d for d in base_docs if d["kind"] == "BackendTrafficPolicy"):
            for target in btp["spec"]["targetRefs"]:
                self.assertIn(target["name"], base_route_names)

        for env, files in env_files.items():
            with self.subTest(env=env):
                gateway = _load_yaml_docs(EG_DIR / env / "gateway.yaml")[0]
                listeners_by_name = {l["name"]: l for l in gateway["spec"]["listeners"]}

                # Verify base frontend routes attach to valid listeners and patch hostnames match
                patch_docs = _load_yaml_docs(K8S_DIR / "overlays" / env / "patches" / "loadbalancer-ips-patch.yaml")
                frontend_patch = next(d for d in patch_docs if d["kind"] == "HTTPRoute")
                self.assertEqual(
                    frontend_patch["spec"]["hostnames"],
                    [listeners_by_name["https-frontend"]["hostname"]],
                )
                self.assertIn("https-lan-fallback", listeners_by_name)

                for path, expected_ns in files:
                    docs = _load_yaml_docs(path)
                    routes = {d["metadata"]["name"]: d for d in docs if d["kind"] == "HTTPRoute"}
                    policies = [d for d in docs if d["kind"] == "BackendTrafficPolicy"]

                    for route_name, route in routes.items():
                        route_hosts = set(route["spec"].get("hostnames", []))
                        for parent in route["spec"]["parentRefs"]:
                            section = parent["sectionName"]
                            self.assertIn(section, listeners_by_name, f"{route_name} references unknown listener {section} in {env}")
                            listener = listeners_by_name[section]
                            allowed_ns = listener["allowedRoutes"]["namespaces"]["selector"]["matchLabels"]["kubernetes.io/metadata.name"]
                            self.assertEqual(allowed_ns, expected_ns)
                            if "hostname" in listener:
                                self.assertIn(listener["hostname"], route_hosts)

                    for btp in policies:
                        for target in btp["spec"]["targetRefs"]:
                            self.assertIn(
                                target["name"],
                                routes,
                                f"BackendTrafficPolicy {btp['metadata']['name']} targets missing HTTPRoute {target['name']}",
                            )

    def test_timeouts_and_sftpgo_cookie_security_attributes(self):
        frontend_docs = _load_yaml_docs(K8S_DIR / "base" / "preparation" / "httproute.yaml")
        frontend_btp = next(d for d in frontend_docs if d["kind"] == "BackendTrafficPolicy")
        self.assertEqual(frontend_btp["spec"]["timeout"]["http"]["requestTimeout"], "300s")
        self.assertEqual(frontend_btp["spec"]["timeout"]["tcp"]["connectTimeout"], "60s")

        for path, expected_cookies in (
            (K8S_DIR / "overlays" / "testing" / "testing-public-exposure.yaml", {"sftpgo_shared_route", "sftpgo_runtime_route"}),
            (K8S_DIR / "overlays" / "production" / "runtime-public-exposure.yaml", {"sftpgo_runtime_route"}),
        ):
            docs = _load_yaml_docs(path)
            found_cookies = set()
            for btp in (d for d in docs if d["kind"] == "BackendTrafficPolicy"):
                self.assertEqual(btp["spec"]["timeout"]["http"]["requestTimeout"], "300s")
                lb = btp["spec"].get("loadBalancer")
                if lb and lb.get("type") == "ConsistentHash":
                    cookie = lb["consistentHash"]["cookie"]
                    found_cookies.add(cookie["name"])
                    attrs = cookie["attributes"]
                    self.assertEqual(attrs.get("HttpOnly"), "")
                    self.assertEqual(attrs.get("Secure"), "")
                    self.assertEqual(attrs.get("SameSite"), "Lax")
                    self.assertEqual(attrs.get("Path"), "/")
            self.assertEqual(found_cookies, expected_cookies)

        prod_grafana_docs = _load_yaml_docs(MON_DIR / "gateway" / "httproute-production.yaml")
        prod_grafana_btp = next(d for d in prod_grafana_docs if d["kind"] == "BackendTrafficPolicy")
        self.assertEqual(prod_grafana_btp["spec"]["timeout"]["http"]["requestTimeout"], "600s")

    def test_network_policies_scope_envoy_gateway_to_proxy_pods(self):
        netpol_files = [
            K8S_DIR / "base" / "common" / "network-policies.yaml",
            K8S_DIR / "overlays" / "testing" / "testing-public-exposure.yaml",
            K8S_DIR / "overlays" / "production" / "runtime-public-exposure.yaml",
            MON_DIR / "network-policies.yaml",
            K8S_DIR / "cluster-addons" / "cloudflared" / "network-policy.yaml",
        ]
        for path in netpol_files:
            with self.subTest(path=str(path)):
                checked = False
                for doc in _load_yaml_docs(path):
                    if doc.get("kind") != "NetworkPolicy":
                        continue
                    for rule in doc["spec"].get("ingress", []) + doc["spec"].get("egress", []):
                        for peer in rule.get("from", []) + rule.get("to", []):
                            ns_labels = peer.get("namespaceSelector", {}).get("matchLabels", {})
                            if ns_labels.get("kubernetes.io/metadata.name") == "envoy-gateway-system":
                                pod_labels = peer.get("podSelector", {}).get("matchLabels", {})
                                self.assertEqual(pod_labels.get("app.kubernetes.io/component"), "proxy")
                                self.assertEqual(pod_labels.get("app.kubernetes.io/managed-by"), "envoy-gateway")
                                checked = True
                self.assertTrue(checked, f"Expected an envoy-gateway-system peer selector in {path}")

    def test_deploy_workflow_and_argocd_project_hardening(self):
        workflow = (ROOT / ".github" / "workflows" / "kubernetes-deploy.yml").read_text(encoding="utf-8")
        self.assertIn("kubectl wait --for=condition=Programmed gateway/essers-gateway -n envoy-gateway-system", workflow)
        self.assertEqual(workflow.count("Validating Kustomize build for cluster addon: envoy-gateway"), 1)
        self.assertIn("Validating Grafana Envoy Gateway manifests", workflow)
        self.assertIn("Legacy ingress-nginx LoadBalancer Service still exists", workflow)

        pipeline_val = (ROOT / ".github" / "workflows" / "pipeline-validation.yml").read_text(encoding="utf-8")
        self.assertIn("PyYAML==", pipeline_val)
        self.assertIn("Kubernetes/cluster-addons/envoy-gateway/**", pipeline_val)

        project = _load_yaml_docs(K8S_DIR / "cluster-addons" / "argocd" / "project.yaml")[0]
        whitelisted_kinds = {item["kind"] for item in project["spec"]["namespaceResourceWhitelist"]}
        self.assertIn("HTTPRoute", whitelisted_kinds)
        self.assertIn("BackendTrafficPolicy", whitelisted_kinds)
        self.assertNotIn("ClientTrafficPolicy", whitelisted_kinds)
        self.assertNotIn("SecurityPolicy", whitelisted_kinds)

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
