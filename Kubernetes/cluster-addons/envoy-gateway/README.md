# Envoy Gateway (Kubernetes Gateway API) Add-on

Central edge gateway replacing `ingress-nginx` on both Testing (`192.168.100.101`) and Production (`192.168.100.201`).

## Architecture
- **Control Plane:** `envoy-gateway` Helm release (`oci://docker.io/envoyproxy/gateway-helm`, pinned via `ENVOY_GATEWAY_CHART_VERSION`) in `envoy-gateway-system` (1 replica in Testing, 2 replicas with leader election in Production).
- **Data Plane (`EnvoyProxy`):** Managed Envoy Proxy Deployment + MetalLB `LoadBalancer` Service bound to `.101` (Testing, 1 replica) or `.201` (Production, 2 replicas + `PodDisruptionBudget` + pod anti-affinity).
- **NetworkPolicy:** `NetworkPolicy/allow-envoy-proxy-ingress` restricts Prometheus metrics (`:19001`) to `monitoring/prometheus`, and all downstream app/monitoring NetworkPolicies restrict ingress to Envoy proxy pods (`app.kubernetes.io/component: proxy`).
- **TLS Termination (`Gateway` + `cert-manager`):** Explicit `cert-manager.io/v1` `Certificate` resources in `envoy-gateway-system` (DNS-01 via Cloudflare for public domains + self-signed fallback for direct LAN IP access).
- **HTTP -> HTTPS Redirect:** Central `HTTPRoute/http-to-https-redirect` attached to the `http` (port `80`) listener issuing `301 Moved Permanently` to `https`.
- **Timeouts & Sticky Sessions (`BackendTrafficPolicy`):**
  - Application routes (`frontend`, `runtime-backend`, `sftp-shared`, `sftp-runtime`): `requestTimeout: 300s`, `connectTimeout: 60s` (overrides Envoy's 15s default so large uploads and long-running Gemini AI proposal requests succeed).
  - SFTPGo Web UIs (`sftp-shared` in Testing; `sftp-runtime` in Testing & Production): Cookie-based consistent hashing (`sftpgo_shared_route`, `sftpgo_runtime_route`, `HttpOnly`, `Secure`, `SameSite=Lax`, `Path=/`) so in-memory JWT sessions stay pinned to one replica.
  - Grafana Production: `requestTimeout: 600s`.
  - **Streaming & Body Limits:** `requestBuffer` is intentionally omitted at the edge so WebSockets (Grafana Live) and large uploads stream without buffering 50–100 MB in Envoy memory; upload size caps are enforced by the backends (`frontend` NGINX `client_max_body_size 50M`, Spring Boot/SFTPGo limits).
- **Client Headers (`ClientTrafficPolicy`):** `xForwardedFor.numTrustedHops: 1`, minimum TLS `1.2`, `requestReceivedTimeout: 300s`.

## Manual Deployment

> **Migrating an existing cluster from `ingress-nginx`:** Release the MetalLB LoadBalancer IP (`.101` or `.201`) first by running `helm uninstall ingress-nginx -n ingress-nginx` before installing Envoy Gateway, otherwise Envoy's LoadBalancer Service will stay `<Pending>`.

```bash
# 1. Install Envoy Gateway control plane + CRDs
helm upgrade --install eg oci://docker.io/envoyproxy/gateway-helm \
  --version v1.10.1 \
  --namespace envoy-gateway-system \
  --create-namespace \
  -f Kubernetes/cluster-addons/envoy-gateway/values-testing.yaml \
  --wait --timeout 5m

# 2. Apply GatewayClass, EnvoyProxy, Certificates, Gateway, ClientTrafficPolicy & HTTP redirect
kubectl apply -k Kubernetes/cluster-addons/envoy-gateway/testing/
```

For Production, replace `testing` with `production`.

## Verification Checklist (Testing)

```bash
# 1. Verify Gateway & HTTPRoute status
kubectl get gatewayclass,gateway,httproute,backendtrafficpolicy,clienttrafficpolicy -A
kubectl get certificate -n envoy-gateway-system
kubectl get svc -n envoy-gateway-system

# 2. Verify HTTP -> HTTPS 301 redirect
curl -sI http://192.168.100.101/ -H "Host: testing-essers.shystack.com"

# 3. Verify HTTPS routes & TLS certificates
for host in \
  testing-essers.shystack.com \
  runtime-testing-essers.shystack.com \
  sftp-shared-testing-essers.shystack.com \
  sftp-runtime-testing-essers.shystack.com \
  monitor-testing.shystack.com; do
  echo "=== $host ==="
  curl -sI --resolve "${host}:443:192.168.100.101" "https://${host}/" | head -n 5
done

# 4. Verify large file upload (up to 50 MB on frontend / 100 MB on SFTPGo) and long-running AI proposal (> 60s)
#    Confirm HTTP 200/201 with no 413, 502, or 504 errors.
```

## Rollback Procedure (Return to `ingress-nginx`)

If a critical regression occurs after switching to Envoy Gateway:

1. **Revert the migration commits in Git** on the affected branch (`Testing` or `main`):
   ```bash
   git revert <envoy-gateway-migration-commit-range>
   git push origin <branch>
   ```
2. **Release the MetalLB LoadBalancer IP (`.101` or `.201`) from Envoy Gateway** so `ingress-nginx` can reclaim it immediately:
   ```bash
   kubectl delete gateway essers-gateway -n envoy-gateway-system --ignore-not-found
   helm uninstall eg -n envoy-gateway-system || true
   ```
3. **Run the `Kubernetes - Cluster Deploy` workflow** (with `mode=apply`, `skip_addons=false`) — or apply manually:
   - Reinstalls `ingress-nginx` (`v4.15.1`) bound to `192.168.100.101` / `.201`.
   - Restores `Ingress` resources, `ingress-nginx` `NetworkPolicy` selectors, and `ingress-nginx` monitoring/alerts via Argo CD.
4. **Verify recovery:**
   ```bash
   kubectl get svc -n ingress-nginx
   kubectl get ingress -A
   curl -sI https://testing-essers.shystack.com/
   ```
