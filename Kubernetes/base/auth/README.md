# Kubernetes Auth Zone — Keycloak & Persistent PostgreSQL

This directory provides the cluster-native **Keycloak** identity provider backed by a persistent **PostgreSQL** `StatefulSet` for the **H.Essers Mapping Platform** (User Story 323).

---

## Architecture

* **PostgreSQL (`keycloak-postgres.yaml`):**
  * `StatefulSet/keycloak-postgres` (`postgres:16-alpine`, non-root `999:999`) with a `5Gi` **Longhorn** `ReadWriteOnce` PVC (`volumeClaimTemplates`).
  * Internal `ClusterIP` on port `5432`, isolated by `NetworkPolicy/allow-keycloak-to-postgres` so **only** Keycloak pods can connect.
* **Keycloak (`keycloak.yaml`):**
  * `Deployment/keycloak` (`quay.io/keycloak/keycloak:26.1`) running `start --import-realm` with `KC_DB=postgres`, `KC_HTTP_RELATIVE_PATH=/auth`, and `KC_PROXY_HEADERS=xforwarded`.
  * Exposed externally over **HTTPS** via Envoy Gateway (`HTTPRoute` `/auth` prefix) and internally to Preparation-zone backends at `http://keycloak:8080/auth/realms/essers-mapping/protocol/openid-connect/certs` for stateless JWKS verification.
  * Management probes & Prometheus metrics on port `9000` (`/auth/health/started`, `/auth/health/ready`, `/auth/health/live`).
* **Realm Configuration (`realm-configmap.yaml`):**
  * Imported automatically on first boot (`--import-realm`) into PostgreSQL; subsequent restarts preserve all realms, clients, roles, and users stored in PostgreSQL without overwriting them.
  * Defines realm `essers-mapping` (`sslRequired: external`), roles `analyst` and `viewer`, token/session lifetimes (`600s` access token, `1800s` idle, `28800s` max), and public PKCE (`S256`) SPA client `essers-frontend`.
  * Contains **no plaintext user passwords** in Git.

---

## Required GitHub Secrets

Configure these repository/environment secrets before running the Kubernetes Deploy workflow (`.github/workflows/kubernetes-deploy.yml`):

| GitHub Secret / Variable | Type | Target K8s Secret | Key | Default Username |
| :--- | :--- | :--- | :--- | :--- |
| `KEYCLOAK_DB_PASSWORD` | Secret | `keycloak-db-credentials` | `POSTGRES_PASSWORD` | `keycloak` (DB: `keycloak`) |
| `KEYCLOAK_ADMIN_PASSWORD` | Secret | `keycloak-admin-credentials` | `KC_BOOTSTRAP_ADMIN_PASSWORD` | `admin` |
| `SSO_GITHUB_CLIENT_ID` | Variable (or Secret) | `keycloak-github-sso-credentials` | `GITHUB_SSO_CLIENT_ID` | — |
| `SSO_GITHUB_CLIENT_SECRET` | Secret | `keycloak-github-sso-credentials` | `GITHUB_SSO_CLIENT_SECRET` | — |

---

## GitHub SSO Identity Brokering (`keycloak-github-idp-job.yaml`)

* `Job/keycloak-github-idp-sync` idempotently creates/updates Keycloak's `github` Identity Provider (`syncMode: FORCE`, `defaultScope: user:email`) using `kcadm.sh` and credentials from `Secret/keycloak-github-sso-credentials`.
* **Callback URLs** (register one GitHub OAuth App per environment under `https://github.com/organizations/Bytser-com/settings/applications`):
  * Testing: `https://testing-essers.shystack.com/auth/realms/essers-mapping/broker/github/endpoint`
  * Production: `https://production-essers.shystack.com/auth/realms/essers-mapping/broker/github/endpoint`
* **Default-Deny Role Assignment:** GitHub users automatically get their Name and Email synced, but receive **no `analyst` role** by default (`403 Geen toegang`). An admin grants access in Keycloak Admin Console (`/auth/admin` → realm `essers-mapping` → **Users** → **Role mapping** → assign **`analyst`**).

---

## Environment Endpoints

| Environment | Public HTTPS URL | OIDC Issuer (`OIDC_ISSUER_URI`) | Internal JWKS (`OIDC_JWKS_URI`) |
| :--- | :--- | :--- | :--- |
| **Testing** | `https://testing-essers.shystack.com/auth` | `https://testing-essers.shystack.com/auth/realms/essers-mapping` | `http://keycloak:8080/auth/realms/essers-mapping/protocol/openid-connect/certs` |
| **Production** | `https://production-essers.shystack.com/auth` | `https://production-essers.shystack.com/auth/realms/essers-mapping` | `http://keycloak:8080/auth/realms/essers-mapping/protocol/openid-connect/certs` |

---

## Live Cluster Verification Checklist (Fit Criteria)

Run against `NAMESPACE=essers-mapping-testing` (or `essers-mapping-production`):

1. **Create test users in Keycloak Admin Console** (`https://testing-essers.shystack.com/auth/admin`, login `admin` + `KEYCLOAK_ADMIN_PASSWORD`):
   * Switch to realm `essers-mapping` → **Users** → create a personal analyst user (assign realm role `analyst`) and a user without `analyst` (for `403` verification).
2. **Verify HTTPS discovery & internal JWKS reachability from a backend pod:**
   ```bash
   curl -fsS https://testing-essers.shystack.com/auth/realms/essers-mapping/.well-known/openid-configuration | jq .issuer
   kubectl exec -n essers-mapping-testing deploy/mapping-proposal -- \
     python3 -c "import urllib.request; print(urllib.request.urlopen('http://keycloak:8080/auth/realms/essers-mapping/protocol/openid-connect/certs').status)"
   ```
3. **Verify persistence across restarts of BOTH PostgreSQL and Keycloak:**
   ```bash
   kubectl rollout restart statefulset/keycloak-postgres deployment/keycloak -n essers-mapping-testing
   kubectl rollout status statefulset/keycloak-postgres -n essers-mapping-testing
   kubectl rollout status deployment/keycloak -n essers-mapping-testing
   ```
   Confirm the `essers-mapping` realm, `essers-frontend` client, `analyst` role, and created users still exist and can log in over HTTPS.
